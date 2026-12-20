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
    private val releaseBusyToken: (Long) -> Unit,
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
    private val scheduledMetadataRefreshTracker = ScheduledMetadataRefreshTracker()
    private val operations = OperationCoordinator(repository, operationStore, dispatcher, clock, ::operationCompleted)

    val currentState: OperationCoordinatorState
        get() = operations.state.value

    val liveOperationIds: Set<Long>
        get() = operations.state.value.liveOperationIds

    val currentPreviewGeneration: Long
        get() = transactionPreviewSlot.currentGeneration

    fun startStateProjection() {
        workScope.launch {
            operations.state.collect { operationState ->
                projectOperationState(expectedState = operationState)
            }
        }
    }

    fun projectOperationState(expectedState: OperationCoordinatorState? = null) {
        state.tryUpdateReady(Unit) { ready ->
            val latest = operations.state.value
            if (expectedState != null && expectedState != latest) {
                return@tryUpdateReady ready to Unit
            }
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
            val withProgress = latest.entries.firstOrNull()?.let(updated::withBatchProgress) ?: updated
            withProgress to Unit
        }
    }

    suspend fun initialize() {
        operations.initialize()
    }

    fun close() {
        operations.close()
    }

    suspend fun shutdownAndJoin(timeoutMillis: Long): Boolean = operations.shutdownAndJoin(timeoutMillis)

    suspend fun retryOperationPersistence(): Boolean {
        val saved = operations.retryPersistence()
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
                    if (saved) {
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
        transactionPreviewSlot.cancelUpTo(previewGenerationUpTo)
    }

    fun cancelPendingWork(previewGenerationUpTo: Long?) {
        resumeReviewSlot.cancel()
        scheduledMetadataRefreshSlot.cancel()
        ledgerRetrySlot.cancel()
        if (previewGenerationUpTo != null) {
            transactionPreviewSlot.cancelUpTo(previewGenerationUpTo)
        } else {
            transactionPreviewSlot.cancel()
        }
    }

    fun requestTransaction(
        transaction: SdkmanTransaction,
        canProceed: () -> Boolean = { true },
    ) {
        if (!workScope.isActive) return
        val previewGeneration =
            state.tryUpdateReady(default = null) { ready ->
                when {
                    !canProceed() -> {
                        ready to null
                    }

                    ready.operationLedgerError != null -> {
                        ready.copy(errorMessage = ready.operationLedgerError) to null
                    }

                    ready.hasActiveOrLiveOperation(liveOperationIds) || ready.pendingTransaction != null -> {
                        ready to null
                    }

                    transaction is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(transaction) -> {
                        ready.withErrorMessage(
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
                state.updateReady {
                    if (it.transactionPreviewGeneration == previewGeneration) {
                        it.copy(transactionPreviewLoading = false)
                    } else {
                        it
                    }
                }
            }
        }
        if (transactionPreviewSlot.installForGeneration(previewGeneration, job)) {
            job.start()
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
        val live = operations.state.value.liveOperationIds
        // A live owner keeps the coordinator lifecycle until it finishes; reviewing another task would wait silently.
        // The live entry itself falls through so the coordinator still reports Busy for it.
        if (entryId !in live && live.isNotEmpty()) {
            state.updateReady {
                it.withErrorMessage("Wait for the running task to finish before reviewing another task.")
            }
            return
        }
        val generation = resumeReviewSlot.nextGeneration()
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                runCatchingCancellable {
                    operations.reviewRemaining(entryId)
                }.onSuccess { review ->
                    if (!resumeReviewSlot.isCurrent(generation)) return@onSuccess
                    publishResumeReview(generation, review)
                }.onFailure { failure ->
                    if (!resumeReviewSlot.isCurrent(generation)) return@onFailure
                    ZephyrLogger.warn("Task resume review failed for operation #$entryId.", failure)
                    updateReadyIfCurrentResume(generation) {
                        it.withErrorMessage("Unable to review remaining task steps: ${failureDetail(failure)}")
                    }
                }
            }
        if (resumeReviewSlot.install(generation, job)) {
            job.start()
        }
    }

    fun dismissTransaction() {
        resumeReviewSlot.cancel()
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
        val submissionToken = nextBusyToken()
        val decision =
            state.tryUpdateReady<ConfirmationDecision?>(default = null) { ready ->
                val pending = ready.pendingTransaction ?: return@tryUpdateReady ready to null
                when {
                    ready.operationLedgerError != null -> {
                        val nextGeneration = ready.transactionPreviewGeneration + 1L
                        ready
                            .clearPendingReview(nextGeneration)
                            .withErrorMessage(ready.operationLedgerError) to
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
            } ?: return null
        return when (decision) {
            is ConfirmationDecision.Rejected -> {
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
        if (
            ready.operationLedgerError != null ||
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
        review: OperationReview,
    ) {
        when (review) {
            OperationReview.Busy -> {
                updateReadyIfCurrentResume(generation) {
                    it.withErrorMessage("This task is still owned by a live operation.")
                }
            }

            is OperationReview.Rejected -> {
                updateReadyIfCurrentResume(generation) { it.withErrorMessage(review.reason) }
            }

            is OperationReview.Reviewed -> {
                if (review.transaction != null) {
                    requestTransaction(review.transaction) { resumeReviewSlot.isCurrent(generation) }
                } else {
                    updateReadyIfCurrentResume(generation) {
                        it.copy(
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

    private inline fun updateReadyIfCurrentResume(
        generation: Long,
        crossinline transform: (ZephyrUiState.Ready) -> ZephyrUiState.Ready,
    ) {
        state.updateReady { ready ->
            if (resumeReviewSlot.isCurrent(generation)) transform(ready) else ready
        }
    }

    private fun submitTransaction(
        transaction: SdkmanTransaction,
        mode: SubmissionMode,
    ): Deferred<OperationAdmission>? {
        val submissionToken = nextBusyToken()
        val claim =
            state.tryUpdateReady<SubmissionClaim?>(default = null) { ready ->
                if (
                    mode.requireIdle &&
                    (
                        ready.operationLedgerError != null ||
                            ready.hasActiveOrLiveOperation(liveOperationIds) ||
                            ready.pendingTransaction != null
                    )
                ) {
                    ready to null
                } else {
                    ready.claimSubmission(submissionToken, liveOperationIds)
                }
            } ?: return null
        return dispatchClaimedSubmission(
            transaction = transaction,
            mode = mode,
            submissionToken = submissionToken,
            claim = claim,
        )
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
        cancelPendingReviewWork(claim.previewGeneration)
        onCancelLocalOnlyAuditUpTo(claim.auditGeneration)
        val admission =
            try {
                operations.submit(transaction) { operationId ->
                    if (mode.trackScheduledMetadataRefresh) {
                        scheduledMetadataRefreshTracker.recordAdmitted(operationId)
                    }
                    releaseBusyToken(submissionToken)
                }
            } catch (failure: Throwable) {
                releaseSubmissionClaim(submissionToken, claim.previewGeneration)
                throw failure
            }
        val watcher =
            workScope.launch(start = CoroutineStart.LAZY) {
                when (val result = admission.await()) {
                    is OperationAdmission.Accepted -> {
                        releaseSubmissionClaim(submissionToken, claim.previewGeneration)
                    }

                    is OperationAdmission.Rejected -> {
                        releaseSubmissionClaim(submissionToken, claim.previewGeneration, errorMessage = result.reason)
                    }
                }
            }
        watcher.invokeOnCompletion { cause ->
            if (cause != null) {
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

    private fun operationCompleted(entry: OperationJournalEntry) {
        onClearLocalOnlyBaseline()
        val message = entry.outcome.orEmpty()
        val invalidatedGenerations =
            state.tryUpdateReady<InvalidatedGenerations?>(default = null) { ready ->
                val operationState = operations.state.value
                val nextPreviewGeneration = ready.transactionPreviewGeneration + 1L
                val invalidated = ready.invalidateStorageInventory().invalidateLocalOnlyAudit()
                invalidated
                    .withOperationReceiptStatus(entry)
                    .withBatchProgress(entry)
                    .withDerivedRefreshing(liveOperationIds = operationState.liveOperationIds)
                    .clearPendingReview(nextPreviewGeneration)
                    .copy(
                        operationJournal = operationState.entries,
                        liveOperationIds = operationState.liveOperationIds,
                        operationLedgerError = operationState.ledgerFailure,
                        operationLedgerRetryAvailable = operationState.ledgerRetryAvailable,
                        lastOutcome = message,
                        errorMessage = operationState.ledgerFailure ?: operationErrorMessage(entry),
                    ) to
                    InvalidatedGenerations(
                        storage = invalidated.storageInventoryGeneration,
                        audit = invalidated.localOnlyAuditGeneration,
                        preview = nextPreviewGeneration,
                    )
            }
        if (invalidatedGenerations != null) {
            onCancelStorageReadUpTo(invalidatedGenerations.storage)
            onCancelLocalOnlyAuditUpTo(invalidatedGenerations.audit)
            cancelPendingReviewWork(invalidatedGenerations.preview)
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
        if (!operations.state.value.accepting) return
        refreshAfterOperation(entry, scheduled)
    }

    /** Read failures are presentation warnings, never execution receipts. */
    private fun refreshAfterOperation(
        entry: OperationJournalEntry,
        scheduled: Boolean,
    ) {
        launchQueuedOperation(CoroutineStart.DEFAULT) { onAfterUnlock ->
            val token = nextBusyToken()
            state.updateReady { ready ->
                ready.withDerivedRefreshing(
                    busyTokens = ready.viewModelBusyTokens + token,
                    liveOperationIds = liveOperationIds,
                )
            }
            onAfterUnlock {
                state.updateReady { ready ->
                    ready.withDerivedRefreshing(
                        busyTokens = ready.viewModelBusyTokens - token,
                        liveOperationIds = liveOperationIds,
                    )
                }
            }
            runCatchingCancellable {
                when (entry.transaction) {
                    SdkmanTransaction.RefreshMetadata -> {
                        if (entry.status == OperationStatus.Succeeded) {
                            val catalog = repository.catalog(refreshMetadata = false)
                            state.updateReady {
                                it.copy(
                                    catalog = catalog.withInstalledCandidates(it.candidates),
                                    catalogCachedAtEpochMillis = null,
                                    catalogIsCached = false,
                                    lastOutcome =
                                        if (scheduled) {
                                            "Scheduled metadata refresh completed. Loaded ${catalog.size} packages."
                                        } else {
                                            val outcomePrefix = entry.outcome?.takeIf(String::isNotBlank)
                                            if (outcomePrefix != null) {
                                                "$outcomePrefix Loaded ${catalog.size} packages."
                                            } else {
                                                "Loaded ${catalog.size} packages."
                                            }
                                        },
                                )
                            }
                        }
                    }

                    SdkmanTransaction.SelfUpdate -> {
                        val version = repository.cliVersion()
                        if (version != null) {
                            state.updateReady {
                                it.copy(
                                    sdkmanStatus = it.sdkmanStatus.copy(cliVersion = version),
                                )
                            }
                        }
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
                        val candidates = repository.installedCandidates()
                        state.updateReady { it.withSyncedCandidates(candidates) }
                        onRefreshSelectedDetailIfNeeded(operationErrorMessage(entry))
                    }
                }
            }.onFailure { failure ->
                ZephyrLogger.warn("Post-operation refresh failed for ${entry.transaction.title}.", failure)
                val warning = postOperationRefreshWarning(entry, failureDetail(failure))
                state.updateReady {
                    it.withErrorMessage(warning, ledgerFailure = operations.state.value.ledgerFailure)
                }
            }
        }
    }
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

private data class InvalidatedGenerations(
    val storage: Long,
    val audit: Long,
    val preview: Long,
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
