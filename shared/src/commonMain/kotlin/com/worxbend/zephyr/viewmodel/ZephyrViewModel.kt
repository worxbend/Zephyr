package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.operation.OperationAdmission
import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.NoOpActivityStore
import com.worxbend.zephyr.data.NoOpOperationStore
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.data.currentEpochMillis
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.LocalOnlyAudit
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

class ZephyrViewModel(
    private val repository: SdkmanRepository,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val journalExporter: OperationJournalExporter = UnconfiguredJournalExporter,
    private val diagnosticsExporter: DiagnosticsExporter = UnconfiguredDiagnosticsExporter,
    private val readRetryDelaysMillis: List<Long> = listOf(500L, 1_500L),
    private val operationStore: OperationStore = NoOpOperationStore,
    private val activityStore: ActivityStore = NoOpActivityStore,
    private val clock: () -> Long = ::currentEpochMillis,
    localOnlyScanConcurrency: Int = LocalOnlyAudit.DEFAULT_CONCURRENCY_LIMIT,
) {
    private val rootJob = SupervisorJob()
    private val workJob = SupervisorJob(rootJob)
    private val workScope = CoroutineScope(workJob + dispatcher)
    private val activityPersistJob = SupervisorJob(rootJob)
    private val activityPersistScope = CoroutineScope(activityPersistJob + dispatcher)
    private val _state = MutableStateFlow<ZephyrUiState>(ZephyrUiState.Loading)
    val state: StateFlow<ZephyrUiState> = _state
    private val operationMutex = Mutex()
    private val nextBusyTokenCounter = MutableStateFlow(1L)
    private val activeRefreshAllJob = MutableStateFlow<Job?>(null)

    private val activityLedger = ActivityLedgerController(activityStore, activityPersistScope)

    private val transactions: TransactionCoordinator =
        TransactionCoordinator(
            repository = repository,
            operationStore = operationStore,
            dispatcher = dispatcher,
            clock = clock,
            state = _state,
            workScope = workScope,
            nextBusyToken = ::nextBusyToken,
            launchQueuedOperation = ::launchQueuedOperation,
            checkOnline = { reads.checkOnline() },
            onCancelLocalOnlyAuditUpTo = { audits.cancelUpTo(it) },
            onClearLocalOnlyBaseline = { audits.clearBaseline() },
            onCancelStorageReadUpTo = { reads.cancelStorageReadUpTo(it) },
            onRefreshSelectedDetailIfNeeded = { reads.refreshSelectedDetailIfNeeded(it) },
            onRecordActivity = ::recordActivity,
        )

    private val reads: ViewModelReadCoordinator =
        ViewModelReadCoordinator(
            repository = repository,
            journalExporter = journalExporter,
            diagnosticsExporter = diagnosticsExporter,
            readRetryDelaysMillis = readRetryDelaysMillis,
            clock = clock,
            state = _state,
            workScope = workScope,
            operationMutex = operationMutex,
            currentOperationState = { transactions.currentState },
            launchQueuedOperation = ::launchQueuedOperation,
            beginRefresh = ::beginRefresh,
            releaseBusyToken = ::releaseBusyToken,
            onCancelLocalOnlyAuditUpTo = { audits.cancelUpTo(it) },
            onClearLocalOnlyBaseline = { audits.clearBaseline() },
            onFail = { message, cause, shouldPublish ->
                fail(message = message, cause = cause, shouldPublish = shouldPublish)
            },
            activeSubmissionTokens = { transactions.activeBusyTokensSnapshot() },
        )

    private val audits: LocalOnlyAuditCoordinator =
        LocalOnlyAuditCoordinator(
            repository = repository,
            state = _state,
            workScope = workScope,
            operationMutex = operationMutex,
            nextBusyToken = ::nextBusyToken,
            currentOperationState = { transactions.currentState },
            checkOnline = { auditGeneration -> reads.checkOnline(auditGeneration = auditGeneration) },
            onCancelStorageReadUpTo = { reads.cancelStorageReadUpTo(it) },
            onFail = { message, cause, shouldPublish ->
                fail(message = message, cause = cause, shouldPublish = shouldPublish)
            },
            concurrencyLimit = localOnlyScanConcurrency,
        )

    init {
        transactions.startStateProjection()
        refreshAll()
    }

    fun close() {
        transactions.close()
        workScope.cancel()
        rootJob.cancel()
    }

    suspend fun shutdownAndJoin(timeoutMillis: Long = 10_000L): Boolean {
        val budget = ShutdownBudget(timeoutMillis.coerceAtLeast(0L))
        var outcome = ShutdownOutcome()
        var drainingActivity = false
        val executeShutdown: suspend () -> Boolean = {
            try {
                // Stop new operation admissions first, then cancel UI/read/review coroutines
                // so in-flight reviewRemaining/initialize release OperationCoordinator.lifecycle
                // promptly while activityPersistScope stays alive to drain.
                transactions.close()
                workScope.cancel()
                outcome = outcome.copy(persisted = transactions.shutdownAndJoin(budget.remainingMillis()))
                drainingActivity = true
                val drainOutcome = activityLedger.drainPersistenceOutcome(budget.remainingMillis())
                drainingActivity = false
                outcome =
                    outcome.copy(
                        activityDrained = drainOutcome == ActivityLedgerController.DrainOutcome.Drained,
                        activityDrainTimedOut = drainOutcome == ActivityLedgerController.DrainOutcome.TimedOut,
                        activityPersistFailed = drainOutcome == ActivityLedgerController.DrainOutcome.PersistFailed,
                    )
            } catch (cancelled: CancellationException) {
                if (drainingActivity && !outcome.activityDrained) {
                    outcome = outcome.copy(activityDrainTimedOut = true)
                }
                throw cancelled
            } finally {
                rootJob.cancel()
            }
            outcome = outcome.copy(joined = joinRootScope(budget.remainingMillis()))
            true
        }
        val completedWithinBudget =
            try {
                if (budget.totalMillis <= 0L) {
                    executeShutdown()
                } else {
                    withTimeoutOrNull(budget.totalMillis) {
                        executeShutdown()
                    } != null
                }
            } finally {
                close()
            }
        when {
            outcome.activityPersistFailed -> {
                ZephyrLogger.warn("Activity ledger persistence failed during shutdown.")
            }

            outcome.activityDrainTimedOut -> {
                ZephyrLogger.warn("Activity ledger persistence drain timed out during shutdown.")
            }

            !outcome.persisted -> {
                ZephyrLogger.warn("Operation ledger persistence did not complete cleanly during shutdown.")
            }

            !completedWithinBudget -> {
                ZephyrLogger.warn("ViewModel shutdown timed out after ${budget.totalMillis}ms.")
            }
        }
        return outcome.succeeded(completedWithinBudget)
    }

    fun hasPendingOperationPersistence(): Boolean = transactions.hasPendingOperationPersistence()

    suspend fun retryOperationPersistence(): Boolean = transactions.retryOperationPersistence()

    suspend fun retryOperationPersistenceIfNeeded(): Boolean = transactions.retryOperationPersistenceIfNeeded()

    /** In-session recovery after a save failure; the coordinator never overwrites an unreadable ledger. */
    fun retryOperationLedgerSave() = transactions.retryOperationLedgerSave()

    fun refreshAll() {
        if (!workScope.isActive) return
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                operationMutex.withLock {
                    activityLedger.beginReload()
                    val previousReady = _state.getAndUpdate { ZephyrUiState.Loading } as? ZephyrUiState.Ready
                    val nextStorageGeneration =
                        maxOf(
                            (previousReady?.storageInventoryGeneration ?: 0L) + 1L,
                            reads.currentStorageGeneration + 1L,
                        )
                    cancelPendingInteractiveWork(previousReady, nextStorageGeneration)
                    detectAndHydrate(nextStorageGeneration)
                }
            }
        if (!activeRefreshAllJob.compareAndSet(null, job)) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { activeRefreshAllJob.compareAndSet(job, null) }
        cancelPendingInteractiveWork()
        job.start()
    }

    fun navigate(route: ZephyrRoute) {
        if (_state.value !is ZephyrUiState.Ready) return
        reads.cancelDetailRead()
        if (route != ZephyrRoute.Storage) {
            reads.cancelRouteStorageRead()
        }
        val updated =
            _state.tryUpdateReady(default = false) { ready ->
                ready
                    .copy(
                        route = route,
                        previousRoute =
                            when {
                                route !is ZephyrRoute.JdkDetail && route !is ZephyrRoute.SdkDetail -> null
                                ready.route == route -> ready.previousRoute
                                else -> ready.route
                            },
                        selectedCandidate = null,
                        detailLoadingCandidate = null,
                    ).withClearedError() to true
            }
        if (!updated) return
        triggerRouteLoads(route)
    }

    fun goBack() {
        if (_state.value !is ZephyrUiState.Ready) return
        reads.cancelDetailRead()
        val targetRoute =
            _state.tryUpdateReady<ZephyrRoute?>(default = null) { ready ->
                val destination = ready.previousRoute ?: ZephyrRoute.Overview
                ready
                    .copy(
                        route = destination,
                        previousRoute = null,
                        selectedCandidate = null,
                        detailLoadingCandidate = null,
                    ).withClearedError() to destination
            } ?: return
        if (targetRoute != ZephyrRoute.Storage) {
            reads.cancelRouteStorageRead()
        }
        triggerRouteLoads(targetRoute)
    }

    private fun triggerRouteLoads(route: ZephyrRoute) {
        when (route) {
            is ZephyrRoute.JdkDetail -> {
                reads.loadDetail(route.candidate)
            }

            is ZephyrRoute.SdkDetail -> {
                reads.loadDetail(route.candidate)
            }

            ZephyrRoute.BrowseJdks -> {
                reads.ensureCatalog()
                reads.loadDetail("java", trigger = DetailLoadTrigger.PairedNavigation)
            }

            ZephyrRoute.BrowseSdks,
            ZephyrRoute.UpdateCenter,
            -> {
                reads.ensureCatalog()
            }

            ZephyrRoute.Storage -> {
                reads.refreshStorage(queueIfBusy = true)
            }

            ZephyrRoute.Overview,
            ZephyrRoute.InstalledJdk,
            ZephyrRoute.InstalledSdks,
            ZephyrRoute.LocalOnly,
            ZephyrRoute.BatchUninstall,
            ZephyrRoute.Profiles,
            ZephyrRoute.ProjectWorkspaces,
            ZephyrRoute.ProjectImport,
            ZephyrRoute.ProjectExport,
            ZephyrRoute.EnvironmentSnapshot,
            ZephyrRoute.Comparison,
            ZephyrRoute.Diagnostics,
            ZephyrRoute.History,
            ZephyrRoute.Settings,
            ZephyrRoute.About,
            -> {}
        }
    }

    fun clearMessages() {
        if (_state.value !is ZephyrUiState.Ready) return
        activityLedger.acknowledgeFirstUnacknowledged()
        _state.updateReady { ready ->
            ready.copy(
                errorMessage = null,
                lastOutcome = null,
                activityEvents = activityLedger.currentEvents(),
            )
        }
    }

    fun toggleActivityCenter() {
        _state.updateReady { it.copy(activityCenterOpen = !it.activityCenterOpen) }
    }

    fun dismissActivity(eventId: Long) {
        if (_state.value !is ZephyrUiState.Ready) return
        if (activityLedger.acknowledge(eventId)) {
            syncActivityEventsToState()
        }
    }

    fun handleActivityAction(action: ActivityAction) {
        when (action) {
            ActivityAction.OpenTaskCenter -> navigate(ZephyrRoute.History)
        }
        _state.updateReady { it.copy(activityCenterOpen = false) }
    }

    fun requestTransaction(transaction: SdkmanTransaction) = transactions.requestTransaction(transaction)

    fun refreshConnectivity() = reads.refreshConnectivity()

    fun refreshIntegrity() = reads.refreshIntegrity()

    fun retryTransaction(transaction: SdkmanTransaction) = transactions.retryTransaction(transaction)

    fun requestResumeOperation(entryId: Long) = transactions.requestResumeOperation(entryId)

    fun dismissTransaction() = transactions.dismissTransaction()

    fun confirmTransaction(): Deferred<OperationAdmission>? = transactions.confirmTransaction()

    fun exportJournal() = reads.exportJournal()

    fun exportDiagnostics() = reads.exportDiagnostics()

    fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ) = reads.setVersionProtected(candidate, version, protected)

    fun refreshInstalled() = reads.refreshInstalled()

    fun refreshStorage() = reads.refreshStorage()

    fun refreshMetadata(): Deferred<OperationAdmission>? = transactions.submitTransaction(SdkmanTransaction.RefreshMetadata)

    fun refreshMetadataIfIdle() = transactions.refreshMetadataIfIdle()

    fun checkSdkmanUpdates(): Deferred<OperationAdmission>? = transactions.submitTransaction(SdkmanTransaction.SelfUpdate)

    fun scanLocalOnly() = audits.scanLocalOnly()

    fun retryFailedLocalOnlyReads() = audits.retryFailedLocalOnlyReads()

    fun install(
        candidate: String,
        version: String,
    ): Deferred<OperationAdmission>? = transactions.submitTransaction(SdkmanTransaction.Install(candidate, version))

    fun uninstall(
        candidate: String,
        version: String,
    ): Deferred<OperationAdmission>? = transactions.submitTransaction(SdkmanTransaction.Uninstall(candidate, version))

    fun setDefault(
        candidate: String,
        version: String,
    ): Deferred<OperationAdmission>? = transactions.submitTransaction(SdkmanTransaction.SetDefault(candidate, version))

    fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ) = transactions.requestTransaction(SdkmanTransaction.CleanLocalOnly(candidate, versions))

    private suspend fun joinRootScope(budgetMillis: Long): Boolean {
        if (rootJob.isCompleted) return true
        if (budgetMillis <= 0L) return false
        return withTimeoutOrNull(budgetMillis) {
            rootJob.join()
            true
        } ?: false
    }

    private fun cancelPendingInteractiveWork(
        previousReady: ZephyrUiState.Ready? = null,
        nextStorageGeneration: Long? = null,
    ) {
        val invalidated =
            if (previousReady != null) {
                CancelledGenerations(
                    preview = previousReady.transactionPreviewGeneration + 1L,
                    audit = previousReady.localOnlyAuditGeneration + 1L,
                    storage = nextStorageGeneration ?: (previousReady.storageInventoryGeneration + 1L),
                )
            } else {
                _state.tryUpdateReady<CancelledGenerations?>(default = null) { ready ->
                    val nextPreviewGeneration = ready.transactionPreviewGeneration + 1L
                    val invalidatedState = ready.invalidateStorageInventory().invalidateLocalOnlyAudit()
                    invalidatedState.copy(
                        detailLoadingCandidate = null,
                        isCatalogLoading = false,
                        journalExportInProgress = false,
                        diagnosticsExportInProgress = false,
                        pendingTransaction = null,
                        pendingTransactionDiskImpact = null,
                        transactionPreviewLoading = false,
                        transactionPreviewGeneration = nextPreviewGeneration,
                        connectivityStatus = ready.connectivityStatus.restoreNonChecking(),
                    ) to
                        CancelledGenerations(
                            preview = nextPreviewGeneration,
                            audit = invalidatedState.localOnlyAuditGeneration,
                            storage = invalidatedState.storageInventoryGeneration,
                        )
                }
            }
        reads.cancelPendingReads(storageGenerationUpTo = invalidated?.storage)
        transactions.cancelPendingWork(previewGenerationUpTo = invalidated?.preview)
        if (invalidated != null) {
            audits.cancelUpTo(invalidated.audit)
        } else {
            audits.cancelAll()
        }
    }

    private suspend fun detectAndHydrate(nextStorageGeneration: Long) {
        runCatchingCancellable {
            val detected = repository.detect()
            publishDetectedState(detected, nextStorageGeneration, HydrationMode.Primary)
        }.onFailure { failure ->
            ZephyrLogger.error("Initial SDKMAN load failed.", failure)
            recoverFromInitialLoadFailure(failure, nextStorageGeneration)
        }
    }

    private suspend fun recoverFromInitialLoadFailure(
        failure: Throwable,
        nextStorageGeneration: Long,
    ) {
        runCatchingCancellable {
            val detected = repository.detect()
            if (detected.isInstalled) {
                publishDetectedState(
                    detected = detected,
                    nextStorageGeneration = nextStorageGeneration,
                    mode = HydrationMode.Fallback("Initial SDKMAN load failed: ${failureDetail(failure)}"),
                )
            } else {
                activityLedger.endReloadWithoutHydration()
                transactions.clearPendingCompletedEntry()
                _state.value =
                    ZephyrUiState.SdkmanMissing(
                        detected.reason ?: failure.message?.takeIf(String::isNotBlank) ?: "SDKMAN could not be found.",
                    )
            }
        }.onFailure { fallbackFailure ->
            ZephyrLogger.error("Failed to build fallback UI after SDKMAN load failure.", fallbackFailure)
            activityLedger.endReloadWithoutHydration()
            transactions.clearPendingCompletedEntry()
            _state.value =
                ZephyrUiState.SdkmanMissing(
                    failure.message?.takeIf(String::isNotBlank) ?: "SDKMAN could not be loaded.",
                )
        }
    }

    private suspend fun publishDetectedState(
        detected: SdkmanStatus,
        nextStorageGeneration: Long,
        mode: HydrationMode,
    ) {
        if (!detected.isInstalled) {
            activityLedger.endReloadWithoutHydration()
            transactions.clearPendingCompletedEntry()
            _state.value = ZephyrUiState.SdkmanMissing(detected.reason ?: "SDKMAN could not be found.")
            return
        }
        val hydrated =
            hydrateReadyState(
                detected = detected,
                route = ZephyrRoute.Overview,
                storageInventoryGeneration = maxOf(nextStorageGeneration, reads.currentStorageGeneration),
                mode = mode,
            )
        if (hydrated.pendingCompletedEntry != null) {
            transactions.clearPendingCompletedEntry(hydrated.pendingCompletedEntry)
        }
        _state.value = hydrated.ready
        transactions.reconcileHydratedBusyTokens(hydrated.activeBusyTokens)
        transactions.projectOperationState()
        syncActivityEventsToState()
        reads.refreshConnectivity()
    }

    private suspend fun hydrateReadyState(
        detected: SdkmanStatus,
        route: ZephyrRoute,
        storageInventoryGeneration: Long,
        mode: HydrationMode,
    ): HydratedReadyState {
        val snapshot = reads.loadStartupSnapshot(detected, fallbackMode = mode is HydrationMode.Fallback)
        transactions.initialize()
        val activityEvents = activityLedger.reload()
        val pendingCompletedEntry = transactions.peekPendingCompletedEntry()
        val activeBusyTokens = transactions.activeBusyTokensSnapshot()
        val ready =
            buildHydratedReadyState(
                snapshot = snapshot,
                route = route,
                operationState = transactions.currentState,
                activityEvents = activityEvents,
                localOnlyAuditGeneration = audits.currentGeneration,
                storageInventoryGeneration = storageInventoryGeneration,
                transactionPreviewGeneration = transactions.currentPreviewGeneration,
                fallbackError = (mode as? HydrationMode.Fallback)?.fallbackError,
                pendingCompletedEntry = pendingCompletedEntry,
                viewModelBusyTokens = activeBusyTokens,
            )
        return HydratedReadyState(
            ready = ready,
            pendingCompletedEntry = pendingCompletedEntry,
            activeBusyTokens = activeBusyTokens,
        )
    }

    private fun nextBusyToken(): Long = nextBusyTokenCounter.getAndUpdate { it + 1L }

    private fun beginRefresh(dismissPendingReview: Boolean): Long? {
        val token = nextBusyToken()
        val claimed =
            _state.tryUpdateReady<Pair<Long, Long?>?>(default = null) { ready ->
                val operationState = transactions.currentState
                val liveIds = operationState.liveOperationIds
                if (ready.hasActiveOrLiveOperation(liveIds)) {
                    ready to null
                } else {
                    val nextPreviewGeneration =
                        if (dismissPendingReview) ready.transactionPreviewGeneration + 1L else null
                    val base =
                        ready
                            .withDerivedRefreshing(
                                busyTokens = ready.viewModelBusyTokens + token,
                                liveOperationIds = liveIds,
                            ).withClearedError(ledgerFailure = operationState.ledgerFailure)
                            .copy(lastOutcome = null)
                    val updated =
                        if (nextPreviewGeneration != null) {
                            base.copy(
                                pendingTransaction = null,
                                pendingTransactionDiskImpact = null,
                                transactionPreviewLoading = false,
                                transactionPreviewGeneration = nextPreviewGeneration,
                            )
                        } else {
                            base
                        }
                    updated to (token to nextPreviewGeneration)
                }
            } ?: return null
        val (claimedToken, cancelledPreviewGeneration) = claimed
        if (cancelledPreviewGeneration != null) {
            transactions.cancelPendingReviewWork(cancelledPreviewGeneration)
        }
        return claimedToken
    }

    private fun releaseBusyToken(token: Long) {
        _state.updateReady { ready ->
            if (token in ready.viewModelBusyTokens) {
                ready.withDerivedRefreshing(
                    busyTokens = ready.viewModelBusyTokens - token,
                    liveOperationIds = transactions.liveOperationIds,
                )
            } else {
                ready
            }
        }
    }

    private fun launchQueuedOperation(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: suspend (onAfterUnlock: (() -> Unit) -> Unit) -> Unit,
    ): Job =
        workScope.launch(start = start) {
            var afterUnlock: (() -> Unit)? = null
            operationMutex.lock()
            try {
                try {
                    block { cleanup -> afterUnlock = cleanup }
                } finally {
                    operationMutex.unlock()
                }
            } finally {
                afterUnlock?.invoke()
            }
        }

    private fun fail(
        message: String,
        cause: Throwable? = null,
        shouldPublish: (ZephyrUiState.Ready) -> Boolean = { true },
        preserveLedgerError: Boolean = true,
    ) {
        val published =
            _state.tryUpdateReady(default = false) { ready ->
                if (!shouldPublish(ready)) {
                    ready to false
                } else {
                    val ledgerState = transactions.currentState
                    val ledgerError = if (preserveLedgerError) ledgerState.ledgerFailure ?: ready.operationLedgerError else null
                    ready
                        .withDerivedRefreshing(liveOperationIds = ledgerState.liveOperationIds)
                        .copy(
                            operationLedgerError = ledgerError ?: ready.operationLedgerError,
                            operationLedgerRetryAvailable =
                                if (ledgerState.ledgerFailure != null) {
                                    ledgerState.ledgerRetryAvailable
                                } else {
                                    ready.operationLedgerRetryAvailable
                                },
                        ).withErrorMessage(
                            message = message,
                            ledgerFailure = ledgerError,
                            preserveLedgerError = preserveLedgerError,
                        ) to true
                }
            }
        if (!published) return
        ZephyrLogger.warn(message, cause)
        recordActivity(message, ActivitySeverity.Error)
    }

    private fun recordActivity(
        message: String,
        severity: ActivitySeverity,
        timestampEpochMillis: Long = clock(),
        action: ActivityAction? = null,
    ) {
        activityLedger.record(message, severity, timestampEpochMillis, action) ?: return
        syncActivityEventsToState()
    }

    private fun syncActivityEventsToState() {
        _state.updateReady { it.copy(activityEvents = activityLedger.currentEvents()) }
    }
}

private data class CancelledGenerations(
    val preview: Long,
    val audit: Long,
    val storage: Long,
)

private sealed interface HydrationMode {
    data object Primary : HydrationMode

    data class Fallback(
        val fallbackError: String,
    ) : HydrationMode
}

private class ShutdownBudget(
    val totalMillis: Long,
) {
    private val started = TimeSource.Monotonic.markNow()

    fun remainingMillis(): Long = (totalMillis - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
}

private data class HydratedReadyState(
    val ready: ZephyrUiState.Ready,
    val pendingCompletedEntry: OperationJournalEntry?,
    val activeBusyTokens: Set<Long>,
)

private data class ShutdownOutcome(
    val persisted: Boolean = false,
    val activityDrained: Boolean = false,
    val activityDrainTimedOut: Boolean = false,
    val activityPersistFailed: Boolean = false,
    val joined: Boolean = false,
) {
    fun succeeded(completedWithinBudget: Boolean): Boolean = completedWithinBudget && persisted && activityDrained && joined
}
