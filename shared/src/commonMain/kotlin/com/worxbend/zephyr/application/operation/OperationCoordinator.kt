package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanCommandExecutor
import com.worxbend.zephyr.data.SdkmanPostconditionVerifier
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.TypedSdkmanCommand
import com.worxbend.zephyr.domain.resumeTransaction
import com.worxbend.zephyr.domain.toTypedCommand
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

sealed interface OperationAdmission {
    data class Accepted(
        val operationId: Long,
    ) : OperationAdmission

    data class Rejected(
        val reason: String,
    ) : OperationAdmission
}

sealed interface OperationReview {
    data class Reviewed(
        val entry: OperationJournalEntry,
        val transaction: SdkmanTransaction?,
    ) : OperationReview

    data object Busy : OperationReview

    data class Rejected(
        val reason: String,
    ) : OperationReview
}

data class OperationCoordinatorState(
    val entries: List<OperationJournalEntry> = emptyList(),
    val liveOperationIds: Set<Long> = emptySet(),
    val initialized: Boolean = false,
    val accepting: Boolean = true,
    val ledgerFailure: String? = null,
    /** True once the startup load succeeded, so a save failure can be retried without risking evidence. */
    val ledgerReadable: Boolean = false,
    val hasUnpersistedChanges: Boolean = false,
) {
    /** True when in-memory ledger changes are unpersisted or a retryable save failure is active. */
    val hasPendingPersistenceRetry: Boolean
        get() = hasUnpersistedChanges || (ledgerReadable && initialized && ledgerFailure != null)
}

/**
 * Application lifetime owner of durable reviewed work. Reads never acquire this ownership.
 * A submitted request waits for lifecycle ownership; Accepted means its entire plan was saved.
 * Each external step is admitted durably before dispatch and its typed receipt is saved before
 * the next step. Recovery and all journal writes share the same lifecycle mutex.
 * This is not an exactly-once guarantee across external effects and process crashes.
 */
