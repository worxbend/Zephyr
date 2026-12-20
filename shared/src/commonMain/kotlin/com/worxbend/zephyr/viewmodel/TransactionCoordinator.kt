package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.application.operation.OperationAdmission
import com.worxbend.zephyr.application.operation.OperationCoordinator
import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.application.operation.OperationReview
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.requiresNetwork
import com.worxbend.zephyr.domain.withInstalledCandidates
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class TransactionCoordinator(
    private val repository: SdkmanRepository,
    operationStore: OperationStore,
    dispatcher: CoroutineDispatcher,
    private val clock: () -> Long,
    private val state: MutableStateFlow<ZephyrUiState>,
    private val workScope: CoroutineScope,
    private val nextBusyToken: () -> Long,
    private val launchQueuedOperation: (CoroutineStart, suspend ((() -> Unit) -> Unit) -> Unit) -> Job,
    private val checkOnline: suspend () -> Boolean,
    private val onCancelLocalOnlyAuditUpTo: (Long) -> Unit,
    private val onClearLocalOnlyBaseline: () -> Unit,
    private val onCancelStorageReadUpTo: (Long) -> Unit,
    private val onRefreshSelectedDetailIfNeeded: (String?) -> Unit,
    private val onRecordActivity: (String, ActivitySeverity, Long, ActivityAction?) -> Unit,
) {
    private val transactionPreviewSlot = GenerationJobSlot()
    private val resumeReviewSlot = GenerationJobSlot()
    private val scheduledMetadataRefreshSlot = GenerationJobSlot()
    private val ledgerRetrySlot = GenerationJobSlot()
    private val postOperationRefreshSlot = GenerationJobSlot()
    private val activeResumePreviewGeneration = MutableStateFlow<Long?>(null)
    private val pendingCompletedEntry = MutableStateFlow<OperationJournalEntry?>(null)
    private val activeBusyTokens = MutableStateFlow<Set<Long>>(emptySet())
    private val admittedOperationTokens = MutableStateFlow<Map<Long, Long>>(emptyMap())
    private val hydrationEpoch = MutableStateFlow(0L)
    private val latestCompletedEntryId = MutableStateFlow(0L)
    private val pendingPostOperationRefresh = MutableStateFlow(PendingPostOperationRefresh())
    private val scheduledMetadataRefreshTracker = ScheduledMetadataRefreshTracker()
    private val operations = OperationCoordinator(repository, operationStore, dispatcher, clock, ::operationCompleted)

    val currentState: OperationCoordinatorState
        get() = operations.state.value

    val liveOperationIds: Set<Long>
        get() = operations.state.value.liveOperationIds

    val currentPreviewGeneration: Long
        get() = transactionPreviewSlot.currentGeneration

    fun activeBusyTokensSnapshot(): Set<Long> = activeBusyTokens.value

    fun peekPendingCompletedEntry(): OperationJournalEntry? = pendingCompletedEntry.value

    fun clearPendingCompletedEntry(entry: OperationJournalEntry) {
        pendingCompletedEntry.compareAndSet(entry, null)
    }

    fun clearPendingCompletedEntry() {
        pendingCompletedEntry.value = null
    }

    fun reconcileHydratedBusyTokens(hydratedTokens: Set<Long>) {
        var addedTokens: Set<Long> = emptySet()
        state.updateReady { ready ->
            val active = activeBusyTokens.value
            val stale = hydratedTokens.filterTo(mutableSetOf()) { it !in active && it in ready.viewModelBusyTokens }
            val missing = active.filterTo(mutableSetOf()) { it !in ready.viewModelBusyTokens }
            addedTokens = missing
            if (stale.isEmpty() && missing.isEmpty()) {
                ready
            } else {
                ready.withDerivedRefreshing(
                    busyTokens = (ready.viewModelBusyTokens - stale) + missing,
                    liveOperationIds = liveOperationIds,
                )
            }
        }
        if (addedTokens.isNotEmpty()) {
            val nowReleased = addedTokens.filterTo(mutableSetOf()) { it !in activeBusyTokens.value }
            if (nowReleased.isNotEmpty()) {
                state.updateReady { ready ->
                    val toRemove = nowReleased.filterTo(mutableSetOf()) { it in ready.viewModelBusyTokens }
                    if (toRemove.isEmpty()) {
                        ready
                    } else {
                        ready.withDerivedRefreshing(
                            busyTokens = ready.viewModelBusyTokens - toRemove,
                            liveOperationIds = liveOperationIds,
                        )
                    }
                }
            }
        }
    }

    fun startStateProjection() {
        workScope.launch {
            operations.state.collect { operationState ->
                projectOperationState(expectedState = operationState)
            }
        }
    }

    fun projectOperationState(expectedState: OperationCoordinatorState? = null) {
        val appliedEntry =
            state.tryUpdateReady<OperationJournalEntry?>(default = null) { ready ->
                val latest = operations.state.value
                if (expectedState != null && expectedState != latest) {
                    return@tryUpdateReady ready to null
                }
                val pendingEntry = pendingCompletedEntry.value
                val nextErrorMessage =
                    resolveOperationErrorMessage(
                        currentErrorMessage = ready.errorMessage,
                        previousLedgerError = ready.operationLedgerError,
                        latestLedgerError = latest.ledgerFailure,
                    )
                val updated =
                    ready
                        .withDerivedRefreshing(liveOperationIds = latest.liveOperationIds)
                        .copy(
                            operationJournal = latest.entries,
                            liveOperationIds = latest.liveOperationIds,
                            operationLedgerError = latest.ledgerFailure,
                            operationLedgerRetryAvailable = latest.ledgerRetryAvailable,
                            errorMessage = nextErrorMessage,
                        )
                val withPending =
                    if (pendingEntry != null) {
                        updated.withCompletedOperationReceipt(
                            entry = pendingEntry,
                            ledgerFailure = latest.ledgerFailure,
                        )
                    } else {
                        updated
                    }
                val withProgress = latest.entries.firstOrNull()?.let(withPending::withBatchProgress) ?: withPending
                withProgress to pendingEntry
            }
        if (appliedEntry != null) {
            pendingCompletedEntry.compareAndSet(appliedEntry, null)
        }
    }

    suspend fun initialize() {
        if (operations.state.value.initialized) return
        operations.initialize()
    }

    fun close() {
        operations.close()
    }

    suspend fun shutdownAndJoin(timeoutMillis: Long): Boolean = operations.shutdownAndJoin(timeoutMillis)

    fun hasPendingOperationPersistence(): Boolean = operations.hasPendingPersistenceRetry

    suspend fun retryOperationPersistence(): Boolean {
        val saved = operations.retryPersistence()
        projectOperationState()
        return saved
    }

    suspend fun retryOperationPersistenceIfNeeded(): Boolean {
        if (!operations.hasPendingPersistenceRetry) return true
        val saved = operations.retryPersistenceIfNeeded()
        projectOperationState()
        return saved
    }

    /** In-session recovery after a save failure; the coordinator never overwrites an unreadable ledger. */
    fun retryOperationLedgerSave() {
        if (!workScope.isActive) return
        val generation = ledgerRetrySlot.nextGeneration()
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                val saved = operations.retryPersistence()
                if (!ledgerRetrySlot.isCurrent(generation)) return@launch
                state.updateReady { ready ->
                    if (!ledgerRetrySlot.isCurrent(generation)) return@updateReady ready
                    val latest = operations.state.value
                    val resolvedError =
                        resolveOperationErrorMessage(
                            currentErrorMessage = ready.errorMessage,
                            previousLedgerError = ready.operationLedgerError,
                            latestLedgerError = latest.ledgerFailure,
                        )
                    if (saved && latest.ledgerFailure == null) {
                        ready.copy(
                            operationLedgerError = latest.ledgerFailure,
                            operationLedgerRetryAvailable = latest.ledgerRetryAvailable,
                            lastOutcome = "Task ledger saved. New tasks can start again.",
                            errorMessage = resolvedError,
                        )
                    } else {
                        ready.copy(
                            operationLedgerError = latest.ledgerFailure,
                            operationLedgerRetryAvailable = latest.ledgerRetryAvailable,
                            errorMessage = resolvedError ?: "Task ledger could not be saved.",
                        )
                    }
                }
            }
        if (ledgerRetrySlot.install(generation, job)) {
            job.start()
        }
    }

    fun cancelPendingReviewWork(previewGenerationUpTo: Long) {
        resumeReviewSlot.cancel()
        activeResumePreviewGeneration.value = null
        transactionPreviewSlot.cancelUpTo(previewGenerationUpTo)
    }

    fun cancelPendingWork(previewGenerationUpTo: Long?) {
        hydrationEpoch.update { it + 1L }
        pendingPostOperationRefresh.update { PendingPostOperationRefresh(nextVersion = it.nextVersion + 1L) }
        resumeReviewSlot.cancel()
        activeResumePreviewGeneration.value = null
        scheduledMetadataRefreshSlot.cancel()
        ledgerRetrySlot.cancel()
        postOperationRefreshSlot.cancel()
        if (previewGenerationUpTo != null) {
            transactionPreviewSlot.cancelUpTo(previewGenerationUpTo)
        } else {
            transactionPreviewSlot.cancel()
        }
    }

    fun requestTransaction(
        transaction: SdkmanTransaction,
        cancelResumeReview: Boolean = true,
        canProceed: () -> Boolean = { true },
    ) {
        if (!workScope.isActive) return
        val cancelledResumePreviewGeneration =
            if (cancelResumeReview) {
                resumeReviewSlot.cancel()
                activeResumePreviewGeneration.getAndUpdate { null }
            } else {
                null
            }
        val previewGeneration =
            state.tryUpdateReady(default = null) { ready ->
                val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
                val supersedingResumePreview =
                    cancelledResumePreviewGeneration != null &&
                        ready.transactionPreviewLoading &&
                        ready.transactionPreviewGeneration == cancelledResumePreviewGeneration
                val blockedByActiveOperation =
                    if (supersedingResumePreview) {
                        ready.hasNonPreviewActiveOrLiveOperation(liveOperationIds)
                    } else {
                        ready.hasActiveOrLiveOperation(liveOperationIds)
                    }
                when {
                    !canProceed() -> {
                        if (supersedingResumePreview) {
                            ready.copy(transactionPreviewLoading = false) to null
                        } else {
                            ready to null
                        }
                    }

                    activeLedgerError != null -> {
                        val base = if (supersedingResumePreview) ready.copy(transactionPreviewLoading = false) else ready
                        base.withErrorMessage(activeLedgerError, ledgerFailure = activeLedgerError) to null
                    }

                    blockedByActiveOperation || ready.pendingTransaction != null -> {
                        if (supersedingResumePreview) {
                            ready.copy(transactionPreviewLoading = false) to null
                        } else {
                            ready to null
                        }
                    }

                    transaction is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(transaction) -> {
                        val base = if (supersedingResumePreview) ready.copy(transactionPreviewLoading = false) else ready
                        base.withErrorMessage(
                            "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                        ) to null
                    }

                    else -> {
                        val nextGeneration = ready.transactionPreviewGeneration + 1L
                        ready.copy(
                            transactionPreviewLoading = true,
                            pendingTransactionDiskImpact = null,
                            transactionPreviewGeneration = nextGeneration,
                        ) to nextGeneration
                    }
                }
            } ?: return
        launchTransactionPreview(transaction = transaction, previewGeneration = previewGeneration)
    }

    private fun launchTransactionPreview(
        transaction: SdkmanTransaction,
        previewGeneration: Long,
    ) {
        if (!workScope.isActive) {
            clearPreviewLoading(previewGeneration)
            return
        }
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                if (transaction.requiresNetwork && !checkOnline()) {
                    state.updateReady {
                        if (it.transactionPreviewGeneration == previewGeneration) {
                            it
                                .copy(transactionPreviewLoading = false)
                                .withErrorMessage(
                                    message = "This operation requires the SDKMAN service, but Zephyr is offline.",
                                    ledgerFailure = currentState.ledgerFailure,
                                )
                        } else {
                            it
                        }
                    }
                    return@launch
                }
                val estimate =
                    runCatchingCancellable {
                        repository.estimateDiskImpact(transaction)
                    }.getOrElse { failure ->
                        ZephyrLogger.warn("Unable to estimate transaction disk impact.", failure)
                        DiskImpactEstimate(
                            kind = DiskImpactKind.Unknown,
                            confidence = EstimateConfidence.Unknown,
                            explanation = "Disk impact could not be measured: ${failureDetail(failure, "unknown error")}.",
                        )
                    }
                state.updateReady {
                    val activeLedgerError = it.operationLedgerError ?: currentState.ledgerFailure
                    when {
                        it.transactionPreviewGeneration != previewGeneration -> {
                            it
                        }

                        activeLedgerError != null -> {
                            it
                                .copy(transactionPreviewLoading = false)
                                .withErrorMessage(activeLedgerError, ledgerFailure = activeLedgerError)
                        }

                        transaction is SdkmanTransaction.CleanLocalOnly && !it.isEligibleLocalOnlyCleanup(transaction) -> {
                            it
                                .copy(transactionPreviewLoading = false)
                                .withErrorMessage(
                                    "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                                )
                        }

                        else -> {
                            it.copy(
                                pendingTransaction = transaction,
                                pendingTransactionDiskImpact = estimate,
                                transactionPreviewLoading = false,
                            )
                        }
                    }
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearPreviewLoading(previewGeneration)
            }
        }
        if (transactionPreviewSlot.installForGeneration(previewGeneration, job)) {
            job.start()
        } else {
            clearPreviewLoading(previewGeneration)
        }
    }

    private fun clearPreviewLoading(previewGeneration: Long) {
        state.updateReady { ready ->
            if (ready.transactionPreviewGeneration == previewGeneration && ready.transactionPreviewLoading) {
                ready.copy(transactionPreviewLoading = false)
            } else {
                ready
            }
        }
    }

    fun retryTransaction(transaction: SdkmanTransaction) {
        val retry =
            if (transaction is SdkmanTransaction.CleanLocalOnly) {
                val verified =
                    (state.value as? ZephyrUiState.Ready)
                        ?.trustedCleanupVersions(transaction.candidate)
                        .orEmpty()
                val remaining = transaction.versions.filter { it in verified }
                if (remaining.isEmpty()) {
                    state.updateReady {
                        it.copy(lastOutcome = "Scan local-only versions again before retrying cleanup.")
                    }
                    return
                }
                transaction.copy(versions = remaining)
            } else {
                transaction
            }
        requestTransaction(retry)
    }

    fun requestResumeOperation(entryId: Long) {
        if (!workScope.isActive) return
        val claim =
            state.tryUpdateReady<ResumeClaim?>(default = null) { ready ->
                val live = operations.state.value.liveOperationIds
                val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
                // A live owner keeps the coordinator lifecycle until it finishes; reviewing another task would wait silently.
                // The live entry itself falls through so the coordinator still reports Busy for it.
                when {
                    entryId in live -> {
                        ready to ResumeClaim.LiveTarget
                    }

                    ready.pendingTransaction != null || ready.transactionPreviewLoading -> {
                        ready.withErrorMessage(
                            message = "Finish or dismiss the pending transaction review before reviewing another task.",
                            ledgerFailure = activeLedgerError,
                        ) to null
                    }

                    ready.hasActiveOrLiveOperation(live) -> {
                        ready.withErrorMessage(
                            message = "Wait for the running task to finish before reviewing another task.",
                            ledgerFailure = activeLedgerError,
                        ) to null
                    }

                    else -> {
                        val nextPreviewGeneration = ready.transactionPreviewGeneration + 1L
                        ready.copy(
                            transactionPreviewLoading = true,
                            pendingTransactionDiskImpact = null,
                            transactionPreviewGeneration = nextPreviewGeneration,
                        ) to ResumeClaim.ReservedPreview(nextPreviewGeneration)
                    }
                }
            } ?: return
        val reservedPreviewGeneration = (claim as? ResumeClaim.ReservedPreview)?.previewGeneration
        if (reservedPreviewGeneration != null) {
            activeResumePreviewGeneration.value = reservedPreviewGeneration
            transactionPreviewSlot.cancelUpTo(reservedPreviewGeneration)
        }
        val generation = resumeReviewSlot.nextGeneration()
        val clearReservedPreview: () -> Unit = {
            if (reservedPreviewGeneration != null) {
                activeResumePreviewGeneration.compareAndSet(reservedPreviewGeneration, null)
                clearPreviewLoading(reservedPreviewGeneration)
            }
        }
        val handedOffToDiskImpact = MutableStateFlow(false)
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                runCatchingCancellable {
                    operations.reviewRemaining(entryId)
                }.onSuccess { review ->
                    if (!isCurrentResume(generation, reservedPreviewGeneration)) {
                        clearReservedPreview()
                        return@onSuccess
                    }
                    publishResumeReview(
                        generation = generation,
                        reservedPreviewGeneration = reservedPreviewGeneration,
                        review = review,
                        onHandOffToDiskImpact = {
                            if (reservedPreviewGeneration != null) {
                                activeResumePreviewGeneration.compareAndSet(reservedPreviewGeneration, null)
                            }
                            handedOffToDiskImpact.value = true
                        },
                    )
                    if (!handedOffToDiskImpact.value && reservedPreviewGeneration != null) {
                        activeResumePreviewGeneration.compareAndSet(reservedPreviewGeneration, null)
                    }
                }.onFailure { failure ->
                    if (!isCurrentResume(generation, reservedPreviewGeneration)) {
                        clearReservedPreview()
                        return@onFailure
                    }
                    if (reservedPreviewGeneration != null) {
                        activeResumePreviewGeneration.compareAndSet(reservedPreviewGeneration, null)
                    }
                    ZephyrLogger.warn("Task resume review failed for operation #$entryId.", failure)
                    updateReadyIfCurrentResume(generation, reservedPreviewGeneration) { ready ->
                        ready
                            .clearReservedPreviewIfMatching(reservedPreviewGeneration)
                            .withErrorMessage(
                                message = "Unable to review remaining task steps: ${failureDetail(failure)}",
                                ledgerFailure = currentState.ledgerFailure,
                            )
                    }
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null && !handedOffToDiskImpact.value) {
                clearReservedPreview()
            }
        }
        if (resumeReviewSlot.install(generation, job)) {
            job.start()
        } else {
            clearReservedPreview()
        }
    }

    fun dismissTransaction() {
        resumeReviewSlot.cancel()
        activeResumePreviewGeneration.value = null
        val cancelledGeneration =
            state.tryUpdateReady(default = null) { ready ->
                val nextGeneration = ready.transactionPreviewGeneration + 1L
                ready.copy(
                    pendingTransaction = null,
                    pendingTransactionDiskImpact = null,
                    transactionPreviewLoading = false,
                    transactionPreviewGeneration = nextGeneration,
                ) to nextGeneration
            }
        if (cancelledGeneration != null) {
            transactionPreviewSlot.cancelUpTo(cancelledGeneration)
        }
    }

    fun confirmTransaction(): Deferred<OperationAdmission>? {
        if (!workScope.isActive) return null
        if ((state.value as? ZephyrUiState.Ready)?.pendingTransaction == null) return null
        val submissionToken = nextBusyToken()
        activeBusyTokens.update { it + submissionToken }
        val decision =
            state.tryUpdateReady<ConfirmationDecision?>(default = null) { ready ->
                val pending = ready.pendingTransaction ?: return@tryUpdateReady ready to null
                val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
                when {
                    activeLedgerError != null -> {
                        val nextGeneration = ready.transactionPreviewGeneration + 1L
                        ready
                            .clearPendingReview(nextGeneration)
                            .withErrorMessage(activeLedgerError, ledgerFailure = activeLedgerError) to
                            ConfirmationDecision.Rejected(nextGeneration)
                    }

                    ready.hasActiveOrLiveOperation(liveOperationIds) -> {
                        ready to null
                    }

                    pending is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(pending) -> {
                        val nextGeneration = ready.transactionPreviewGeneration + 1L
                        ready
                            .clearPendingReview(nextGeneration)
                            .withErrorMessage(
                                "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                            ) to ConfirmationDecision.Rejected(nextGeneration)
                    }

                    else -> {
                        val (nextState, claim) = ready.claimSubmission(submissionToken, liveOperationIds)
                        nextState to ConfirmationDecision.Proceed(pending, claim)
                    }
                }
            }
        if (decision == null) {
            rollbackPreRegisteredSubmissionToken(submissionToken)
            return null
        }
        return when (decision) {
            is ConfirmationDecision.Rejected -> {
                rollbackPreRegisteredSubmissionToken(submissionToken)
                cancelPendingReviewWork(decision.generation)
                null
            }

            is ConfirmationDecision.Proceed -> {
                dispatchClaimedSubmission(
                    transaction = decision.transaction,
                    mode = SubmissionMode.Immediate,
                    submissionToken = submissionToken,
                    claim = decision.claim,
                )
            }
        }
    }

    fun submitTransaction(transaction: SdkmanTransaction): Deferred<OperationAdmission>? =
        submitTransaction(transaction, SubmissionMode.Immediate)

    fun refreshMetadataIfIdle() {
        if (!workScope.isActive) return
        val ready = state.value as? ZephyrUiState.Ready ?: return
        val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
        if (
            activeLedgerError != null ||
            ready.hasActiveOrLiveOperation(liveOperationIds) ||
            ready.pendingTransaction != null
        ) {
            return
        }
        val generation = scheduledMetadataRefreshSlot.nextGeneration()
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                if (!checkOnline()) return@launch
                if (!scheduledMetadataRefreshSlot.isCurrent(generation)) return@launch
                submitTransaction(
                    transaction = SdkmanTransaction.RefreshMetadata,
                    mode = SubmissionMode.ScheduledMetadataRefresh,
                )
            }
        if (scheduledMetadataRefreshSlot.install(generation, job)) {
            job.start()
        }
    }

    private fun publishResumeReview(
        generation: Long,
        reservedPreviewGeneration: Long?,
        review: OperationReview,
        onHandOffToDiskImpact: () -> Unit,
    ) {
        when (review) {
            OperationReview.Busy -> {
                updateReadyIfCurrentResume(generation, reservedPreviewGeneration) { ready ->
                    ready
                        .clearReservedPreviewIfMatching(reservedPreviewGeneration)
                        .withErrorMessage(
                            message = "This task is still owned by a live operation.",
                            ledgerFailure = currentState.ledgerFailure,
                        )
                }
            }

            is OperationReview.Rejected -> {
                updateReadyIfCurrentResume(generation, reservedPreviewGeneration) { ready ->
                    ready
                        .clearReservedPreviewIfMatching(reservedPreviewGeneration)
                        .withErrorMessage(
                            message = review.reason,
                            ledgerFailure = currentState.ledgerFailure,
                        )
                }
            }

            is OperationReview.Reviewed -> {
                if (review.transaction != null) {
                    if (reservedPreviewGeneration != null) {
                        val handoffApproved =
                            state.tryUpdateReady(default = false) { ready ->
                                val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
                                when {
                                    !isCurrentResume(generation, reservedPreviewGeneration) ||
                                        ready.transactionPreviewGeneration != reservedPreviewGeneration -> {
                                        ready to false
                                    }

                                    activeLedgerError != null -> {
                                        ready
                                            .copy(transactionPreviewLoading = false)
                                            .withErrorMessage(activeLedgerError, ledgerFailure = activeLedgerError) to false
                                    }

                                    ready.liveOperationIds.isNotEmpty() ||
                                        liveOperationIds.isNotEmpty() ||
                                        ready.pendingTransaction != null -> {
                                        ready.copy(transactionPreviewLoading = false) to false
                                    }

                                    review.transaction is SdkmanTransaction.CleanLocalOnly &&
                                        !ready.isEligibleLocalOnlyCleanup(review.transaction) -> {
                                        ready
                                            .copy(transactionPreviewLoading = false)
                                            .withErrorMessage(
                                                message =
                                                    "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                                                ledgerFailure = currentState.ledgerFailure,
                                            ) to false
                                    }

                                    else -> {
                                        ready to true
                                    }
                                }
                            }
                        if (handoffApproved) {
                            onHandOffToDiskImpact()
                            launchTransactionPreview(
                                transaction = review.transaction,
                                previewGeneration = reservedPreviewGeneration,
                            )
                        } else {
                            clearPreviewLoading(reservedPreviewGeneration)
                        }
                    } else {
                        requestTransaction(
                            transaction = review.transaction,
                            cancelResumeReview = false,
                            canProceed = { resumeReviewSlot.isCurrent(generation) },
                        )
                    }
                } else {
                    updateReadyIfCurrentResume(generation, reservedPreviewGeneration) { ready ->
                        ready
                            .clearReservedPreviewIfMatching(reservedPreviewGeneration)
                            .copy(
                                lastOutcome =
                                    if (review.entry.steps.all { step -> step.status == OperationStepStatus.Succeeded }) {
                                        "Every task step is already satisfied."
                                    } else {
                                        "No task steps can be resumed safely. Review steps marked Could not verify."
                                    },
                            )
                    }
                }
            }
        }
    }

    private fun isCurrentResume(
        generation: Long,
        reservedPreviewGeneration: Long?,
    ): Boolean =
        resumeReviewSlot.isCurrent(generation) &&
            (
                reservedPreviewGeneration == null ||
                    (state.value as? ZephyrUiState.Ready)?.transactionPreviewGeneration == reservedPreviewGeneration
            )

    private fun ZephyrUiState.Ready.clearReservedPreviewIfMatching(reservedPreviewGeneration: Long?): ZephyrUiState.Ready =
        if (reservedPreviewGeneration != null && transactionPreviewGeneration == reservedPreviewGeneration) {
            copy(transactionPreviewLoading = false)
        } else {
            this
        }

    private fun ZephyrUiState.Ready.hasNonPreviewActiveOrLiveOperation(coordinatorLiveOperationIds: Set<Long>): Boolean =
        liveOperationIds.isNotEmpty() ||
            coordinatorLiveOperationIds.isNotEmpty() ||
            isRefreshing ||
            isCatalogLoading ||
            localOnlyScanInProgress ||
            storageScanInProgress ||
            detailLoadingCandidate != null ||
            journalExportInProgress ||
            diagnosticsExportInProgress

    private inline fun updateReadyIfCurrentResume(
        generation: Long,
        reservedPreviewGeneration: Long?,
        crossinline transform: (ZephyrUiState.Ready) -> ZephyrUiState.Ready,
    ) {
        state.updateReady { ready ->
            if (
                resumeReviewSlot.isCurrent(generation) &&
                (reservedPreviewGeneration == null || ready.transactionPreviewGeneration == reservedPreviewGeneration)
            ) {
                transform(ready)
            } else {
                ready
            }
        }
    }

    private fun submitTransaction(
        transaction: SdkmanTransaction,
        mode: SubmissionMode,
    ): Deferred<OperationAdmission>? {
        if (!workScope.isActive) return null
        if (state.value !is ZephyrUiState.Ready) return null
        val submissionToken = nextBusyToken()
        activeBusyTokens.update { it + submissionToken }
        val claim =
            state.tryUpdateReady<SubmissionClaim?>(default = null) { ready ->
                val activeLedgerError = ready.operationLedgerError ?: currentState.ledgerFailure
                when {
                    activeLedgerError != null -> {
                        if (mode.requireIdle) {
                            ready to null
                        } else {
                            ready.withErrorMessage(activeLedgerError, ledgerFailure = activeLedgerError) to null
                        }
                    }

                    mode.requireIdle &&
                        (
                            ready.hasActiveOrLiveOperation(liveOperationIds) ||
                                ready.pendingTransaction != null
                        ) -> {
                        ready to null
                    }

                    else -> {
                        ready.claimSubmission(submissionToken, liveOperationIds)
                    }
                }
            }
        if (claim == null) {
            rollbackPreRegisteredSubmissionToken(submissionToken)
            return null
        }
        return dispatchClaimedSubmission(
            transaction = transaction,
            mode = mode,
            submissionToken = submissionToken,
            claim = claim,
        )
    }

    private fun rollbackPreRegisteredSubmissionToken(submissionToken: Long) {
        activeBusyTokens.update { it - submissionToken }
        releaseRefreshBusyToken(submissionToken)
    }

    private fun ZephyrUiState.Ready.clearPendingReview(nextPreviewGeneration: Long): ZephyrUiState.Ready =
        copy(
            pendingTransaction = null,
            pendingTransactionDiskImpact = null,
            transactionPreviewLoading = false,
            transactionPreviewGeneration = nextPreviewGeneration,
        )

    private fun ZephyrUiState.Ready.claimSubmission(
        submissionToken: Long,
        currentLiveOperationIds: Set<Long>,
    ): Pair<ZephyrUiState.Ready, SubmissionClaim> {
        val previewGeneration = transactionPreviewGeneration + 1L
        val auditInvalidated = invalidateLocalOnlyAudit()
        // The busy token marks admission. The generation bump supersedes any disk-impact preview,
        // so the preview flag is cleared rather than reused as an admission label.
        val nextState =
            auditInvalidated
                .withDerivedRefreshing(
                    busyTokens = viewModelBusyTokens + submissionToken,
                    liveOperationIds = currentLiveOperationIds,
                ).clearPendingReview(previewGeneration)
                .withClearedError()
        return nextState to
            SubmissionClaim(
                previewGeneration = previewGeneration,
                auditGeneration = auditInvalidated.localOnlyAuditGeneration,
            )
    }

    private fun dispatchClaimedSubmission(
        transaction: SdkmanTransaction,
        mode: SubmissionMode,
        submissionToken: Long,
        claim: SubmissionClaim,
    ): Deferred<OperationAdmission> {
        activeBusyTokens.update { it + submissionToken }
        state.updateReady { ready ->
            if (submissionToken in activeBusyTokens.value && submissionToken !in ready.viewModelBusyTokens) {
                ready.withDerivedRefreshing(
                    busyTokens = ready.viewModelBusyTokens + submissionToken,
                    liveOperationIds = liveOperationIds,
                )
            } else {
                ready
            }
        }
        cancelPendingReviewWork(claim.previewGeneration)
        onCancelLocalOnlyAuditUpTo(claim.auditGeneration)
        val admitted = MutableStateFlow(false)
        val admission =
            try {
                operations.submit(transaction) { operationId ->
                    if (mode.trackScheduledMetadataRefresh) {
                        scheduledMetadataRefreshTracker.recordAdmitted(operationId)
                    }
                    admitted.value = true
                    admittedOperationTokens.update { it + (operationId to submissionToken) }
                }
            } catch (failure: Throwable) {
                releaseSubmissionClaim(submissionToken, claim.previewGeneration)
                throw failure
            }
        val watcher =
            workScope.launch(start = CoroutineStart.LAZY) {
                when (val result = admission.await()) {
                    is OperationAdmission.Accepted -> {
                        // Retained across admission and released atomically in operationCompleted().
                    }

                    is OperationAdmission.Rejected -> {
                        val rejectionError =
                            if (mode == SubmissionMode.ScheduledMetadataRefresh) {
                                currentState.ledgerFailure
                            } else {
                                result.reason
                            }
                        releaseSubmissionClaim(
                            submissionToken = submissionToken,
                            previewGeneration = claim.previewGeneration,
                            errorMessage = rejectionError,
                        )
                    }
                }
            }
        watcher.invokeOnCompletion { cause ->
            if (cause != null && !admitted.value) {
                releaseSubmissionClaim(submissionToken, claim.previewGeneration)
            }
        }
        watcher.start()
        return admission
    }

    private fun releaseSubmissionClaim(
        submissionToken: Long,
        previewGeneration: Long,
        errorMessage: String? = null,
    ) {
        activeBusyTokens.update { it - submissionToken }
        state.updateReady { ready ->
            val updated =
                ready.withDerivedRefreshing(
                    busyTokens = ready.viewModelBusyTokens - submissionToken,
                    liveOperationIds = liveOperationIds,
                )
            val previewLoading =
                if (updated.transactionPreviewGeneration == previewGeneration) {
                    false
                } else {
                    updated.transactionPreviewLoading
                }
            val withPreviewState = updated.copy(transactionPreviewLoading = previewLoading)
            if (errorMessage != null) {
                withPreviewState.withErrorMessage(
                    message = errorMessage,
                    ledgerFailure = currentState.ledgerFailure,
                )
            } else {
                withPreviewState
            }
        }
    }

    private fun takeAdmittedOperationToken(operationId: Long): Long? {
        while (true) {
            val current = admittedOperationTokens.value
            val token = current[operationId] ?: return null
            if (admittedOperationTokens.compareAndSet(current, current - operationId)) {
                return token
            }
        }
    }

    private fun operationCompleted(entry: OperationJournalEntry) {
        onClearLocalOnlyBaseline()
        val expectedHydrationEpoch = hydrationEpoch.value
        latestCompletedEntryId.update { maxOf(it, entry.id) }
        val message = entry.outcome.orEmpty()
        val shouldRefreshEntry = shouldRunPostOperationRefresh(entry)
        val completionToken = takeAdmittedOperationToken(entry.id)
        if (completionToken != null) {
            activeBusyTokens.update { it - completionToken }
        }
        val refreshToken = nextBusyToken()
        var observedNonReady: ZephyrUiState? = null
        var completionUpdate: CompletionUpdate? = null
        while (true) {
            val current = state.value
            if (current !is ZephyrUiState.Ready) {
                observedNonReady = current
                break
            }
            val operationState = operations.state.value
            val claimRefresh =
                operationState.accepting &&
                    workScope.isActive &&
                    shouldRefreshEntry &&
                    hydrationEpoch.value == expectedHydrationEpoch
            val tokensWithoutCompletion =
                if (completionToken != null) {
                    current.viewModelBusyTokens - completionToken
                } else {
                    current.viewModelBusyTokens
                }
            val nextBusyTokens =
                if (claimRefresh) {
                    tokensWithoutCompletion + refreshToken
                } else {
                    tokensWithoutCompletion
                }
            val nextPreviewGeneration = current.transactionPreviewGeneration + 1L
            val invalidated = current.invalidateStorageInventory().invalidateLocalOnlyAudit()
            val progressEntry = operationState.entries.firstOrNull() ?: entry
            val next =
                invalidated
                    .withOperationReceiptStatus(entry)
                    .withBatchProgress(progressEntry)
                    .withDerivedRefreshing(
                        busyTokens = nextBusyTokens,
                        liveOperationIds = operationState.liveOperationIds,
                    ).clearPendingReview(nextPreviewGeneration)
                    .copy(
                        operationJournal = operationState.entries,
                        liveOperationIds = operationState.liveOperationIds,
                        operationLedgerError = operationState.ledgerFailure,
                        operationLedgerRetryAvailable = operationState.ledgerRetryAvailable,
                        lastOutcome = message,
                        errorMessage = operationState.ledgerFailure ?: operationErrorMessage(entry),
                    )
            if (state.compareAndSet(current, next)) {
                completionUpdate =
                    CompletionUpdate(
                        storageGeneration = invalidated.storageInventoryGeneration,
                        auditGeneration = invalidated.localOnlyAuditGeneration,
                        previewGeneration = nextPreviewGeneration,
                        claimedRefreshToken = if (claimRefresh) refreshToken else null,
                    )
                break
            }
        }
        if (completionUpdate != null) {
            val previousPending = pendingCompletedEntry.value
            if (previousPending != null && previousPending.id <= entry.id) {
                pendingCompletedEntry.compareAndSet(previousPending, null)
            }
            onCancelStorageReadUpTo(completionUpdate.storageGeneration)
            onCancelLocalOnlyAuditUpTo(completionUpdate.auditGeneration)
            cancelPendingReviewWork(completionUpdate.previewGeneration)
        } else if (observedNonReady is ZephyrUiState.Loading) {
            pendingCompletedEntry.value = entry
            when (state.value) {
                is ZephyrUiState.Ready -> projectOperationState()
                is ZephyrUiState.SdkmanMissing -> pendingCompletedEntry.compareAndSet(entry, null)
                ZephyrUiState.Loading -> Unit
            }
        }
        onRecordActivity(
            message,
            when (entry.status) {
                OperationStatus.Succeeded -> ActivitySeverity.Success

                OperationStatus.Failed -> ActivitySeverity.Error

                OperationStatus.Running,
                OperationStatus.Interrupted,
                OperationStatus.Indeterminate,
                -> ActivitySeverity.Warning
            },
            entry.completedAtEpochMillis ?: clock(),
            ActivityAction.OpenTaskCenter,
        )
        val scheduled =
            entry.transaction == SdkmanTransaction.RefreshMetadata && scheduledMetadataRefreshTracker.consume(entry.id)
        val claimedRefreshToken = completionUpdate?.claimedRefreshToken
        if (observedNonReady is ZephyrUiState.SdkmanMissing) {
            claimedRefreshToken?.let(::releaseRefreshBusyToken)
            return
        }
        if (!operations.state.value.accepting || !shouldRefreshEntry) {
            claimedRefreshToken?.let(::releaseRefreshBusyToken)
            return
        }
        if (completionUpdate != null && claimedRefreshToken == null) {
            return
        }
        if (!mergePendingPostOperationRefresh(entry = entry, scheduled = scheduled, expectedHydrationEpoch = expectedHydrationEpoch)) {
            claimedRefreshToken?.let(::releaseRefreshBusyToken)
            return
        }
        refreshAfterOperation(
            expectedHydrationEpoch = expectedHydrationEpoch,
            preClaimedToken = claimedRefreshToken,
        )
    }

    private fun shouldRunPostOperationRefresh(entry: OperationJournalEntry): Boolean =
        entry.transaction != SdkmanTransaction.RefreshMetadata || entry.status == OperationStatus.Succeeded

    private fun mergePendingPostOperationRefresh(
        entry: OperationJournalEntry,
        scheduled: Boolean,
        expectedHydrationEpoch: Long,
    ): Boolean {
        while (true) {
            if (hydrationEpoch.value != expectedHydrationEpoch) return false
            val current = pendingPostOperationRefresh.value
            val next = current.merge(entry = entry, scheduled = scheduled)
            if (pendingPostOperationRefresh.compareAndSet(current, next)) {
                if (hydrationEpoch.value != expectedHydrationEpoch) {
                    pendingPostOperationRefresh.compareAndSet(
                        next,
                        PendingPostOperationRefresh(nextVersion = next.nextVersion),
                    )
                    return false
                }
                return true
            }
        }
    }

    private fun isCurrentPostOperationRefresh(
        generation: Long,
        expectedHydrationEpoch: Long,
    ): Boolean = postOperationRefreshSlot.isCurrent(generation) && hydrationEpoch.value == expectedHydrationEpoch

    private fun clearPendingInstalled(version: Long) {
        pendingPostOperationRefresh.update { current ->
            if (current.installed?.version == version) current.copy(installed = null) else current
        }
    }

    private fun clearPendingCatalog(version: Long) {
        pendingPostOperationRefresh.update { current ->
            if (current.catalog?.version == version) current.copy(catalog = null) else current
        }
    }

    private fun clearPendingCliVersion(version: Long) {
        pendingPostOperationRefresh.update { current ->
            if (current.cliVersion?.version == version) current.copy(cliVersion = null) else current
        }
    }

    private fun releaseRefreshBusyToken(token: Long) {
        state.updateReady { ready ->
            if (token in ready.viewModelBusyTokens) {
                ready.withDerivedRefreshing(
                    busyTokens = ready.viewModelBusyTokens - token,
                    liveOperationIds = liveOperationIds,
                )
            } else {
                ready
            }
        }
    }

    /** Read failures are presentation warnings, never execution receipts. */
    internal fun refreshAfterOperation(
        expectedHydrationEpoch: Long = hydrationEpoch.value,
        preClaimedToken: Long? = null,
    ) {
        if (!workScope.isActive || hydrationEpoch.value != expectedHydrationEpoch) {
            preClaimedToken?.let(::releaseRefreshBusyToken)
            return
        }
        val generation = postOperationRefreshSlot.nextGeneration()
        val activeToken = MutableStateFlow(preClaimedToken)
        val releaseToken: () -> Unit = {
            activeToken.getAndUpdate { null }?.let(::releaseRefreshBusyToken)
        }
        val job =
            launchQueuedOperation(CoroutineStart.LAZY) { onAfterUnlock ->
                onAfterUnlock(releaseToken)
                if (!isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) {
                    releaseToken()
                    return@launchQueuedOperation
                }
                val tokenToUse = activeToken.value ?: nextBusyToken()
                val claimed =
                    state.tryUpdateReady(default = false) { ready ->
                        when {
                            !isCurrentPostOperationRefresh(generation, expectedHydrationEpoch) -> {
                                ready to false
                            }

                            tokenToUse in ready.viewModelBusyTokens -> {
                                ready to true
                            }

                            else -> {
                                ready.withDerivedRefreshing(
                                    busyTokens = ready.viewModelBusyTokens + tokenToUse,
                                    liveOperationIds = liveOperationIds,
                                ) to true
                            }
                        }
                    }
                if (!claimed) {
                    releaseToken()
                    return@launchQueuedOperation
                }
                activeToken.value = tokenToUse
                drainPendingPostOperationRefreshes(generation, expectedHydrationEpoch)
            }
        job.invokeOnCompletion {
            releaseToken()
        }
        if (postOperationRefreshSlot.install(generation, job)) {
            job.start()
        } else {
            releaseToken()
        }
    }

    private suspend fun drainPendingPostOperationRefreshes(
        generation: Long,
        expectedHydrationEpoch: Long,
    ) {
        while (true) {
            if (!isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) return
            if (state.value !is ZephyrUiState.Ready) return
            val pending = pendingPostOperationRefresh.value
            if (pending.isEmpty) return
            val shouldContinue =
                when {
                    pending.installed != null -> {
                        drainInstalledCandidatesRefresh(pending.installed, generation, expectedHydrationEpoch)
                    }

                    pending.catalog != null -> {
                        drainCatalogRefresh(pending.catalog, generation, expectedHydrationEpoch)
                    }

                    pending.cliVersion != null -> {
                        drainCliVersionRefresh(pending.cliVersion, generation, expectedHydrationEpoch)
                    }

                    else -> {
                        false
                    }
                }
            if (!shouldContinue) return
        }
    }

    private suspend fun drainInstalledCandidatesRefresh(
        request: PendingInstalledRefresh,
        generation: Long,
        expectedHydrationEpoch: Long,
    ): Boolean =
        runCatchingCancellable {
            val candidates = repository.installedCandidates()
            val invalidatedGenerations =
                state.tryUpdateReady<Pair<Long, Long>?>(default = null) { ready ->
                    if (!isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) {
                        ready to null
                    } else {
                        val invalidated = ready.invalidateStorageInventory().invalidateLocalOnlyAudit()
                        invalidated.withSyncedCandidates(candidates) to
                            (invalidated.storageInventoryGeneration to invalidated.localOnlyAuditGeneration)
                    }
                }
            if (invalidatedGenerations != null) {
                clearPendingInstalled(request.version)
                val (nextStorageGeneration, nextAuditGeneration) = invalidatedGenerations
                onCancelStorageReadUpTo(nextStorageGeneration)
                onCancelLocalOnlyAuditUpTo(nextAuditGeneration)
                onRefreshSelectedDetailIfNeeded(operationErrorMessage(request.entry))
                true
            } else {
                false
            }
        }.getOrElse { failure ->
            if (isCurrentPostOperationRefresh(generation, expectedHydrationEpoch) && state.value is ZephyrUiState.Ready) {
                clearPendingInstalled(request.version)
                publishPostOperationRefreshWarning(request.entry, failure, generation, expectedHydrationEpoch)
                true
            } else {
                false
            }
        }

    private suspend fun drainCatalogRefresh(
        request: PendingCatalogRefresh,
        generation: Long,
        expectedHydrationEpoch: Long,
    ): Boolean =
        runCatchingCancellable {
            val catalog = repository.catalog(refreshMetadata = false)
            val applied =
                state.tryUpdateReady(default = false) { ready ->
                    if (!isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) {
                        ready to false
                    } else {
                        val shouldUpdateOutcome = request.entry.id >= latestCompletedEntryId.value
                        val nextOutcome =
                            if (shouldUpdateOutcome) {
                                if (request.scheduled) {
                                    "Scheduled metadata refresh completed. Loaded ${catalog.size} packages."
                                } else {
                                    val outcomePrefix = request.entry.outcome?.takeIf(String::isNotBlank)
                                    if (outcomePrefix != null) {
                                        "$outcomePrefix Loaded ${catalog.size} packages."
                                    } else {
                                        "Loaded ${catalog.size} packages."
                                    }
                                }
                            } else {
                                ready.lastOutcome
                            }
                        ready.copy(
                            catalog = catalog.withInstalledCandidates(ready.candidates),
                            catalogCachedAtEpochMillis = null,
                            catalogIsCached = false,
                            catalogRefreshGeneration = ready.catalogRefreshGeneration + 1L,
                            lastOutcome = nextOutcome,
                        ) to true
                    }
                }
            if (applied) {
                clearPendingCatalog(request.version)
            }
            applied
        }.getOrElse { failure ->
            if (isCurrentPostOperationRefresh(generation, expectedHydrationEpoch) && state.value is ZephyrUiState.Ready) {
                clearPendingCatalog(request.version)
                publishPostOperationRefreshWarning(request.entry, failure, generation, expectedHydrationEpoch)
                true
            } else {
                false
            }
        }

    private suspend fun drainCliVersionRefresh(
        request: PendingCliVersionRefresh,
        generation: Long,
        expectedHydrationEpoch: Long,
    ): Boolean =
        runCatchingCancellable {
            val version = repository.cliVersion()
            val applied =
                state.tryUpdateReady(default = false) { ready ->
                    if (!isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) {
                        ready to false
                    } else if (version != null) {
                        ready.copy(
                            sdkmanStatus = ready.sdkmanStatus.copy(cliVersion = version),
                        ) to true
                    } else {
                        ready to true
                    }
                }
            if (applied) {
                clearPendingCliVersion(request.version)
            }
            applied
        }.getOrElse { failure ->
            if (isCurrentPostOperationRefresh(generation, expectedHydrationEpoch) && state.value is ZephyrUiState.Ready) {
                clearPendingCliVersion(request.version)
                publishPostOperationRefreshWarning(request.entry, failure, generation, expectedHydrationEpoch)
                true
            } else {
                false
            }
        }

    private fun publishPostOperationRefreshWarning(
        entry: OperationJournalEntry,
        failure: Throwable,
        generation: Long,
        expectedHydrationEpoch: Long,
    ) {
        ZephyrLogger.warn("Post-operation refresh failed for ${entry.transaction.title}.", failure)
        val warning = postOperationRefreshWarning(entry, failureDetail(failure))
        state.updateReady {
            if (isCurrentPostOperationRefresh(generation, expectedHydrationEpoch)) {
                it.withErrorMessage(warning, ledgerFailure = operations.state.value.ledgerFailure)
            } else {
                it
            }
        }
    }
}

