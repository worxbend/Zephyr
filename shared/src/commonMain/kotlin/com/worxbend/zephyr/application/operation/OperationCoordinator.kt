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
)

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
    private var nextId = 1L
    private var readable = false
    private var externalStepInFlight = false
    private val unpersistedChanges = MutableStateFlow(false)

    /** Hydrate once, never replace a live session with a fresh disk snapshot. */
    suspend fun initialize(): OperationCoordinatorState =
        lifecycle.withLock {
            if (_state.value.initialized) return@withLock _state.value
            try {
                val loaded = store.load()
                val reconciled =
                    loaded.map { entry ->
                        if (entry.status == OperationStatus.Running) recovery.reconcileAfterRestart(entry) else entry
                    }
                readable = true
                nextId = (loaded.maxOfOrNull(OperationJournalEntry::id) ?: 0L) + 1L
                _state.update { it.copy(entries = reconciled, initialized = true) }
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
                            "Task ledger could not be loaded: ${failure.message ?: "storage unavailable"}. " +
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
        val owner =
            scope.launch {
                lifecycle.withLock {
                    runSubmittedOperation(transaction, admission, onAdmitted)
                }
            }
        owner.invokeOnCompletion {
            if (!admission.isCompleted) {
                admission.complete(OperationAdmission.Rejected("Request was interrupted before durable admission."))
            }
        }
        return admission
    }

    private suspend fun runSubmittedOperation(
        transaction: SdkmanTransaction,
        admission: CompletableDeferred<OperationAdmission>,
        onAdmitted: (Long) -> Unit,
    ) {
        val rejection = readinessRejection()
        if (rejection != null) {
            admission.complete(OperationAdmission.Rejected(rejection))
            return
        }
        val id = nextId++
        var admitted = false
        try {
            if (!admitEntry(id, transaction, admission)) return
            admitted = true
            try {
                onAdmitted(id)
            } finally {
                admission.complete(OperationAdmission.Accepted(id))
            }
            execute(id, transaction)
        } catch (cancelled: CancellationException) {
            handleOperationCancellation(id, admitted)
            throw cancelled
        } catch (failure: Exception) {
            handleOperationFailure(id, admitted, failure, admission)
        } catch (failure: Throwable) {
            handleFatalOperationError(id, admitted)
            throw failure
        } finally {
            finishSubmittedOperation(id, admitted)
        }
    }

    private fun readinessRejection(): String? {
        val current = _state.value
        return if (!current.accepting || !current.initialized || !readable || current.ledgerFailure != null) {
            current.ledgerFailure ?: "Operation coordinator is not ready."
        } else {
            null
        }
    }

    private suspend fun handleOperationCancellation(
        id: Long,
        admitted: Boolean,
    ) {
        if (admitted) {
            interruptAndPersist(
                id = id,
                message = "Task execution was interrupted; any in-flight outcome must be verified.",
                activeStepStatus = activeStepStatusForInterruption(),
            )
        } else {
            rollbackUnadmitted(id)
        }
    }

    private suspend fun handleOperationFailure(
        id: Long,
        admitted: Boolean,
        failure: Exception,
        admission: CompletableDeferred<OperationAdmission>,
    ) {
        ZephyrLogger.warn("Operation #$id stopped due to an unexpected failure.", failure)
        if (admitted) {
            interruptAndPersist(
                id = id,
                message = "Task execution stopped: ${failure.message ?: "unexpected failure"}.",
                activeStepStatus = activeStepStatusForInterruption(),
            )
        } else {
            rollbackUnadmitted(id)
            if (!admission.isCompleted) {
                admission.complete(
                    OperationAdmission.Rejected(
                        "Task admission failed: ${failure.message ?: "unexpected failure"}.",
                    ),
                )
            }
        }
    }

    private suspend fun handleFatalOperationError(
        id: Long,
        admitted: Boolean,
    ) {
        if (admitted) {
            interruptAndPersist(
                id = id,
                message = "Task execution stopped due to a fatal error.",
                activeStepStatus = activeStepStatusForInterruption(),
            )
        } else {
            rollbackUnadmitted(id)
        }
    }

    private fun finishSubmittedOperation(
        id: Long,
        admitted: Boolean,
    ) {
        externalStepInFlight = false
        _state.update { it.copy(liveOperationIds = emptySet()) }
        if (admitted) {
            val completed = _state.value.entries.firstOrNull { it.id == id && it.status != OperationStatus.Running }
            if (completed != null) onCompletion(completed)
        }
    }

    private suspend fun admitEntry(
        id: Long,
        transaction: SdkmanTransaction,
        admission: CompletableDeferred<OperationAdmission>,
    ): Boolean {
        val entry = OperationJournalEntry(id, transaction, clock().coerceAtLeast(0L))
        _state.update { it.copy(entries = listOf(entry) + it.entries, liveOperationIds = setOf(id)) }
        if (!persistPreAdmission()) {
            rollbackUnadmitted(id)
            admission.complete(
                OperationAdmission.Rejected("The task ledger could not be saved, so the operation was not started."),
            )
            return false
        }
        return true
    }

    private fun rollbackUnadmitted(id: Long) {
        _state.update { it.copy(entries = it.entries.filterNot { item -> item.id == id }) }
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
                is StepOutcome.InstallFailed -> context = context.withFailedInstall(outcome.target)
                StepOutcome.LedgerStopped -> return
            }
        }
    }

    private suspend fun executeStep(
        context: StepExecutionContext,
        index: Int,
        command: PlannedSdkmanCommand,
    ): StepOutcome {
        val typed = command.toTypedCommand()
        if (shouldSkipStep(typed, context.failedInstalls)) {
            return persistStepResult(
                context = context,
                index = index,
                status = OperationStepStatus.Skipped,
                outcome = "Skipped because the required install did not succeed.",
            )
        }
        updateStep(context.id, index, OperationStepStatus.Running, null)
        if (!persistLedger()) {
            stopForLedgerFailure(context.id, index)
            return StepOutcome.LedgerStopped
        }
        currentCoroutineContext().ensureActive()
        externalStepInFlight = true
        val outcome = execution.execute(context.transaction, command)
        externalStepInFlight = false
        val stepStatus = outcome.operationStepStatus()
        if (persistStepResult(context, index, stepStatus, outcome.message) == StepOutcome.LedgerStopped) {
            return StepOutcome.LedgerStopped
        }
        return stepOutcomeAfterExecution(typed, stepStatus)
    }

    private fun shouldSkipStep(
        command: TypedSdkmanCommand,
        failedInstalls: Set<CommandTarget>,
    ): Boolean =
        when (command) {
            is TypedSdkmanCommand.SetDefault -> CommandTarget(command.candidate, command.version) in failedInstalls

            is TypedSdkmanCommand.Install,
            is TypedSdkmanCommand.Uninstall,
            TypedSdkmanCommand.UpdateMetadata,
            TypedSdkmanCommand.SelfUpdate,
            -> false
        }

    private fun stepOutcomeAfterExecution(
        command: TypedSdkmanCommand,
        stepStatus: OperationStepStatus,
    ): StepOutcome =
        when (command) {
            is TypedSdkmanCommand.Install -> {
                if (stepStatus != OperationStepStatus.Succeeded) {
                    StepOutcome.InstallFailed(CommandTarget(command.candidate, command.version))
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
        updateStep(
            id = context.id,
            index = index,
            status = status,
            outcome = outcome,
            finalizeWith = if (isFinalStep) context.transaction else null,
        )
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
        val completedAt = clampedNow(entry)
        replace(
            entry.copy(
                status = OperationStatus.Interrupted,
                outcome = message,
                completedAtEpochMillis = completedAt,
                steps =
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
                    },
            ),
        )
    }

    private fun updateStep(
        id: Long,
        index: Int,
        status: OperationStepStatus,
        outcome: String?,
        finalizeWith: SdkmanTransaction? = null,
    ) {
        val current = entry(id)
        val completedAt = if (status == OperationStepStatus.Running) null else clampedNow(current)
        val updatedSteps =
            current.steps.map { step ->
                if (step.index == index) {
                    step.copy(
                        status = status,
                        outcome = outcome,
                        completedAtEpochMillis = completedAt,
                    )
                } else {
                    step
                }
            }
        val updatedEntry =
            if (finalizeWith != null) {
                finalizeEntrySnapshot(current.copy(steps = updatedSteps), finalizeWith, completedAt ?: clampedNow(current))
            } else {
                current.copy(steps = updatedSteps)
            }
        replace(updatedEntry)
    }

    private fun clampedNow(entry: OperationJournalEntry): Long = maxOf(clock(), entry.startedAtEpochMillis)

    private fun entry(id: Long) = _state.value.entries.first { it.id == id }

    private fun replace(entry: OperationJournalEntry) {
        _state.update { it.copy(entries = replaceEntry(it.entries, entry)) }
    }

    private fun replaceEntry(
        entries: List<OperationJournalEntry>,
        entry: OperationJournalEntry,
    ): List<OperationJournalEntry> = entries.map { current -> if (current.id == entry.id) entry else current }

    /** A live target is rejected before any suspending evidence read; otherwise recovery is serialized. */
    suspend fun reviewRemaining(id: Long): OperationReview {
        if (id in _state.value.liveOperationIds) return OperationReview.Busy
        return lifecycle.withLock {
            if (id in _state.value.liveOperationIds) return@withLock OperationReview.Busy
            readinessRejection()?.let { return@withLock OperationReview.Rejected(it) }
            val current =
                _state.value.entries.firstOrNull { it.id == id }
                    ?: return@withLock OperationReview.Rejected("Task not found.")
            val reconciled = recovery.reconcileForReview(current)
            if (!_state.value.accepting) {
                return@withLock OperationReview.Rejected("Operation coordinator is shutting down.")
            }
            if (reconciled == current) {
                return@withLock OperationReview.Reviewed(reconciled, reconciled.resumeTransaction())
            }
            val candidateEntries = replaceEntry(_state.value.entries, reconciled)
            if (!persistSnapshot(candidateEntries)) {
                return@withLock OperationReview.Rejected("Task reconciliation could not be saved.")
            }
            _state.update { it.copy(entries = candidateEntries) }
            OperationReview.Reviewed(reconciled, reconciled.resumeTransaction())
        }
    }

    /** Retry retained revisions only. An unreadable or uninitialized ledger is never overwritten through this API. */
    suspend fun retryPersistence(): Boolean = lifecycle.withLock { readable && _state.value.initialized && persistSnapshot() }

    private suspend fun persistStartupReconciliation() {
        try {
            persistLedger()
        } catch (cancelled: CancellationException) {
            unpersistedChanges.value = true
            _state.update {
                it.copy(
                    ledgerFailure =
                        "Task ledger startup reconciliation was interrupted before being durably saved.",
                )
            }
            throw cancelled
        }
    }

    private suspend fun persistLedger(): Boolean {
        unpersistedChanges.value = true
        return persistSnapshot()
    }

    private suspend fun persistPreAdmission(): Boolean = persistSnapshot()

    private suspend fun persistSnapshot(entries: List<OperationJournalEntry> = _state.value.entries): Boolean =
        try {
            store.save(entries)
            unpersistedChanges.value = false
            _state.update { it.copy(ledgerFailure = null) }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Task ledger could not be saved.", failure)
            _state.update { it.copy(ledgerFailure = "Task ledger could not be saved: ${failure.message ?: "storage unavailable"}.") }
            false
        }

    private suspend fun persistBounded(): Boolean =
        try {
            withTimeout(receiptTimeoutMillis) { persistLedger() }
        } catch (timeout: TimeoutCancellationException) {
            unpersistedChanges.value = true
            ZephyrLogger.warn("Task ledger receipt persistence timed out.", timeout)
            _state.update { it.copy(ledgerFailure = "Task ledger receipt persistence timed out.") }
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
        val joined =
            withTimeoutOrNull(timeoutMillis) {
                job.cancelAndJoin()
                lifecycle.withLock {}
                true
            } ?: false
        return joined && !unpersistedChanges.value
    }

    private data class CommandTarget(
        val candidate: String,
        val version: String,
    )

    private data class StepExecutionContext(
        val id: Long,
        val transaction: SdkmanTransaction,
        val failedInstalls: Set<CommandTarget> = emptySet(),
    ) {
        fun withFailedInstall(target: CommandTarget): StepExecutionContext = copy(failedInstalls = failedInstalls + target)
    }

    private sealed interface StepOutcome {
        data object Continue : StepOutcome

        data class InstallFailed(
            val target: CommandTarget,
        ) : StepOutcome

        data object LedgerStopped : StepOutcome
    }
}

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
