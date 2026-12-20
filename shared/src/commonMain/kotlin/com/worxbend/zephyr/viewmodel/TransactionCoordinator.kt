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
        workScope.launch {
            val saved = operations.retryPersistence()
            val latest = operations.state.value
            state.updateReady { ready ->
                if (saved) {
                    ready.copy(
                        operationLedgerError = latest.ledgerFailure,
                        operationLedgerRetryAvailable = latest.ledgerRetryAvailable,
                        lastOutcome = "Task ledger saved. New tasks can start again.",
                        errorMessage = latest.ledgerFailure,
                    )
                } else {
                    ready.copy(
                        operationLedgerError = latest.ledgerFailure,
                        operationLedgerRetryAvailable = latest.ledgerRetryAvailable,
                        errorMessage = latest.ledgerFailure ?: "Task ledger could not be saved.",
                    )
                }
            }
        }
    }

    fun cancelPendingWork(previewGenerationUpTo: Long?) {
        resumeReviewSlot.cancel()
        scheduledMetadataRefreshSlot.cancel()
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
                                .withErrorMessage("This operation requires the SDKMAN service, but Zephyr is offline.")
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
                    if (it.transactionPreviewGeneration == previewGeneration) {
                        it.copy(
                            pendingTransaction = transaction,
                            pendingTransactionDiskImpact = estimate,
                            transactionPreviewLoading = false,
                        )
                    } else {
                        it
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
        resumeReviewSlot.cancel()
        val decision =
            state.tryUpdateReady<ConfirmationDecision?>(default = null) { ready ->
                val pending = ready.pendingTransaction ?: return@tryUpdateReady ready to null
                val nextGeneration = ready.transactionPreviewGeneration + 1L
                val cleared =
                    ready.copy(
                        pendingTransaction = null,
                        pendingTransactionDiskImpact = null,
                        transactionPreviewLoading = false,
                        transactionPreviewGeneration = nextGeneration,
                    )
                when {
                    ready.operationLedgerError != null -> {
                        cleared.withErrorMessage(ready.operationLedgerError) to
                            ConfirmationDecision.Rejected(nextGeneration)
                    }

                    pending is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(pending) -> {
                        cleared.withErrorMessage(
                            "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                        ) to ConfirmationDecision.Rejected(nextGeneration)
                    }

                    else -> {
                        cleared to ConfirmationDecision.Proceed(pending, nextGeneration)
                    }
                }
            } ?: return null
        return when (decision) {
            is ConfirmationDecision.Rejected -> {
                transactionPreviewSlot.cancelUpTo(decision.generation)
                null
            }

            is ConfirmationDecision.Proceed -> {
                transactionPreviewSlot.cancelUpTo(decision.generation)
                submitTransaction(decision.transaction)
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
            state.tryUpdateReady(default = null) { ready ->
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
                    val previewGeneration = ready.transactionPreviewGeneration + 1L
                    val auditInvalidated = ready.invalidateLocalOnlyAudit()
                    // The busy token marks admission. The generation bump supersedes any disk-impact preview,
                    // so the preview flag is cleared rather than reused as an admission label.
                    auditInvalidated
                        .withDerivedRefreshing(
                            busyTokens = ready.viewModelBusyTokens + submissionToken,
                            liveOperationIds = liveOperationIds,
                        ).copy(
                            pendingTransaction = null,
                            pendingTransactionDiskImpact = null,
                            transactionPreviewLoading = false,
                            transactionPreviewGeneration = previewGeneration,
                        ).withClearedError() to
                        SubmissionClaim(
                            previewGeneration = previewGeneration,
                            auditGeneration = auditInvalidated.localOnlyAuditGeneration,
                        )
                }
            } ?: return null
        resumeReviewSlot.cancel()
        transactionPreviewSlot.cancelUpTo(claim.previewGeneration)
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
            if (errorMessage != null) {
                updated.copy(transactionPreviewLoading = previewLoading, errorMessage = errorMessage)
            } else {
                updated.copy(transactionPreviewLoading = previewLoading)
            }
        }
    }

    private fun operationCompleted(entry: OperationJournalEntry) {
        onClearLocalOnlyBaseline()
        val message = entry.outcome.orEmpty()
        val invalidatedGenerations =
            state.tryUpdateReady<Pair<Long, Long>?>(default = null) { ready ->
                val operationState = operations.state.value
                val invalidated = ready.invalidateStorageInventory().invalidateLocalOnlyAudit()
                invalidated
                    .withOperationReceiptStatus(entry)
                    .withBatchProgress(entry)
                    .withDerivedRefreshing(liveOperationIds = operationState.liveOperationIds)
                    .copy(
                        operationJournal = operationState.entries,
                        liveOperationIds = operationState.liveOperationIds,
                        operationLedgerError = operationState.ledgerFailure,
                        operationLedgerRetryAvailable = operationState.ledgerRetryAvailable,
                        transactionPreviewLoading = false,
                        lastOutcome = message,
                        errorMessage = operationState.ledgerFailure ?: operationErrorMessage(entry),
                    ) to (invalidated.storageInventoryGeneration to invalidated.localOnlyAuditGeneration)
            }
        if (invalidatedGenerations != null) {
            val (nextStorageGeneration, nextAuditGeneration) = invalidatedGenerations
            onCancelStorageReadUpTo(nextStorageGeneration)
            onCancelLocalOnlyAuditUpTo(nextAuditGeneration)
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
                    ready
                        .withDerivedRefreshing(
                            busyTokens = ready.viewModelBusyTokens - token,
                            liveOperationIds = liveOperationIds,
                        ).copy(isCatalogLoading = false)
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
                        state.updateReady {
                            it.copy(
                                candidates = candidates,
                                catalog = it.catalog.withInstalledCandidates(candidates),
                            )
                        }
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

private sealed interface ConfirmationDecision {
    data class Proceed(
        val transaction: SdkmanTransaction,
        val generation: Long,
    ) : ConfirmationDecision

    data class Rejected(
        val generation: Long,
    ) : ConfirmationDecision
}