class OperationCoordinator(
    executor: SdkmanCommandExecutor,
    verifier: SdkmanPostconditionVerifier,
    private val store: OperationStore,
    dispatcher: CoroutineDispatcher,
    private val clock: () -> Long,
    private val onCompletion: (OperationJournalEntry) -> Unit = {},
    private val receiptTimeoutMillis: Long = 5_000L,
) {
    init {
        require(receiptTimeoutMillis > 0L) { "Receipt timeout must be positive." }
    }

    constructor(
        repository: SdkmanRepository,
        store: OperationStore,
        dispatcher: CoroutineDispatcher,
        clock: () -> Long,
        onCompletion: (OperationJournalEntry) -> Unit = {},
        receiptTimeoutMillis: Long = 5_000L,
    ) : this(
        executor = repository,
        verifier = repository,
        store = store,
        dispatcher = dispatcher,
        clock = clock,
        onCompletion = onCompletion,
        receiptTimeoutMillis = receiptTimeoutMillis,
    )

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + dispatcher)
    private val lifecycle = Mutex()
    private val execution = OperationExecution(executor)
    private val recovery = OperationRecovery(verifier, clock)
    private val _state = MutableStateFlow(OperationCoordinatorState())
    val state: StateFlow<OperationCoordinatorState> = _state.asStateFlow()
    val hasPendingPersistenceRetry: Boolean
        get() = _state.value.hasPendingPersistenceRetry
    private var nextId: Long? = 1L
    private var readable = false
    private var externalStepInFlight = false
    private val pendingSubmissions = MutableStateFlow(0)

    /** Hydrate once, never replace a live session with a fresh disk snapshot. */
    suspend fun initialize(): OperationCoordinatorState =
        lifecycle.withLock {
            if (_state.value.initialized) return@withLock _state.value
            try {
                val loaded = store.load()
                val reconciled =
                    loaded.map { entry ->
                        if (entry.needsStartupReconciliation()) recovery.reconcileAfterRestart(entry) else entry
                    }
                readable = true
                val maxId = loaded.maxOfOrNull(OperationJournalEntry::id) ?: 0L
                nextId =
                    when {
                        maxId == Long.MAX_VALUE -> null
                        maxId < 0L -> 1L
                        else -> maxId + 1L
                    }
                _state.update { it.copy(entries = reconciled, initialized = true, ledgerReadable = true) }
                if (loaded != reconciled) {
                    persistStartupReconciliation()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                readable = false
                ZephyrLogger.warn("Task ledger could not be loaded.", failure)
                _state.update {
                    it.copy(
                        initialized = true,
                        ledgerFailure =
                            "Task ledger could not be loaded: ${failure.messageOr("storage unavailable")}. " +
                                "Mutations are blocked; the original ledger is preserved.",
                    )
                }
            }
            _state.value
        }

    /** The returned deferred acknowledges admission, not completion. This scope owns execution. */
    fun submit(transaction: SdkmanTransaction): Deferred<OperationAdmission> = submit(transaction) {}

    internal fun submit(
        transaction: SdkmanTransaction,
        onAdmitted: (Long) -> Unit,
    ): Deferred<OperationAdmission> {
        val admission = CompletableDeferred<OperationAdmission>()
        if (!_state.value.accepting) {
            admission.complete(OperationAdmission.Rejected("Operation coordinator is shutting down."))
            return admission
        }
        val released = MutableStateFlow(false)
        val releaseSubmission: () -> Unit = {
            if (released.compareAndSet(expect = false, update = true)) {
                pendingSubmissions.update { (it - 1).coerceAtLeast(0) }
            }
        }
        pendingSubmissions.update { it + 1 }
        val owner =
            try {
                scope.launch {
                    var completed: OperationJournalEntry? = null
                    var abortFailure: Throwable? = null
                    try {
                        lifecycle.withLock {
                            try {
                                val id = tryAdmitOperation(transaction, admission) ?: return@withLock
                                try {
                                    executeAdmittedOperation(id, transaction, admission, onAdmitted)
                                } finally {
                                    completed = finishAdmittedOperation(id)
                                }
                            } finally {
                                releaseSubmission()
                            }
                        }
                    } catch (failure: Throwable) {
                        abortFailure = failure
                        throw failure
                    } finally {
                        completed?.let { notifyCompletion(it, abortFailure) }
                    }
                }
            } catch (failure: Throwable) {
                releaseSubmission()
                throw failure
            }
        owner.invokeOnCompletion {
            releaseSubmission()
            if (!admission.isCompleted) {
                admission.complete(OperationAdmission.Rejected("Request was interrupted before durable admission."))
            }
        }
        return admission
    }

    private suspend fun tryAdmitOperation(
        transaction: SdkmanTransaction,
        admission: CompletableDeferred<OperationAdmission>,
    ): Long? {
        val rejection = readinessRejection(requireNewId = true)
        if (rejection != null) {
            admission.complete(OperationAdmission.Rejected(rejection))
            return null
        }
        val id = nextId
        if (id == null) {
            admission.complete(
                OperationAdmission.Rejected("Task ledger ID space is exhausted; no new tasks can be admitted."),
            )
            return null
        }
        return try {
            if (admitEntry(id, transaction, admission)) id else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Operation #$id stopped before durable admission.", failure)
            if (!admission.isCompleted) {
                admission.complete(
                    OperationAdmission.Rejected(
                        "Task admission failed: ${failure.messageOr("unexpected failure")}.",
                    ),
                )
            }
            null
        }
    }

    private suspend fun executeAdmittedOperation(
        id: Long,
        transaction: SdkmanTransaction,
        admission: CompletableDeferred<OperationAdmission>,
        onAdmitted: (Long) -> Unit,
    ) {
        try {
            try {
                onAdmitted(id)
            } finally {
                admission.complete(OperationAdmission.Accepted(id))
            }
            execute(id, transaction)
        } catch (cancelled: CancellationException) {
            interruptForAbort(
                id = id,
                message = "Task execution was interrupted; any in-flight outcome must be verified.",
                primary = cancelled,
            )
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Operation #$id stopped due to an unexpected failure.", failure)
            interruptForAbort(
                id = id,
                message = "Task execution stopped: ${failure.messageOr("unexpected failure")}.",
                primary = failure,
            )
        } catch (failure: Throwable) {
            interruptForAbort(
                id = id,
                message = "Task execution stopped due to a fatal error.",
                primary = failure,
            )
            throw failure
        }
    }

    private fun readinessRejection(requireNewId: Boolean = false): String? {
        val current = _state.value
        return when {
            !current.accepting || !current.initialized || !readable || current.ledgerFailure != null -> {
                current.ledgerFailure ?: "Operation coordinator is not ready."
            }

            current.hasUnpersistedChanges -> {
                "Task ledger has unpersisted changes that must be saved before continuing."
            }

            requireNewId && nextId == null -> {
                "Task ledger ID space is exhausted; no new tasks can be admitted."
            }

            else -> {
                null
            }
        }
    }

    private suspend fun interruptForAbort(
        id: Long,
        message: String,
        primary: Throwable,
    ) {
        try {
            interruptAndPersist(
                id = id,
                message = message,
                activeStepStatus = activeStepStatusForInterruption(),
            )
        } catch (secondary: Throwable) {
            _state.update {
                it.copy(
                    ledgerFailure =
                        "Task ledger could not record interrupted task #$id: " +
                            "${secondary.messageOr("storage unavailable")}.",
                    hasUnpersistedChanges = true,
                )
            }
            if (secondary !== primary) {
                primary.addSuppressed(secondary)
            }
            ZephyrLogger.warn("Operation #$id cleanup failed after abort.", secondary)
        }
    }

    private fun finishAdmittedOperation(id: Long): OperationJournalEntry? {
        externalStepInFlight = false
        _state.update { it.copy(liveOperationIds = emptySet()) }
        return _state.value.entries.firstOrNull { it.id == id && it.status != OperationStatus.Running }
    }

    private fun notifyCompletion(
        entry: OperationJournalEntry,
        abortFailure: Throwable?,
    ) {
        try {
            onCompletion(entry)
        } catch (callbackFailure: Throwable) {
            ZephyrLogger.warn("Operation #${entry.id} completion callback failed.", callbackFailure)
            if (abortFailure != null) {
                if (callbackFailure !== abortFailure) {
                    abortFailure.addSuppressed(callbackFailure)
                }
            } else if (callbackFailure !is Exception || callbackFailure is CancellationException) {
                throw callbackFailure
            }
        }
    }

    private suspend fun admitEntry(
        id: Long,
        transaction: SdkmanTransaction,
        admission: CompletableDeferred<OperationAdmission>,
    ): Boolean {
        val entry = OperationJournalEntry(id, transaction, clock().coerceAtLeast(0L))
        val candidateEntries = listOf(entry) + _state.value.entries
        if (!persistSnapshot(candidateEntries)) {
            admission.complete(
                OperationAdmission.Rejected("The task ledger could not be saved, so the operation was not started."),
            )
            return false
        }
        nextId = if (id == Long.MAX_VALUE) null else id + 1L
        _state.update { it.copy(entries = candidateEntries, liveOperationIds = setOf(id)) }
        return true
    }

    private fun activeStepStatusForInterruption(): OperationStepStatus =
        if (externalStepInFlight) OperationStepStatus.Indeterminate else OperationStepStatus.Interrupted

    private suspend fun execute(
        id: Long,
        transaction: SdkmanTransaction,
    ) {
        var context = StepExecutionContext(id = id, transaction = transaction)
        for ((index, command) in transaction.commands.withIndex()) {
            when (val outcome = executeStep(context, index, command)) {
                StepOutcome.Continue -> Unit
                is StepOutcome.InstallBlocked -> context = context.withBlockedInstall(outcome.target, outcome.status)
                StepOutcome.LedgerStopped -> return
            }
        }
    }

    private suspend fun executeStep(
        context: StepExecutionContext,
        index: Int,
        command: PlannedSdkmanCommand,
    ): StepOutcome {
        currentCoroutineContext().ensureActive()
        val typed = command.toTypedCommand()
        skipOutcome(typed, context.blockedInstalls)?.let { reason ->
            return persistStepResult(
                context = context,
                index = index,
                status = OperationStepStatus.Skipped,
                outcome = reason,
            )
        }
        markStepRunning(context.id, index)
        if (!persistLedger()) {
            stopForLedgerFailure(context.id, index)
            return StepOutcome.LedgerStopped
        }
        currentCoroutineContext().ensureActive()
        externalStepInFlight = true
        val outcome = execution.execute(context.transaction, command)
        val stepStatus = outcome.operationStepStatus()
        if (persistStepResult(context, index, stepStatus, outcome.message) == StepOutcome.LedgerStopped) {
            return StepOutcome.LedgerStopped
        }
        return stepOutcomeAfterExecution(typed, stepStatus)
    }

    private fun skipOutcome(
        command: TypedSdkmanCommand,
        blockedInstalls: Map<CommandTarget, OperationStepStatus>,
    ): String? =
        when (command) {
            is TypedSdkmanCommand.SetDefault -> {
                when (blockedInstalls[CommandTarget(command.candidate, command.version)]) {
                    null -> null
                    OperationStepStatus.Indeterminate -> "Skipped because the required install could not be verified."
                    else -> "Skipped because the required install did not succeed."
                }
            }

            is TypedSdkmanCommand.Install,
            is TypedSdkmanCommand.Uninstall,
            TypedSdkmanCommand.UpdateMetadata,
            TypedSdkmanCommand.SelfUpdate,
            -> {
                null
            }
        }

    private fun stepOutcomeAfterExecution(
        command: TypedSdkmanCommand,
        stepStatus: OperationStepStatus,
    ): StepOutcome =
        when (command) {
            is TypedSdkmanCommand.Install -> {
                if (stepStatus != OperationStepStatus.Succeeded) {
                    StepOutcome.InstallBlocked(CommandTarget(command.candidate, command.version), stepStatus)
                } else {
                    StepOutcome.Continue
                }
            }

            is TypedSdkmanCommand.Uninstall,
            is TypedSdkmanCommand.SetDefault,
            TypedSdkmanCommand.UpdateMetadata,
            TypedSdkmanCommand.SelfUpdate,
            -> {
                StepOutcome.Continue
            }
        }

    private suspend fun persistStepResult(
        context: StepExecutionContext,
        index: Int,
        status: OperationStepStatus,
        outcome: String?,
    ): StepOutcome {
        val isFinalStep = index == context.transaction.commands.lastIndex
        val current = entry(context.id)
        var clockFailure: Throwable? = null
        val completedAt =
            try {
                clampedNow(current)
            } catch (failure: Throwable) {
                clockFailure = failure
                current.startedAtEpochMillis
            }
        val updated = current.withUpdatedStep(index, status, outcome, completedAt)
        val nextEntry =
            if (isFinalStep) {
                finalizeEntrySnapshot(updated, context.transaction, completedAt)
            } else {
                updated
            }
        replace(nextEntry)
        externalStepInFlight = false
        clockFailure?.let {
            _state.update { state -> state.copy(hasUnpersistedChanges = true) }
            throw it
        }
        if (persistLedger()) return StepOutcome.Continue
        if (!isFinalStep) {
            stopForLedgerFailure(context.id, index)
        }
        return StepOutcome.LedgerStopped
    }

    private fun finalizeEntrySnapshot(
        entry: OperationJournalEntry,
        transaction: SdkmanTransaction,
        completedAtEpochMillis: Long,
    ): OperationJournalEntry {
        val succeeded = entry.steps.count { it.status == OperationStepStatus.Succeeded }
        val summary =
            if (entry.steps.size == 1) {
                entry.steps
                    .single()
                    .outcome
                    .orEmpty()
            } else {
                "$succeeded of ${entry.steps.size} ${transaction.summaryLabel()} succeeded."
            }
        val status =
            when {
                succeeded == entry.steps.size -> OperationStatus.Succeeded
                entry.steps.any { it.status == OperationStepStatus.Indeterminate } -> OperationStatus.Indeterminate
                else -> OperationStatus.Failed
            }
        return entry.copy(status = status, outcome = summary, completedAtEpochMillis = completedAtEpochMillis)
    }

    private suspend fun stopForLedgerFailure(
        id: Long,
        index: Int,
    ) {
        // Preserve known receipts in memory even if their durability could not be acknowledged.
        interruptAndPersist(
            id = id,
            message = "Task ledger could not record step ${index + 1}; execution stopped before any later mutation.",
            activeStepStatus = OperationStepStatus.Interrupted,
        )
    }

    private suspend fun interruptAndPersist(
        id: Long,
        message: String,
        activeStepStatus: OperationStepStatus,
    ) {
        withContext(NonCancellable) {
            if (entry(id).status == OperationStatus.Running) {
                interrupt(id, message, activeStepStatus)
            }
            persistBounded()
        }
    }

    private fun interrupt(
        id: Long,
        message: String,
        activeStepStatus: OperationStepStatus,
    ) {
        val entry = entry(id)
        var clockFailure: Throwable? = null
        val completedAt =
            try {
                clampedNow(entry)
            } catch (failure: Throwable) {
                clockFailure = failure
                entry.startedAtEpochMillis
            }
        val updatedSteps =
            entry.steps.map { step ->
                if (step.status == OperationStepStatus.Running) {
                    step.copy(
                        status = activeStepStatus,
                        outcome = message,
                        completedAtEpochMillis = completedAt,
                    )
                } else {
                    step
                }
            }
        val status =
            if (updatedSteps.any { it.status == OperationStepStatus.Indeterminate }) {
                OperationStatus.Indeterminate
            } else {
                OperationStatus.Interrupted
            }
        replace(
            entry.copy(
                status = status,
                outcome = message,
                completedAtEpochMillis = completedAt,
                steps = updatedSteps,
            ),
        )
        clockFailure?.let { throw it }
    }

    private fun markStepRunning(
        id: Long,
        index: Int,
    ) {
        val current = entry(id)
        replace(current.withUpdatedStep(index, OperationStepStatus.Running, outcome = null, completedAtEpochMillis = null))
    }

    private fun OperationJournalEntry.withUpdatedStep(
        index: Int,
        status: OperationStepStatus,
        outcome: String?,
        completedAtEpochMillis: Long?,
    ): OperationJournalEntry =
        copy(
            steps =
                steps.map { step ->
                    if (step.index == index) {
                        step.copy(
                            status = status,
                            outcome = outcome,
                            completedAtEpochMillis = completedAtEpochMillis,
                        )
                    } else {
                        step
                    }
                },
        )

    private fun clampedNow(entry: OperationJournalEntry): Long = maxOf(clock(), entry.startedAtEpochMillis)

    private fun entry(id: Long) = _state.value.entries.first { it.id == id }

    private fun replace(entry: OperationJournalEntry) {
        _state.update { it.copy(entries = replaceEntry(it.entries, entry)) }
    }

    private fun replaceEntry(
        entries: List<OperationJournalEntry>,
        entry: OperationJournalEntry,
    ): List<OperationJournalEntry> = entries.map { current -> if (current.id == entry.id) entry else current }

    /** Any live or pending submission or shutdown fast-rejects before acquiring lifecycle; otherwise recovery is serialized. */
    suspend fun reviewRemaining(id: Long): OperationReview {
        val snapshot = _state.value
        if (!snapshot.accepting) {
            return OperationReview.Rejected("Operation coordinator is shutting down.")
        }
        if (snapshot.liveOperationIds.isNotEmpty() || pendingSubmissions.value > 0) return OperationReview.Busy
        if (!lifecycle.tryLock()) {
            if (!_state.value.accepting) {
                return OperationReview.Rejected("Operation coordinator is shutting down.")
            }
            if (_state.value.liveOperationIds.isNotEmpty() || pendingSubmissions.value > 0) {
                return OperationReview.Busy
            }
            lifecycle.lock()
        }
        try {
            if (!_state.value.accepting) {
                return OperationReview.Rejected("Operation coordinator is shutting down.")
            }
            if (_state.value.liveOperationIds.isNotEmpty() || pendingSubmissions.value > 0) {
                return OperationReview.Busy
            }
            readinessRejection()?.let { return OperationReview.Rejected(it) }
            val current =
                _state.value.entries.firstOrNull { it.id == id }
                    ?: return OperationReview.Rejected("Task not found.")
            val reconciled = recovery.reconcileForReview(current)
            if (!_state.value.accepting) {
                return OperationReview.Rejected("Operation coordinator is shutting down.")
            }
            if (reconciled == current) {
                return OperationReview.Reviewed(reconciled, reconciled.resumeTransaction())
            }
            val candidateEntries = replaceEntry(_state.value.entries, reconciled)
            if (!persistSnapshot(candidateEntries)) {
                return OperationReview.Rejected("Task reconciliation could not be saved.")
            }
            _state.update { it.copy(entries = candidateEntries) }
            return OperationReview.Reviewed(reconciled, reconciled.resumeTransaction())
        } finally {
            lifecycle.unlock()
        }
    }

    /** Retry retained revisions only. An unreadable or uninitialized ledger is never overwritten through this API. */
    suspend fun retryPersistence(): Boolean = lifecycle.withLock { readable && _state.value.initialized && persistSnapshot() }

    /**
     * Retry persistence only when unpersisted changes or a retryable ledger failure exist.
     * Returns true immediately without rewriting storage when nothing needs retrying.
     */
    suspend fun retryPersistenceIfNeeded(): Boolean {
        if (!_state.value.hasPendingPersistenceRetry) return true
        return lifecycle.withLock {
            if (!_state.value.hasPendingPersistenceRetry) return@withLock true
            readable && _state.value.initialized && persistSnapshot()
        }
    }

    private suspend fun persistStartupReconciliation() {
        try {
            persistLedger()
        } catch (cancelled: CancellationException) {
            _state.update {
                it.copy(
                    ledgerFailure =
                        "Task ledger startup reconciliation was interrupted before being durably saved.",
                    hasUnpersistedChanges = true,
                )
            }
            throw cancelled
        } catch (failure: Throwable) {
            _state.update {
                it.copy(
                    ledgerFailure = "Task ledger startup reconciliation failed due to a fatal error.",
                    hasUnpersistedChanges = true,
                )
            }
            throw failure
        }
    }

    private suspend fun persistLedger(): Boolean {
        _state.update { it.copy(hasUnpersistedChanges = true) }
        return persistSnapshot()
    }

    private suspend fun persistSnapshot(entries: List<OperationJournalEntry> = _state.value.entries): Boolean =
        try {
            store.save(entries)
            _state.update { it.copy(ledgerFailure = null, hasUnpersistedChanges = false) }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Task ledger could not be saved.", failure)
            _state.update {
                it.copy(
                    ledgerFailure = "Task ledger could not be saved: ${failure.messageOr("storage unavailable")}.",
                )
            }
            false
        }

    private suspend fun persistBounded(): Boolean =
        try {
            withTimeout(receiptTimeoutMillis) { persistLedger() }
        } catch (timeout: TimeoutCancellationException) {
            ZephyrLogger.warn("Task ledger receipt persistence timed out.", timeout)
            _state.update {
                it.copy(
                    ledgerFailure = "Task ledger receipt persistence timed out.",
                    hasUnpersistedChanges = true,
                )
            }
            false
        }

    /** Best-effort cancellation. Desktop lifecycle must use shutdownAndJoin for acknowledgment. */
    fun close() {
        _state.update { it.copy(accepting = false) }
        job.cancel()
    }

    /** Returns false on timeout or unacknowledged receipt persistence; callers must surface that failure. */
    suspend fun shutdownAndJoin(timeoutMillis: Long = 10_000L): Boolean {
        close()
        if (job.isCompleted && !lifecycle.isLocked) return !_state.value.hasUnpersistedChanges
        if (timeoutMillis <= 0L) return false
        val joined =
            withTimeoutOrNull(timeoutMillis) {
                job.cancelAndJoin()
                lifecycle.withLock {}
                true
            } ?: false
        return joined && !_state.value.hasUnpersistedChanges
    }

    private data class CommandTarget(
        val candidate: String,
        val version: String,
    )

    private data class StepExecutionContext(
        val id: Long,
        val transaction: SdkmanTransaction,
        val blockedInstalls: Map<CommandTarget, OperationStepStatus> = emptyMap(),
    ) {
        fun withBlockedInstall(
            target: CommandTarget,
            status: OperationStepStatus,
        ): StepExecutionContext = copy(blockedInstalls = blockedInstalls + (target to status))
    }

    private sealed interface StepOutcome {
        data object Continue : StepOutcome

        data class InstallBlocked(
            val target: CommandTarget,
            val status: OperationStepStatus,
        ) : StepOutcome

        data object LedgerStopped : StepOutcome
    }
}

private fun OperationJournalEntry.needsStartupReconciliation(): Boolean =
    status == OperationStatus.Running || steps.any { it.status == OperationStepStatus.Running }

private fun Throwable.messageOr(fallback: String): String = message?.takeIf(String::isNotBlank) ?: fallback

private fun SdkmanTransaction.summaryLabel(): String =
    when (this) {
        is SdkmanTransaction.BatchInstall -> "selected installs"

        is SdkmanTransaction.BatchUninstall -> "selected uninstalls"

        is SdkmanTransaction.SnapshotRestore -> "snapshot restore steps"

        is SdkmanTransaction.ToolchainActivation -> "profile activation steps"

        is SdkmanTransaction.UpdateActivation -> "stable update steps"

        is SdkmanTransaction.CleanLocalOnly -> "cleanup steps"

        is SdkmanTransaction.Install,
        is SdkmanTransaction.Uninstall,
        is SdkmanTransaction.SetDefault,
        SdkmanTransaction.RefreshMetadata,
        SdkmanTransaction.SelfUpdate,
        -> "task steps"
    }