private data class PendingInstalledRefresh(
    val entry: OperationJournalEntry,
    val version: Long,
)

private data class PendingCatalogRefresh(
    val entry: OperationJournalEntry,
    val scheduled: Boolean,
    val version: Long,
)

private data class PendingCliVersionRefresh(
    val entry: OperationJournalEntry,
    val version: Long,
)

private data class PendingPostOperationRefresh(
    val installed: PendingInstalledRefresh? = null,
    val catalog: PendingCatalogRefresh? = null,
    val cliVersion: PendingCliVersionRefresh? = null,
    val nextVersion: Long = 1L,
) {
    val isEmpty: Boolean
        get() = installed == null && catalog == null && cliVersion == null

    fun merge(
        entry: OperationJournalEntry,
        scheduled: Boolean,
    ): PendingPostOperationRefresh =
        when (entry.transaction) {
            SdkmanTransaction.RefreshMetadata -> {
                if (entry.status == OperationStatus.Succeeded) {
                    copy(
                        catalog = PendingCatalogRefresh(entry = entry, scheduled = scheduled, version = nextVersion),
                        nextVersion = nextVersion + 1L,
                    )
                } else {
                    this
                }
            }

            SdkmanTransaction.SelfUpdate -> {
                copy(
                    cliVersion = PendingCliVersionRefresh(entry = entry, version = nextVersion),
                    nextVersion = nextVersion + 1L,
                )
            }

            is SdkmanTransaction.Install,
            is SdkmanTransaction.BatchInstall,
            is SdkmanTransaction.SnapshotRestore,
            is SdkmanTransaction.ToolchainActivation,
            is SdkmanTransaction.UpdateActivation,
            is SdkmanTransaction.Uninstall,
            is SdkmanTransaction.BatchUninstall,
            is SdkmanTransaction.SetDefault,
            is SdkmanTransaction.CleanLocalOnly,
            -> {
                copy(
                    installed = PendingInstalledRefresh(entry = entry, version = nextVersion),
                    nextVersion = nextVersion + 1L,
                )
            }
        }
}

private sealed interface ResumeClaim {
    data object LiveTarget : ResumeClaim

    data class ReservedPreview(
        val previewGeneration: Long,
    ) : ResumeClaim
}

internal class ScheduledMetadataRefreshTracker {
    private val admittedOperationIds = MutableStateFlow<Set<Long>>(emptySet())

    fun recordAdmitted(operationId: Long) {
        admittedOperationIds.update { it + operationId }
    }

    fun consume(operationId: Long): Boolean {
        while (true) {
            val current = admittedOperationIds.value
            if (operationId !in current) return false
            if (admittedOperationIds.compareAndSet(current, current - operationId)) return true
        }
    }
}

private enum class SubmissionMode(
    val requireIdle: Boolean,
    val trackScheduledMetadataRefresh: Boolean,
) {
    Immediate(requireIdle = false, trackScheduledMetadataRefresh = false),
    ScheduledMetadataRefresh(requireIdle = true, trackScheduledMetadataRefresh = true),
}

private data class SubmissionClaim(
    val previewGeneration: Long,
    val auditGeneration: Long,
)

private data class CompletionUpdate(
    val storageGeneration: Long,
    val auditGeneration: Long,
    val previewGeneration: Long,
    val claimedRefreshToken: Long?,
)

private sealed interface ConfirmationDecision {
    data class Proceed(
        val transaction: SdkmanTransaction,
        val claim: SubmissionClaim,
    ) : ConfirmationDecision

    data class Rejected(
        val generation: Long,
    ) : ConfirmationDecision
}
