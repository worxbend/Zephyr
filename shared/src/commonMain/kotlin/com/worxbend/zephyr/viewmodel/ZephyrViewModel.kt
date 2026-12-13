package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.application.operation.OperationAdmission
import com.worxbend.zephyr.application.operation.OperationCoordinator
import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.application.operation.OperationReview
import com.worxbend.zephyr.application.operation.SDKMAN_UPDATED_OUTCOME
import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.NoOpActivityStore
import com.worxbend.zephyr.data.NoOpOperationStore
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.data.currentEpochMillis
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.BatchInstallProgress
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.BatchUninstallProgress
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateMetadataStatus
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.LocalOnlyAudit
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.ReadRetryStatus
import com.worxbend.zephyr.domain.RetryableReadOperation
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.SnapshotRestoreProgress
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.cleanupEligibility
import com.worxbend.zephyr.domain.requiresNetwork
import com.worxbend.zephyr.domain.withInstalledCandidates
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

sealed interface ZephyrRoute {
    data object Overview : ZephyrRoute

    data object InstalledJdk : ZephyrRoute

    data object InstalledSdks : ZephyrRoute

    data object BrowseJdks : ZephyrRoute

    data object BrowseSdks : ZephyrRoute

    data object LocalOnly : ZephyrRoute

    data object Storage : ZephyrRoute

    data object UpdateCenter : ZephyrRoute

    data object BatchUninstall : ZephyrRoute

    data object Profiles : ZephyrRoute

    data object ProjectWorkspaces : ZephyrRoute

    data object ProjectImport : ZephyrRoute

    data object ProjectExport : ZephyrRoute

    data object EnvironmentSnapshot : ZephyrRoute

    data object Comparison : ZephyrRoute

    data object Diagnostics : ZephyrRoute

    data object History : ZephyrRoute

    data object Settings : ZephyrRoute

    data object About : ZephyrRoute

    data class JdkDetail(
        val candidate: String = "java",
    ) : ZephyrRoute

    data class SdkDetail(
        val candidate: String,
    ) : ZephyrRoute
}

sealed interface ZephyrUiState {
    data object Loading : ZephyrUiState

    data class SdkmanMissing(
        val message: String,
    ) : ZephyrUiState

    data class Ready(
        val sdkmanStatus: SdkmanStatus,
        val route: ZephyrRoute,
        val previousRoute: ZephyrRoute?,
        val candidates: List<Candidate>,
        val catalog: List<CandidateCatalogItem>,
        val catalogCachedAtEpochMillis: Long? = null,
        val catalogIsCached: Boolean = false,
        val selectedCandidate: Candidate?,
        val isRefreshing: Boolean,
        val isCatalogLoading: Boolean,
        val localOnlyScanInProgress: Boolean,
        val localOnlyScanProgress: LocalOnlyScanProgress? = null,
        val storageInventory: StorageInventory? = null,
        val storageScanInProgress: Boolean = false,
        val detailLoadingCandidate: String? = null,
        val errorMessage: String?,
        val lastOutcome: String?,
        val pendingTransaction: SdkmanTransaction? = null,
        val pendingTransactionDiskImpact: DiskImpactEstimate? = null,
        val transactionPreviewLoading: Boolean = false,
        val operationJournal: List<OperationJournalEntry> = emptyList(),
        val activityEvents: List<ActivityEvent> = emptyList(),
        val activityCenterOpen: Boolean = false,
        val journalExportInProgress: Boolean = false,
        val diagnosticsExportInProgress: Boolean = false,
        val batchInstallProgress: List<BatchInstallProgress> = emptyList(),
        val batchUninstallProgress: List<BatchUninstallProgress> = emptyList(),
        val snapshotRestoreProgress: List<SnapshotRestoreProgress> = emptyList(),
        val updateActivationProgress: List<SnapshotRestoreProgress> = emptyList(),
        val protectedVersions: Set<ProtectedVersion> = emptySet(),
        val connectivityStatus: ConnectivityStatus = ConnectivityStatus(ConnectivityState.Unknown),
        val integrityChecks: List<IntegrityCheck> = emptyList(),
        val readRetryStatus: ReadRetryStatus? = null,
        val liveOperationIds: Set<Long> = emptySet(),
        val operationLedgerError: String? = null,
        // Kept in the same CAS state as findings so invalidation fences every publication.
        val localOnlyAuditGeneration: Long = 0L,
        val storageInventoryGeneration: Long = 0L,
        val transactionPreviewGeneration: Long = 0L,
        val viewModelBusyTokens: Set<Long> = emptySet(),
    ) : ZephyrUiState
}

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
    private val connectivityMutex = Mutex()
    private val activityStoreMutex = Mutex()
    private val localOnlyAudit = LocalOnlyAudit(localOnlyScanConcurrency)
    private val localOnlyBaseline = MutableStateFlow<LocalOnlyAuditBaseline?>(null)
    private val nextActivityId = MutableStateFlow(1L)
    private val nextBusyToken = MutableStateFlow(1L)
    private val activityLedgerReadable = MutableStateFlow(false)
    private val pendingActivityPersistJobs = MutableStateFlow<Set<Job>>(emptySet())
    private val detailReadSlot = GenerationJobSlot()
    private val transactionPreviewSlot = GenerationJobSlot()
    private val localOnlyAuditSlot = GenerationJobSlot()
    private val resumeReviewSlot = GenerationJobSlot()
    private val activeRefreshAllJob = MutableStateFlow<Job?>(null)
    private val scheduledMetadataRefreshTracker = ScheduledMetadataRefreshTracker()
    private val operations = OperationCoordinator(repository, operationStore, dispatcher, clock, ::operationCompleted)

    init {
        workScope.launch {
            operations.state.collect { operationState ->
                projectOperationState(expectedState = operationState)
            }
        }
        refreshAll()
    }

    private fun projectOperationState(expectedState: OperationCoordinatorState? = null) {
        _state.tryUpdateReady(Unit) { ready ->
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
                        errorMessage = nextErrorMessage,
                    )
            val withProgress = latest.entries.firstOrNull()?.let(updated::withBatchProgress) ?: updated
            withProgress to Unit
        }
    }

    fun close() {
        operations.close()
        workScope.cancel()
        rootJob.cancel()
    }

    suspend fun shutdownAndJoin(timeoutMillis: Long = 10_000L): Boolean {
        val budget = ShutdownBudget(timeoutMillis.coerceAtLeast(0L))
        var outcome = ShutdownOutcome()
        var drainingActivity = false
        val completedWithinBudget =
            try {
                withTimeoutOrNull(budget.totalMillis) {
                    try {
                        // Stop new operation admissions first, then cancel UI/read/review coroutines
                        // so in-flight reviewRemaining/initialize release OperationCoordinator.lifecycle
                        // promptly while activityPersistScope stays alive to drain.
                        operations.close()
                        workScope.cancel()
                        outcome = outcome.copy(persisted = operations.shutdownAndJoin(budget.remainingMillis()))
                        drainingActivity = true
                        val activityDrained = drainActivityPersistence(budget.remainingMillis())
                        drainingActivity = false
                        outcome =
                            outcome.copy(
                                activityDrained = activityDrained,
                                activityDrainTimedOut = !activityDrained,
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
                } != null
            } finally {
                operations.close()
                workScope.cancel()
                rootJob.cancel()
            }
        if (outcome.activityDrainTimedOut) {
            ZephyrLogger.warn("Activity ledger persistence drain timed out during shutdown.")
        } else if (!completedWithinBudget) {
            ZephyrLogger.warn("ViewModel shutdown timed out after ${budget.totalMillis}ms.")
        }
        return outcome.succeeded(completedWithinBudget)
    }

    private suspend fun drainActivityPersistence(budgetMillis: Long): Boolean {
        if (budgetMillis <= 0L) {
            return pendingActivityPersistJobs.value.isEmpty() && !activityStoreMutex.isLocked
        }
        return withTimeoutOrNull(budgetMillis) {
            while (true) {
                val pending = pendingActivityPersistJobs.value
                if (pending.isEmpty()) break
                pending.forEach { it.join() }
            }
            activityStoreMutex.withLock {}
            true
        } ?: false
    }

    private suspend fun joinRootScope(budgetMillis: Long): Boolean {
        if (rootJob.isCompleted) return true
        if (budgetMillis <= 0L) return false
        return withTimeoutOrNull(budgetMillis) {
            rootJob.join()
            true
        } ?: false
    }

    suspend fun retryOperationPersistence(): Boolean = operations.retryPersistence()

    fun refreshAll() {
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                operationMutex.withLock {
                    val previousReady = _state.getAndUpdate { ZephyrUiState.Loading } as? ZephyrUiState.Ready
                    val nextStorageGeneration = (previousReady?.storageInventoryGeneration ?: 0L) + 1L
                    detailReadSlot.cancel()
                    resumeReviewSlot.cancel()
                    transactionPreviewSlot.cancelUpTo(
                        (previousReady?.transactionPreviewGeneration ?: transactionPreviewSlot.currentGeneration) + 1L,
                    )
                    localOnlyAuditSlot.cancelUpTo(
                        (previousReady?.localOnlyAuditGeneration ?: localOnlyAuditSlot.currentGeneration) + 1L,
                    )
                    localOnlyBaseline.value = null
                    runCatchingCancellable {
                        val detected = repository.detect()
                        if (!detected.isInstalled) {
                            _state.value = ZephyrUiState.SdkmanMissing(detected.reason ?: "SDKMAN could not be found.")
                        } else {
                            _state.value =
                                hydrateReadyState(
                                    detected = detected,
                                    route = ZephyrRoute.Overview,
                                    storageInventoryGeneration = nextStorageGeneration,
                                    mode = HydrationMode.Primary,
                                )
                            projectOperationState()
                            refreshConnectivity()
                        }
                    }.onFailure { failure ->
                        ZephyrLogger.error("Initial SDKMAN load failed.", failure)
                        runCatchingCancellable {
                            val detected = repository.detect()
                            if (detected.isInstalled) {
                                _state.value =
                                    hydrateReadyState(
                                        detected = detected,
                                        route = ZephyrRoute.Overview,
                                        storageInventoryGeneration = nextStorageGeneration,
                                        mode = HydrationMode.Fallback("Initial SDKMAN load failed: ${failureDetail(failure)}"),
                                    )
                                projectOperationState()
                                refreshConnectivity()
                            } else {
                                _state.value =
                                    ZephyrUiState.SdkmanMissing(
                                        detected.reason ?: failure.message?.takeIf(String::isNotBlank) ?: "SDKMAN could not be found.",
                                    )
                            }
                        }.onFailure { fallbackFailure ->
                            ZephyrLogger.error("Failed to build fallback UI after SDKMAN load failure.", fallbackFailure)
                            _state.value =
                                ZephyrUiState.SdkmanMissing(
                                    failure.message?.takeIf(String::isNotBlank) ?: "SDKMAN could not be loaded.",
                                )
                        }
                    }
                }
            }
        if (!activeRefreshAllJob.compareAndSet(null, job)) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { activeRefreshAllJob.compareAndSet(job, null) }
        val invalidated =
            _state.tryUpdateReady(default = null) { ready ->
                val nextPreviewGeneration = ready.transactionPreviewGeneration + 1L
                val nextAuditGeneration = ready.localOnlyAuditGeneration + 1L
                ready.copy(
                    detailLoadingCandidate = null,
                    transactionPreviewLoading = false,
                    transactionPreviewGeneration = nextPreviewGeneration,
                    localOnlyScanInProgress = false,
                    localOnlyScanProgress = null,
                    localOnlyAuditGeneration = nextAuditGeneration,
                ) to (nextPreviewGeneration to nextAuditGeneration)
            }
        detailReadSlot.cancel()
        resumeReviewSlot.cancel()
        if (invalidated != null) {
            val (nextPreviewGeneration, nextAuditGeneration) = invalidated
            transactionPreviewSlot.cancelUpTo(nextPreviewGeneration)
            localOnlyAuditSlot.cancelUpTo(nextAuditGeneration)
        } else {
            transactionPreviewSlot.cancel()
            localOnlyAuditSlot.cancel()
        }
        localOnlyBaseline.value = null
        job.start()
    }

    private suspend fun hydrateReadyState(
        detected: SdkmanStatus,
        route: ZephyrRoute,
        storageInventoryGeneration: Long,
        mode: HydrationMode,
    ): ZephyrUiState.Ready {
        val version =
            loadWithWarning(
                logMessage = "Unable to read SDKMAN CLI version.",
                warningPrefix = "SDKMAN CLI version could not be read",
                defaultValue = null,
            ) { repository.cliVersion() }
        val status = detected.copy(cliVersion = version.value)
        val candidates =
            when (mode) {
                HydrationMode.Primary -> {
                    LoadResult(repository.installedCandidates())
                }

                is HydrationMode.Fallback -> {
                    loadWithWarning(
                        logMessage = "Unable to load installed SDKMAN candidates during startup recovery.",
                        warningPrefix = "Installed SDKMAN candidates could not be read",
                        defaultValue = emptyList(),
                    ) { repository.installedCandidates() }
                }
            }
        val cachedCatalog =
            loadWithWarning(
                logMessage = "Unable to load cached candidate catalog.",
                warningPrefix = "Cached candidate catalog could not be loaded",
                defaultValue = null,
            ) { repository.cachedCatalog() }
        val protectedVersions = loadProtectedVersions()
        val integrityChecks = loadIntegrityChecks()
        operations.initialize()
        val activityEvents = loadActivityEvents()
        val operationState = operations.state.value
        val operationJournal = operationState.entries
        val ledgerFailure = operationState.ledgerFailure
        val startupError =
            listOfNotNull(
                (mode as? HydrationMode.Fallback)?.fallbackError?.takeIf(String::isNotBlank),
                version.warning,
                candidates.warning,
                cachedCatalog.warning,
                protectedVersions.warning,
                integrityChecks.warning,
                activityEvents.warning,
            ).takeIf { it.isNotEmpty() }?.joinToString(" ")
        val combinedError =
            listOfNotNull(
                ledgerFailure?.takeIf(String::isNotBlank),
                startupError,
            ).takeIf { it.isNotEmpty() }?.joinToString(" ")
        val catalogCache = cachedCatalog.value
        val ready =
            ZephyrUiState.Ready(
                sdkmanStatus = status,
                route = route,
                previousRoute = null,
                candidates = candidates.value,
                catalog = catalogCache?.items.orEmpty().withInstalledCandidates(candidates.value),
                catalogCachedAtEpochMillis = catalogCache?.cachedAtEpochMillis,
                catalogIsCached = catalogCache != null,
                selectedCandidate = null,
                isRefreshing = operationState.liveOperationIds.isNotEmpty(),
                isCatalogLoading = false,
                localOnlyScanInProgress = false,
                errorMessage = combinedError,
                lastOutcome =
                    when (mode) {
                        HydrationMode.Primary -> "Loaded ${candidates.value.size} installed SDKMAN package(s)."
                        is HydrationMode.Fallback -> null
                    },
                operationJournal = operationJournal,
                operationLedgerError = ledgerFailure,
                liveOperationIds = operationState.liveOperationIds,
                activityEvents = activityEvents.value,
                protectedVersions = protectedVersions.value,
                integrityChecks = integrityChecks.value,
                localOnlyAuditGeneration = localOnlyAuditSlot.currentGeneration,
                storageInventoryGeneration = storageInventoryGeneration,
                transactionPreviewGeneration = transactionPreviewSlot.currentGeneration,
            )
        return operationJournal.firstOrNull()?.let(ready::withBatchProgress) ?: ready
    }

    fun navigate(route: ZephyrRoute) {
        if (_state.value !is ZephyrUiState.Ready) return
        detailReadSlot.cancel()
        _state.updateReady { ready ->
            ready.copy(
                route = route,
                previousRoute = if (route is ZephyrRoute.JdkDetail || route is ZephyrRoute.SdkDetail) ready.route else null,
                selectedCandidate = null,
                detailLoadingCandidate = null,
                errorMessage = null,
            )
        }
        when (route) {
            is ZephyrRoute.JdkDetail -> {
                loadDetail(route.candidate)
            }

            is ZephyrRoute.SdkDetail -> {
                loadDetail(route.candidate)
            }

            ZephyrRoute.BrowseJdks -> {
                ensureCatalog()
                loadDetail("java")
            }

            ZephyrRoute.BrowseSdks -> {
                ensureCatalog()
            }

            ZephyrRoute.UpdateCenter -> {
                ensureCatalog()
            }

            ZephyrRoute.Storage -> {
                refreshStorage()
            }

            else -> {}
        }
    }

    fun goBack() {
        if (_state.value !is ZephyrUiState.Ready) return
        detailReadSlot.cancel()
        _state.updateReady { ready ->
            ready.copy(
                route = ready.previousRoute ?: ZephyrRoute.Overview,
                previousRoute = null,
                selectedCandidate = null,
                detailLoadingCandidate = null,
                errorMessage = null,
            )
        }
    }

    fun clearMessages() {
        val acknowledgedActivity =
            _state.tryUpdateReady(default = false) { ready ->
                val currentId = ready.activityEvents.firstOrNull { !it.acknowledged }?.id
                val updatedEvents =
                    if (currentId == null) {
                        ready.activityEvents
                    } else {
                        ready.activityEvents.map { event ->
                            if (event.id == currentId) event.copy(acknowledged = true) else event
                        }
                    }
                ready.copy(
                    errorMessage = null,
                    lastOutcome = null,
                    activityEvents = updatedEvents,
                ) to (currentId != null)
            }
        if (acknowledgedActivity) {
            persistActivityEventsAsync()
        }
    }

    fun toggleActivityCenter() {
        _state.updateReady { it.copy(activityCenterOpen = !it.activityCenterOpen) }
    }

    fun dismissActivity(eventId: Long) {
        val changed =
            _state.tryUpdateReady(default = false) { ready ->
                val hasTarget = ready.activityEvents.any { it.id == eventId && !it.acknowledged }
                if (!hasTarget) {
                    ready to false
                } else {
                    val updatedEvents =
                        ready.activityEvents.map { event ->
                            if (event.id == eventId && !event.acknowledged) {
                                event.copy(acknowledged = true)
                            } else {
                                event
                            }
                        }
                    ready.copy(activityEvents = updatedEvents) to true
                }
            }
        if (changed) {
            persistActivityEventsAsync()
        }
    }

    fun handleActivityAction(action: ActivityAction) {
        when (action) {
            ActivityAction.OpenTaskCenter -> navigate(ZephyrRoute.History)
        }
        _state.updateReady { it.copy(activityCenterOpen = false) }
    }

    fun requestTransaction(transaction: SdkmanTransaction) {
        val previewGeneration =
            _state.tryUpdateReady(default = null) { ready ->
                when {
                    ready.operationLedgerError != null -> {
                        ready.copy(errorMessage = ready.operationLedgerError) to null
                    }

                    ready.hasActiveOperation() || ready.pendingTransaction != null -> {
                        ready to null
                    }

                    transaction is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(transaction) -> {
                        ready.copy(
                            errorMessage =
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
                    _state.updateReady {
                        if (it.transactionPreviewGeneration == previewGeneration) {
                            it.copy(
                                transactionPreviewLoading = false,
                                errorMessage = "This operation requires the SDKMAN service, but Zephyr is offline.",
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
                _state.updateReady {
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
                _state.updateReady {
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

    fun refreshConnectivity() {
        if (_state.value !is ZephyrUiState.Ready) return
        _state.updateReady {
            it.copy(connectivityStatus = it.connectivityStatus.copy(state = ConnectivityState.Checking))
        }
        workScope.launch {
            checkOnline()
        }
    }

    fun refreshIntegrity() {
        runBusyRefresh(
            failurePrefix = "SDKMAN integrity checks failed",
            load = {
                retryRead(RetryableReadOperation.IntegrityChecks) {
                    repository.integrityChecks()
                }
            },
            onSuccess = { checks, token ->
                _state.updateReady {
                    it
                        .withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                        .copy(
                            integrityChecks = checks,
                            lastOutcome = "SDKMAN integrity checks completed.",
                            errorMessage = null,
                        )
                }
            },
        )
    }

    fun retryTransaction(transaction: SdkmanTransaction) {
        val retry =
            if (transaction is SdkmanTransaction.CleanLocalOnly) {
                val verified =
                    (_state.value as? ZephyrUiState.Ready)
                        ?.trustedCleanupVersions(transaction.candidate)
                        .orEmpty()
                val remaining = transaction.versions.filter { it in verified }
                if (remaining.isEmpty()) {
                    _state.updateReady {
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
                        it.copy(errorMessage = "Unable to review remaining task steps: ${failureDetail(failure)}")
                    }
                }
            }
        if (resumeReviewSlot.install(generation, job)) {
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
                    it.copy(errorMessage = "This task is still owned by a live operation.")
                }
            }

            is OperationReview.Rejected -> {
                updateReadyIfCurrentResume(generation) { it.copy(errorMessage = review.reason) }
            }

            is OperationReview.Reviewed -> {
                if (review.transaction != null) {
                    if (resumeReviewSlot.isCurrent(generation)) {
                        requestTransaction(review.transaction)
                    }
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
        _state.updateReady { ready ->
            if (resumeReviewSlot.isCurrent(generation)) transform(ready) else ready
        }
    }

    fun dismissTransaction() {
        resumeReviewSlot.cancel()
        val cancelledGeneration =
            _state.tryUpdateReady(default = null) { ready ->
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
        val confirmed =
            _state.tryUpdateReady(default = null) { ready ->
                val pending = ready.pendingTransaction ?: return@tryUpdateReady ready to null
                val nextGeneration = ready.transactionPreviewGeneration + 1L
                ready.copy(
                    pendingTransaction = null,
                    pendingTransactionDiskImpact = null,
                    transactionPreviewLoading = false,
                    transactionPreviewGeneration = nextGeneration,
                ) to (pending to nextGeneration)
            } ?: return null
        val (transaction, cancelledGeneration) = confirmed
        transactionPreviewSlot.cancelUpTo(cancelledGeneration)
        return submitTransaction(transaction)
    }

    private fun submitTransaction(
        transaction: SdkmanTransaction,
        mode: SubmissionMode = SubmissionMode.Immediate,
    ): Deferred<OperationAdmission>? {
        val submissionToken = nextBusyToken.getAndUpdate { it + 1L }
        val claim =
            _state.tryUpdateReady(default = null) { ready ->
                if (
                    mode.requireIdle &&
                    (
                        ready.operationLedgerError != null ||
                            ready.hasActiveOperation() ||
                            ready.pendingTransaction != null ||
                            operations.state.value.liveOperationIds
                                .isNotEmpty()
                    )
                ) {
                    ready to null
                } else {
                    val previewGeneration = ready.transactionPreviewGeneration + 1L
                    val auditGeneration = ready.localOnlyAuditGeneration + 1L
                    ready
                        .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens + submissionToken)
                        .copy(
                            localOnlyAuditGeneration = auditGeneration,
                            localOnlyScanProgress = null,
                            localOnlyScanInProgress = false,
                            transactionPreviewLoading = true,
                            transactionPreviewGeneration = previewGeneration,
                            errorMessage = null,
                        ) to SubmissionClaim(previewGeneration = previewGeneration, auditGeneration = auditGeneration)
                }
            } ?: return null
        resumeReviewSlot.cancel()
        transactionPreviewSlot.cancelUpTo(claim.previewGeneration)
        localOnlyAuditSlot.cancelUpTo(claim.auditGeneration)
        localOnlyBaseline.value = null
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
        _state.updateReady { ready ->
            val updated = ready.withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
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

    fun exportJournal() {
        runExport(
            claim = { ready ->
                when {
                    ready.journalExportInProgress -> {
                        ready to null
                    }

                    ready.operationJournal.isEmpty() -> {
                        ready.copy(lastOutcome = "The operation journal is empty.") to null
                    }

                    else -> {
                        ready.copy(journalExportInProgress = true, errorMessage = null) to ready.operationJournal
                    }
                }
            },
            clearBusy = { if (it.journalExportInProgress) it.copy(journalExportInProgress = false) else it },
            failureLogMessage = "Operation journal export failed.",
            failurePrefix = "Operation journal export failed",
            export = { entries -> journalExporter.export(entries) },
            successOutcome = { result -> "Exported ${result.exportedEntries} journal entries to ${result.path}." },
        )
    }

    fun exportDiagnostics() {
        runExport(
            claim = { current ->
                if (current.diagnosticsExportInProgress) {
                    current to null
                } else {
                    current.copy(diagnosticsExportInProgress = true, errorMessage = null) to current
                }
            },
            clearBusy = { if (it.diagnosticsExportInProgress) it.copy(diagnosticsExportInProgress = false) else it },
            failureLogMessage = "Support bundle export failed.",
            failurePrefix = "Support bundle export failed",
            export = { ready -> diagnosticsExporter.export(ready.toDiagnosticsSnapshot(clock())) },
            successOutcome = { result -> "Exported a redacted support bundle to ${result.path}." },
        )
    }

    private fun <Payload, Result> runExport(
        claim: (ZephyrUiState.Ready) -> Pair<ZephyrUiState.Ready, Payload?>,
        clearBusy: (ZephyrUiState.Ready) -> ZephyrUiState.Ready,
        failureLogMessage: String,
        failurePrefix: String,
        export: suspend (Payload) -> Result,
        successOutcome: (Result) -> String,
    ) {
        if (!workScope.isActive) return
        val payload = _state.tryUpdateReady(default = null, transform = claim) ?: return
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingCancellable {
                        export(payload)
                    }.onSuccess { result ->
                        _state.updateReady { ready ->
                            clearBusy(ready).copy(lastOutcome = successOutcome(result))
                        }
                    }.onFailure { failure ->
                        ZephyrLogger.warn(failureLogMessage, failure)
                        _state.updateReady { ready ->
                            clearBusy(ready).copy(errorMessage = "$failurePrefix: ${failureDetail(failure)}")
                        }
                    }
                } finally {
                    _state.updateReady(clearBusy)
                }
            }
        job.invokeOnCompletion { _state.updateReady(clearBusy) }
        job.start()
    }

    fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ) {
        runBusyRefresh(
            failurePrefix = "Protected-version update failed",
            load = {
                val outcome = repository.setVersionProtected(candidate, version, protected)
                outcome to repository.protectedVersions()
            },
            onSuccess = { (outcome, protectedVersions), token ->
                _state.updateReady {
                    it
                        .withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                        .copy(
                            protectedVersions = protectedVersions,
                            storageInventory =
                                it.storageInventory?.copy(
                                    versions =
                                        it.storageInventory.versions.map { entry ->
                                            if (entry.candidate == candidate && entry.version == version) {
                                                entry.copy(isProtected = ProtectedVersion(candidate, version) in protectedVersions)
                                            } else {
                                                entry
                                            }
                                        },
                                ),
                            lastOutcome = outcome.message,
                            errorMessage = if (outcome.success) null else outcome.message,
                        )
                }
            },
        )
    }

    fun refreshInstalled() {
        runBusyRefresh(
            failurePrefix = "Refresh failed",
            load = {
                retryRead(RetryableReadOperation.InstalledCandidates) {
                    repository.installedCandidates()
                }
            },
            onSuccess = { candidates, token ->
                val nextAuditGeneration =
                    _state.tryUpdateReady(default = null) {
                        val auditGeneration = it.localOnlyAuditGeneration + 1L
                        it
                            .withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                            .copy(
                                candidates = candidates,
                                catalog = it.catalog.withInstalledCandidates(candidates),
                                storageInventory = null,
                                storageInventoryGeneration = it.storageInventoryGeneration + 1L,
                                localOnlyScanProgress = null,
                                localOnlyAuditGeneration = auditGeneration,
                                errorMessage = null,
                            ) to auditGeneration
                    }
                if (nextAuditGeneration != null) {
                    localOnlyAuditSlot.cancelUpTo(nextAuditGeneration)
                }
                localOnlyBaseline.value = null
                refreshSelectedDetailIfNeeded()
            },
        )
    }

    fun refreshStorage() {
        launchOperation {
            val claimed =
                _state.tryUpdateReady(default = null) { ready ->
                    if (ready.hasActiveOperation()) {
                        ready to null
                    } else {
                        ready.copy(
                            storageScanInProgress = true,
                            errorMessage = null,
                        ) to (ready.candidates to ready.storageInventoryGeneration)
                    }
                } ?: return@launchOperation
            val (candidates, storageGeneration) = claimed
            try {
                runCatchingCancellable {
                    repository.storageInventory(candidates)
                }.onSuccess { inventory ->
                    _state.updateReady { ready ->
                        if (ready.storageInventoryGeneration == storageGeneration) {
                            ready.copy(
                                storageInventory = inventory,
                                storageScanInProgress = false,
                                lastOutcome = "Measured ${inventory.versions.size} installed version payload(s).",
                            )
                        } else {
                            ready.copy(storageScanInProgress = false)
                        }
                    }
                }.onFailure { failure ->
                    fail(
                        message = "Storage inventory failed: ${failureDetail(failure)}",
                        cause = failure,
                        shouldPublish = { it.storageInventoryGeneration == storageGeneration },
                        clearWhenStale = { it.copy(storageScanInProgress = false) },
                        clearBusy = { it.copy(storageScanInProgress = false) },
                    )
                }
            } finally {
                _state.updateReady { ready ->
                    if (ready.storageScanInProgress) ready.copy(storageScanInProgress = false) else ready
                }
            }
        }
    }

    private fun <T> runBusyRefresh(
        failurePrefix: String,
        load: suspend () -> T,
        onSuccess: (T, Long) -> Unit,
    ) {
        launchOperation {
            val token = beginRefresh() ?: return@launchOperation
            try {
                runCatchingCancellable { load() }
                    .onSuccess { result -> onSuccess(result, token) }
                    .onFailure { failure ->
                        fail(
                            message = "$failurePrefix: ${failureDetail(failure)}",
                            cause = failure,
                            clearBusy = { it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token) },
                        )
                    }
            } finally {
                releaseBusyToken(token)
            }
        }
    }

    private fun releaseBusyToken(token: Long) {
        _state.updateReady { ready ->
            if (token in ready.viewModelBusyTokens) {
                ready.withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - token)
            } else {
                ready
            }
        }
    }

    fun refreshMetadata() = submitTransaction(SdkmanTransaction.RefreshMetadata)

    fun refreshMetadataIfIdle() {
        val ready = _state.value as? ZephyrUiState.Ready ?: return
        if (ready.operationLedgerError != null || ready.hasActiveOperation() || ready.pendingTransaction != null) return
        workScope.launch {
            if (!checkOnline()) return@launch
            submitTransaction(
                transaction = SdkmanTransaction.RefreshMetadata,
                mode = SubmissionMode.ScheduledMetadataRefresh,
            )
        }
    }

    fun checkSdkmanUpdates() = submitTransaction(SdkmanTransaction.SelfUpdate)

    fun scanLocalOnly() {
        scanLocalOnly(LocalOnlyAuditMode.Full)
    }

    fun retryFailedLocalOnlyReads() {
        scanLocalOnly(LocalOnlyAuditMode.RetryFailedReads)
    }

    private fun scanLocalOnly(mode: LocalOnlyAuditMode) {
        if (!workScope.isActive) return
        val ready = tryClaimAudit(mode) ?: return
        val generation = ready.localOnlyAuditGeneration
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                executeAudit(mode, ready, generation)
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearScanBusy(generation)
            }
        }
        if (localOnlyAuditSlot.installForGeneration(generation, job)) {
            job.start()
        }
    }

    private fun tryClaimAudit(mode: LocalOnlyAuditMode): ZephyrUiState.Ready? =
        _state.tryUpdateReady(default = null) { current ->
            val canAdmitMode =
                when (mode) {
                    LocalOnlyAuditMode.Full -> true
                    LocalOnlyAuditMode.RetryFailedReads -> !current.localOnlyScanProgress?.failures.isNullOrEmpty()
                }
            when {
                current.pendingTransaction != null || current.transactionPreviewLoading -> {
                    current.copy(
                        errorMessage = "Finish or dismiss the pending transaction review before starting an audit.",
                    ) to null
                }

                !canAdmitMode -> {
                    current to null
                }

                current.hasActiveOperation() ||
                    operations.state.value.liveOperationIds
                        .isNotEmpty()
                -> {
                    current to null
                }

                else -> {
                    current.copy(localOnlyScanInProgress = true, errorMessage = null) to current
                }
            }
        }

    private suspend fun executeAudit(
        mode: LocalOnlyAuditMode,
        ready: ZephyrUiState.Ready,
        generation: Long,
    ) {
        if (!operationMutex.tryLock()) {
            clearScanBusy(generation)
            return
        }
        try {
            if (!isCurrentLocalOnlyAudit(generation)) return
            if (!checkOnline(auditGeneration = generation)) {
                fail(
                    message = "Local-only scanning requires the SDKMAN service, but Zephyr is offline.",
                    shouldPublish = { it.localOnlyAuditGeneration == generation },
                    clearBusy = { it.copy(localOnlyScanInProgress = false) },
                )
                return
            }
            if (!isCurrentLocalOnlyAudit(generation)) return
            runCatchingCancellable {
                val plan = buildLocalOnlyAuditPlan(mode, ready, generation) ?: return@runCatchingCancellable
                localOnlyBaseline.value = LocalOnlyAuditBaseline(generation, plan.snapshot, plan.baseline)
                localOnlyAudit.scan(
                    installedSnapshot = plan.snapshot,
                    initialProgress = plan.initialProgress,
                    targetCandidates = plan.targets,
                    readCandidate = repository::mergedCandidate,
                ) { progress ->
                    publishAuditProgress(generation, plan.baseline, progress)
                }
            }.onFailure { failure ->
                fail(
                    message = "Local-only scan failed: ${failureDetail(failure)}",
                    cause = failure,
                    shouldPublish = { it.localOnlyAuditGeneration == generation },
                    clearBusy = { it.copy(localOnlyScanInProgress = false) },
                )
            }
        } finally {
            clearScanBusy(generation)
            operationMutex.unlock()
        }
    }

    private fun publishAuditProgress(
        generation: Long,
        baseline: List<Candidate>,
        progress: LocalOnlyScanProgress,
    ) {
        val findings =
            progress.candidates
                .mapNotNull { item -> item.finding?.let { item.candidate to it } }
                .toMap()
        val audited = baseline.map { candidate -> findings[candidate.name] ?: candidate }
        _state.updateReady {
            if (it.localOnlyAuditGeneration != generation) {
                it
            } else {
                it.copy(
                    candidates = audited,
                    storageInventory = null,
                    storageInventoryGeneration = it.storageInventoryGeneration + 1L,
                    localOnlyScanInProgress = progress.running,
                    localOnlyScanProgress = progress,
                    selectedCandidate =
                        it.selectedCandidate?.let { selected ->
                            audited.firstOrNull { candidate -> candidate.name == selected.name } ?: selected
                        },
                    lastOutcome =
                        if (!progress.running) {
                            "Audited ${progress.completed} of ${progress.total} installed candidates; " +
                                "${progress.failures.size} read(s) failed."
                        } else {
                            it.lastOutcome
                        },
                )
            }
        }
    }

    private fun clearScanBusy(generation: Long) {
        _state.updateReady { currentReady ->
            if (currentReady.localOnlyAuditGeneration == generation && currentReady.localOnlyScanInProgress) {
                currentReady.copy(localOnlyScanInProgress = false)
            } else {
                currentReady
            }
        }
    }

    private suspend fun buildLocalOnlyAuditPlan(
        mode: LocalOnlyAuditMode,
        ready: ZephyrUiState.Ready,
        generation: Long,
    ): LocalOnlyAuditPlan? =
        when (mode) {
            LocalOnlyAuditMode.Full -> {
                val snapshot = repository.installedCandidates().toList()
                if (!isCurrentLocalOnlyAudit(generation)) {
                    null
                } else {
                    val baseline =
                        snapshot.map { local ->
                            ready.candidates.firstOrNull { it.name == local.name } ?: local
                        }
                    LocalOnlyAuditPlan(
                        snapshot = snapshot,
                        baseline = baseline,
                        targets = snapshot.mapTo(linkedSetOf(), Candidate::name),
                        initialProgress = null,
                    )
                }
            }

            LocalOnlyAuditMode.RetryFailedReads -> {
                val retryBaseline =
                    requireNotNull(localOnlyBaseline.value?.takeIf { it.generation == generation }) {
                        "The installed snapshot for failed reads is no longer available."
                    }
                if (!isCurrentLocalOnlyAudit(generation)) {
                    null
                } else {
                    val previousProgress = ready.localOnlyScanProgress
                    val failedNames = previousProgress?.failures.orEmpty().mapTo(linkedSetOf()) { it.candidate }
                    LocalOnlyAuditPlan(
                        snapshot = retryBaseline.installedSnapshot,
                        baseline = retryBaseline.displayBaseline,
                        targets = failedNames,
                        initialProgress = previousProgress,
                    )
                }
            }
        }

    fun install(
        candidate: String,
        version: String,
    ) = submitTransaction(SdkmanTransaction.Install(candidate, version))

    private fun operationCompleted(entry: OperationJournalEntry) {
        localOnlyBaseline.value = null
        val operationState = operations.state.value
        val message = entry.outcome.orEmpty()
        val nextAuditGeneration =
            _state.tryUpdateReady(default = null) { ready ->
                val auditGeneration = ready.localOnlyAuditGeneration + 1L
                ready
                    .withOperationReceiptStatus(entry)
                    .withDerivedRefreshing(liveOperationIds = operationState.liveOperationIds)
                    .copy(
                        operationJournal = operationState.entries,
                        liveOperationIds = operationState.liveOperationIds,
                        storageInventory = null,
                        storageInventoryGeneration = ready.storageInventoryGeneration + 1L,
                        localOnlyScanProgress = null,
                        localOnlyScanInProgress = false,
                        localOnlyAuditGeneration = auditGeneration,
                        transactionPreviewLoading = false,
                        lastOutcome = message,
                        errorMessage = operationState.ledgerFailure ?: operationErrorMessage(entry),
                    ) to auditGeneration
            }
        if (nextAuditGeneration != null) {
            localOnlyAuditSlot.cancelUpTo(nextAuditGeneration)
        }
        recordActivity(
            message,
            when (entry.status) {
                OperationStatus.Succeeded -> ActivitySeverity.Success
                OperationStatus.Failed -> ActivitySeverity.Error
                else -> ActivitySeverity.Warning
            },
            entry.completedAtEpochMillis ?: clock(),
            ActivityAction.OpenTaskCenter,
        )
        val scheduled =
            entry.transaction == SdkmanTransaction.RefreshMetadata && scheduledMetadataRefreshTracker.consume(entry.id)
        if (!operationState.accepting) return
        refreshAfterOperation(entry, scheduled)
    }

    /** Read failures are presentation warnings, never execution receipts. */
    private fun refreshAfterOperation(
        entry: OperationJournalEntry,
        scheduled: Boolean,
    ) {
        launchQueuedOperation {
            val token = nextBusyToken.getAndUpdate { it + 1L }
            _state.updateReady { ready ->
                ready.withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens + token)
            }
            try {
                runCatchingCancellable {
                    when (entry.transaction) {
                        SdkmanTransaction.RefreshMetadata -> {
                            val catalog = repository.catalog(refreshMetadata = false)
                            _state.updateReady {
                                it.copy(
                                    catalog = catalog,
                                    catalogCachedAtEpochMillis = null,
                                    catalogIsCached = false,
                                    lastOutcome =
                                        if (scheduled && entry.status == OperationStatus.Succeeded) {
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

                        SdkmanTransaction.SelfUpdate -> {
                            val version = repository.cliVersion()
                            _state.updateReady {
                                it.copy(
                                    sdkmanStatus = it.sdkmanStatus.copy(cliVersion = version),
                                )
                            }
                        }

                        else -> {
                            val candidates = repository.installedCandidates()
                            _state.updateReady {
                                it.copy(candidates = candidates, catalog = it.catalog.withInstalledCandidates(candidates))
                            }
                            refreshSelectedDetailIfNeeded(preserveOperationError = operationErrorMessage(entry))
                        }
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("Post-operation refresh failed for ${entry.transaction.title}.", failure)
                    val warning = postOperationRefreshWarning(entry, failureDetail(failure))
                    _state.updateReady { it.copy(errorMessage = operations.state.value.ledgerFailure ?: warning) }
                }
            } finally {
                _state.updateReady { ready ->
                    ready
                        .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - token)
                        .copy(isCatalogLoading = false)
                }
            }
        }
    }

    fun uninstall(
        candidate: String,
        version: String,
    ) = submitTransaction(SdkmanTransaction.Uninstall(candidate, version))

    fun setDefault(
        candidate: String,
        version: String,
    ) = submitTransaction(SdkmanTransaction.SetDefault(candidate, version))

    fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ) {
        requestTransaction(SdkmanTransaction.CleanLocalOnly(candidate, versions))
    }

    private fun ensureCatalog() {
        val ready = _state.value as? ZephyrUiState.Ready ?: return
        if (ready.catalog.isNotEmpty() && !ready.catalogIsCached) return
        launchQueuedOperation {
            val current = _state.value as? ZephyrUiState.Ready ?: return@launchQueuedOperation
            if (current.catalog.isNotEmpty() && !current.catalogIsCached) return@launchQueuedOperation
            _state.updateReady { it.copy(isCatalogLoading = true) }
            try {
                if (!checkOnline()) {
                    if (current.catalogIsCached && current.catalog.isNotEmpty()) {
                        _state.updateReady {
                            it.copy(
                                isCatalogLoading = false,
                                errorMessage = null,
                                lastOutcome = "Showing cached candidate metadata while offline.",
                            )
                        }
                    } else {
                        fail("Catalog loading requires the SDKMAN service, but Zephyr is offline.") {
                            it.copy(isCatalogLoading = false)
                        }
                    }
                    return@launchQueuedOperation
                }
                runCatchingCancellable {
                    val catalog =
                        retryRead(RetryableReadOperation.CandidateCatalog) {
                            repository.catalog(refreshMetadata = true)
                        }
                    _state.updateReady {
                        it.copy(
                            catalog = catalog,
                            catalogCachedAtEpochMillis = null,
                            catalogIsCached = false,
                            isCatalogLoading = false,
                            lastOutcome = "Loaded ${catalog.size} SDKMAN packages.",
                        )
                    }
                }.onFailure { failure ->
                    fail(
                        message = "Catalog load failed: ${failureDetail(failure)}",
                        cause = failure,
                        clearBusy = { it.copy(isCatalogLoading = false) },
                    )
                }
            } finally {
                _state.updateReady { readyState ->
                    if (readyState.isCatalogLoading) readyState.copy(isCatalogLoading = false) else readyState
                }
            }
        }
    }

    private fun loadDetail(
        candidate: String,
        mutationRefresh: Boolean = false,
        preserveOperationError: String? = null,
    ) {
        val generation = detailReadSlot.nextGeneration()
        val job =
            launchQueuedOperation {
                val shouldLoad =
                    _state.tryUpdateReady(default = false) { state ->
                        if (state.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                            state.copy(
                                detailLoadingCandidate = candidate,
                                errorMessage = if (preserveOperationError != null) state.errorMessage else null,
                            ) to true
                        } else {
                            state to false
                        }
                    }
                if (!shouldLoad) return@launchQueuedOperation
                try {
                    if (!checkOnline()) {
                        fail(
                            message = "Version loading requires the SDKMAN service, but Zephyr is offline.",
                            shouldPublish = { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                            clearBusy = {
                                it.copy(
                                    detailLoadingCandidate =
                                        if (it.detailLoadingCandidate == candidate) null else it.detailLoadingCandidate,
                                )
                            },
                        )
                        return@launchQueuedOperation
                    }
                    runCatchingCancellable {
                        val merged =
                            retryRead(RetryableReadOperation.CandidateDetail) {
                                repository.mergedCandidate(candidate)
                            }
                        _state.updateReady {
                            if (it.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                                it.copy(
                                    selectedCandidate = merged?.takeIf { detail -> detail.name == candidate },
                                    detailLoadingCandidate = null,
                                    candidates = it.candidates.replaceCandidate(merged),
                                    storageInventory = null,
                                    storageInventoryGeneration = it.storageInventoryGeneration + 1L,
                                )
                            } else {
                                it
                            }
                        }
                    }.onFailure { failure ->
                        val detail = failureDetail(failure)
                        val message =
                            when {
                                !preserveOperationError.isNullOrBlank() -> "$preserveOperationError (detail refresh failed: $detail)"
                                mutationRefresh -> "Operation completed; detail refresh failed: $detail"
                                else -> "Version load failed: $detail"
                            }
                        fail(
                            message = message,
                            cause = failure,
                            shouldPublish = { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                            clearBusy = {
                                it.copy(
                                    detailLoadingCandidate =
                                        if (it.detailLoadingCandidate == candidate) null else it.detailLoadingCandidate,
                                )
                            },
                        )
                    }
                } finally {
                    _state.updateReady { ready ->
                        if (detailReadSlot.isCurrent(generation) && ready.detailLoadingCandidate == candidate) {
                            ready.copy(detailLoadingCandidate = null)
                        } else {
                            ready
                        }
                    }
                }
            }
        detailReadSlot.install(generation, job)
    }

    private fun refreshSelectedDetailIfNeeded(preserveOperationError: String? = null) {
        val ready = _state.value as? ZephyrUiState.Ready ?: return
        val selected = ready.selectedCandidate ?: return
        loadDetail(selected.name, mutationRefresh = true, preserveOperationError = preserveOperationError)
    }

    private fun beginRefresh(): Long? {
        val token = nextBusyToken.getAndUpdate { it + 1L }
        return _state.tryUpdateReady(default = null) { ready ->
            if (ready.hasActiveOperation()) {
                ready to null
            } else {
                ready
                    .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens + token)
                    .copy(errorMessage = null, lastOutcome = null) to token
            }
        }
    }

    private fun ZephyrUiState.Ready.withDerivedRefreshing(
        busyTokens: Set<Long> = viewModelBusyTokens,
        liveOperationIds: Set<Long> = operations.state.value.liveOperationIds,
    ): ZephyrUiState.Ready =
        copy(
            viewModelBusyTokens = busyTokens,
            isRefreshing = busyTokens.isNotEmpty() || liveOperationIds.isNotEmpty(),
        )

    private fun launchOperation(block: suspend () -> Unit) {
        workScope.launch {
            if (!operationMutex.tryLock()) return@launch
            try {
                block()
            } finally {
                operationMutex.unlock()
            }
        }
    }

    private fun launchQueuedOperation(block: suspend () -> Unit): Job =
        workScope.launch {
            operationMutex.withLock { block() }
        }

    private fun isCurrentLocalOnlyAudit(generation: Long): Boolean =
        (_state.value as? ZephyrUiState.Ready)?.localOnlyAuditGeneration == generation

    private fun fail(
        message: String,
        cause: Throwable? = null,
        shouldPublish: (ZephyrUiState.Ready) -> Boolean = { true },
        clearWhenStale: (ZephyrUiState.Ready) -> ZephyrUiState.Ready = { it },
        clearBusy: (ZephyrUiState.Ready) -> ZephyrUiState.Ready = { it },
    ): Boolean {
        val published =
            _state.tryUpdateReady(default = false) { ready ->
                if (!shouldPublish(ready)) {
                    clearWhenStale(ready) to false
                } else {
                    val cleared = clearBusy(ready)
                    cleared
                        .withDerivedRefreshing()
                        .copy(errorMessage = message) to true
                }
            }
        if (!published) return false
        ZephyrLogger.warn(message, cause)
        recordActivity(message, ActivitySeverity.Error)
        return true
    }

    private fun recordActivity(
        message: String,
        severity: ActivitySeverity,
        timestampEpochMillis: Long = clock(),
        action: ActivityAction? = null,
    ) {
        val normalized = message.trim().take(MAX_ACTIVITY_MESSAGE_LENGTH)
        if (normalized.isEmpty()) return
        val event =
            ActivityEvent(
                id = nextActivityId.getAndUpdate { it + 1L },
                timestampEpochMillis = timestampEpochMillis,
                severity = severity,
                message = normalized,
                action = action,
            )
        _state.updateReady {
            it.copy(activityEvents = (listOf(event) + it.activityEvents).take(MAX_ACTIVITY_EVENTS))
        }
        persistActivityEventsAsync()
    }

    private suspend fun loadActivityEvents(): LoadResult<List<ActivityEvent>> {
        var warning: String? = null
        val loaded =
            runCatchingCancellable { activityStore.load() }
                .onSuccess { activityLedgerReadable.value = true }
                .getOrElse { failure ->
                    activityLedgerReadable.value = false
                    ZephyrLogger.warn("Unable to load the activity ledger.", failure)
                    warning = "Activity ledger could not be loaded: ${failureDetail(failure)}"
                    emptyList()
                }.sortedByDescending(ActivityEvent::timestampEpochMillis)
                .take(MAX_ACTIVITY_EVENTS)
        val nextId = (loaded.maxOfOrNull(ActivityEvent::id) ?: 0L) + 1L
        nextActivityId.update { current -> maxOf(current, nextId) }
        return LoadResult(loaded, warning)
    }

    private fun persistActivityEventsAsync() {
        if (!activityLedgerReadable.value) return
        val job =
            activityPersistScope.launch(start = CoroutineStart.LAZY) {
                activityStoreMutex.withLock {
                    if (!activityLedgerReadable.value) return@withLock
                    val ready = _state.value as? ZephyrUiState.Ready ?: return@withLock
                    runCatchingCancellable { activityStore.save(ready.activityEvents) }
                        .onFailure { ZephyrLogger.warn("Unable to persist the activity ledger.", it) }
                }
            }
        pendingActivityPersistJobs.update { it + job }
        job.invokeOnCompletion { pendingActivityPersistJobs.update { it - job } }
        job.start()
    }

    private suspend inline fun <T> loadWithWarning(
        logMessage: String,
        warningPrefix: String,
        defaultValue: T,
        crossinline block: suspend () -> T,
    ): LoadResult<T> =
        runCatchingCancellable { block() }.fold(
            onSuccess = { LoadResult(it) },
            onFailure = { failure ->
                ZephyrLogger.warn(logMessage, failure)
                LoadResult(defaultValue, "$warningPrefix: ${failureDetail(failure)}")
            },
        )

    private suspend fun loadProtectedVersions(): LoadResult<Set<ProtectedVersion>> =
        loadWithWarning(
            logMessage = "Unable to load protected SDKMAN versions.",
            warningPrefix = "Protected SDKMAN versions could not be loaded",
            defaultValue = emptySet(),
        ) { repository.protectedVersions() }

    private suspend fun loadIntegrityChecks(): LoadResult<List<IntegrityCheck>> =
        loadWithWarning(
            logMessage = "Unable to run SDKMAN integrity checks.",
            warningPrefix = "SDKMAN integrity checks could not be loaded",
            defaultValue = emptyList(),
        ) { repository.integrityChecks() }

    private suspend fun <T> retryRead(
        operation: RetryableReadOperation,
        block: suspend () -> T,
    ): T {
        val maximumAttempts = readRetryDelaysMillis.size + 1
        var lastFailure: Exception? = null
        try {
            repeat(maximumAttempts) { index ->
                try {
                    return block()
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    lastFailure = exception
                    val nextAttempt = index + 2
                    if (nextAttempt <= maximumAttempts) {
                        _state.updateReady {
                            it.copy(
                                readRetryStatus = ReadRetryStatus(operation, nextAttempt, maximumAttempts),
                            )
                        }
                        delay(readRetryDelaysMillis[index])
                    }
                }
            }
            throw requireNotNull(lastFailure)
        } finally {
            _state.updateReady { it.copy(readRetryStatus = null) }
        }
    }

    private suspend fun checkOnline(auditGeneration: Long? = null): Boolean =
        connectivityMutex.withLock {
            val status =
                runCatchingCancellable {
                    repository.checkConnectivity()
                }.getOrElse { failure ->
                    ZephyrLogger.warn("SDKMAN connectivity check failed.", failure)
                    ConnectivityStatus.from(
                        ConnectivityDiagnostic(
                            route =
                                (_state.value as? ZephyrUiState.Ready)
                                    ?.connectivityStatus
                                    ?.diagnostic
                                    ?.route
                                    ?: ConnectivityRouteKind.Direct,
                            checkedAtEpochMillis = clock(),
                            latencyMillis = 0,
                            outcome = ConnectivityOutcome.Indeterminate,
                        ),
                    )
                }
            _state.updateReady {
                if (auditGeneration == null || it.localOnlyAuditGeneration == auditGeneration) it.copy(connectivityStatus = status) else it
            }
            status.diagnostic?.outcome == ConnectivityOutcome.Online
        }
}

private sealed interface HydrationMode {
    data object Primary : HydrationMode

    data class Fallback(
        val fallbackError: String,
    ) : HydrationMode
}

private data class LoadResult<T>(
    val value: T,
    val warning: String? = null,
)

private class ShutdownBudget(
    val totalMillis: Long,
) {
    private val started = TimeSource.Monotonic.markNow()

    fun remainingMillis(): Long = (totalMillis - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
}

private data class ShutdownOutcome(
    val persisted: Boolean = false,
    val activityDrained: Boolean = false,
    val activityDrainTimedOut: Boolean = false,
    val joined: Boolean = false,
) {
    fun succeeded(completedWithinBudget: Boolean): Boolean = completedWithinBudget && persisted && activityDrained && joined
}

private enum class SubmissionMode(
    val requireIdle: Boolean,
    val trackScheduledMetadataRefresh: Boolean,
) {
    Immediate(requireIdle = false, trackScheduledMetadataRefresh = false),
    ScheduledMetadataRefresh(requireIdle = true, trackScheduledMetadataRefresh = true),
}

internal sealed interface LocalOnlyAuditMode {
    data object Full : LocalOnlyAuditMode

    data object RetryFailedReads : LocalOnlyAuditMode
}

private data class SubmissionClaim(
    val previewGeneration: Long,
    val auditGeneration: Long,
)

private data class LocalOnlyAuditPlan(
    val snapshot: List<Candidate>,
    val baseline: List<Candidate>,
    val targets: Set<String>,
    val initialProgress: LocalOnlyScanProgress?,
)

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

private data class LocalOnlyAuditBaseline(
    val generation: Long,
    val installedSnapshot: List<Candidate>,
    val displayBaseline: List<Candidate>,
)

private fun ZephyrUiState.Ready.withOperationReceiptStatus(entry: OperationJournalEntry): ZephyrUiState.Ready =
    when (entry.transaction) {
        SdkmanTransaction.RefreshMetadata -> {
            copy(
                sdkmanStatus =
                    sdkmanStatus.copy(
                        metadataStatus =
                            if (entry.status == OperationStatus.Succeeded) {
                                CandidateMetadataStatus.Refreshed
                            } else {
                                CandidateMetadataStatus.Failed(entry.outcome.orEmpty())
                            },
                    ),
            )
        }

        SdkmanTransaction.SelfUpdate -> {
            copy(
                sdkmanStatus =
                    sdkmanStatus.copy(
                        selfUpdateStatus =
                            when {
                                entry.status != OperationStatus.Succeeded -> {
                                    SdkmanSelfUpdateStatus.Failed(entry.outcome.orEmpty())
                                }

                                entry.outcome == SDKMAN_UPDATED_OUTCOME -> {
                                    SdkmanSelfUpdateStatus.Updated
                                }

                                else -> {
                                    SdkmanSelfUpdateStatus.UpToDate
                                }
                            },
                    ),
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
            this
        }
    }

private fun ZephyrUiState.Ready.withBatchProgress(entry: OperationJournalEntry): ZephyrUiState.Ready {
    val stepsByIndex = entry.steps.associateBy(OperationStep::index)

    fun statusAt(index: Int): BatchItemStatus = (stepsByIndex[index]?.status ?: OperationStepStatus.Pending).toBatchItemStatus()

    fun outcomeAt(index: Int): String? = stepsByIndex[index]?.outcome

    return when (val transaction = entry.transaction) {
        is SdkmanTransaction.BatchInstall -> {
            copy(
                batchInstallProgress =
                    transaction.targets.mapIndexed { index, target ->
                        BatchInstallProgress(target, statusAt(index), outcomeAt(index))
                    },
            )
        }

        is SdkmanTransaction.BatchUninstall -> {
            copy(
                batchUninstallProgress =
                    transaction.targets.mapIndexed { index, target ->
                        BatchUninstallProgress(target, statusAt(index), outcomeAt(index))
                    },
            )
        }

        is SdkmanTransaction.SnapshotRestore,
        is SdkmanTransaction.ToolchainActivation,
        -> {
            copy(
                snapshotRestoreProgress =
                    transaction.commands.mapIndexed { index, command ->
                        SnapshotRestoreProgress(command, statusAt(index), outcomeAt(index))
                    },
            )
        }

        is SdkmanTransaction.UpdateActivation -> {
            copy(
                updateActivationProgress =
                    transaction.commands.mapIndexed { index, command ->
                        SnapshotRestoreProgress(command, statusAt(index), outcomeAt(index))
                    },
            )
        }

        is SdkmanTransaction.Install,
        is SdkmanTransaction.Uninstall,
        is SdkmanTransaction.SetDefault,
        is SdkmanTransaction.CleanLocalOnly,
        SdkmanTransaction.RefreshMetadata,
        SdkmanTransaction.SelfUpdate,
        -> {
            this
        }
    }
}

private fun resolveOperationErrorMessage(
    currentErrorMessage: String?,
    previousLedgerError: String?,
    latestLedgerError: String?,
): String? =
    when {
        latestLedgerError != null -> {
            if (
                previousLedgerError == latestLedgerError &&
                currentErrorMessage != null &&
                currentErrorMessage.startsWith(latestLedgerError)
            ) {
                currentErrorMessage
            } else {
                latestLedgerError
            }
        }

        previousLedgerError != null && currentErrorMessage == previousLedgerError -> {
            null
        }

        previousLedgerError != null && currentErrorMessage?.startsWith("$previousLedgerError ") == true -> {
            currentErrorMessage.removePrefix("$previousLedgerError ").takeIf(String::isNotBlank)
        }

        else -> {
            currentErrorMessage
        }
    }

private fun operationErrorMessage(entry: OperationJournalEntry): String? {
    if (entry.status == OperationStatus.Succeeded) return null
    val message = entry.outcome.orEmpty()
    return if (entry.transaction == SdkmanTransaction.SelfUpdate) {
        "SDKMAN self-update failed: $message"
    } else {
        message
    }
}

private fun postOperationRefreshWarning(
    entry: OperationJournalEntry,
    detail: String,
): String {
    if (entry.status == OperationStatus.Succeeded) {
        return if (entry.transaction == SdkmanTransaction.RefreshMetadata) {
            "Candidate metadata refresh failed: $detail"
        } else {
            "Operation completed; refresh failed: $detail"
        }
    }
    val operationError = operationErrorMessage(entry)?.takeIf(String::isNotBlank)
    return if (operationError != null) {
        "$operationError (post-operation refresh failed: $detail)"
    } else {
        "Operation did not succeed; refresh failed: $detail"
    }
}

private fun ZephyrUiState.Ready.toDiagnosticsSnapshot(generatedAtEpochMillis: Long): DiagnosticsSnapshot =
    DiagnosticsSnapshot(
        generatedAtEpochMillis = generatedAtEpochMillis,
        sdkmanStatus = sdkmanStatus,
        connectivityStatus = connectivityStatus,
        integrityChecks = integrityChecks,
        installedCandidates = candidates.size,
        installedVersions =
            candidates.sumOf { candidate ->
                candidate.installedVersions.count { it.isInstalled }
            },
        localOnlyVersions = candidates.sumOf { it.localOnlyVersionCount },
        protectedVersions = protectedVersions.size,
        journal = operationJournal,
    )

private fun failureDetail(
    failure: Throwable,
    fallback: String = "unexpected error",
): String = failure.message?.takeIf(String::isNotBlank) ?: fallback

private fun ZephyrUiState.Ready.isEligibleLocalOnlyCleanup(transaction: SdkmanTransaction.CleanLocalOnly): Boolean {
    val eligible = trustedCleanupVersions(transaction.candidate)
    return transaction.versions.isNotEmpty() && transaction.versions.all { it in eligible }
}

private fun MutableStateFlow<ZephyrUiState>.updateReady(transform: (ZephyrUiState.Ready) -> ZephyrUiState.Ready) {
    update { state ->
        if (state is ZephyrUiState.Ready) transform(state) else state
    }
}

private inline fun <R> MutableStateFlow<ZephyrUiState>.tryUpdateReady(
    default: R,
    transform: (ZephyrUiState.Ready) -> Pair<ZephyrUiState.Ready, R>,
): R {
    while (true) {
        val current = value
        if (current !is ZephyrUiState.Ready) return default
        val (next, result) = transform(current)
        if (compareAndSet(current, next)) return result
    }
}

private suspend inline fun <T> runCatchingCancellable(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        Result.failure(exception)
    }

private fun List<Candidate>.replaceCandidate(candidate: Candidate?): List<Candidate> {
    if (candidate == null) return this
    val index = indexOfFirst { it.name == candidate.name }
    return if (index < 0) this else toMutableList().also { it[index] = candidate }
}

private fun OperationStepStatus.toBatchItemStatus(): BatchItemStatus =
    when (this) {
        OperationStepStatus.Pending -> BatchItemStatus.Pending

        OperationStepStatus.Running -> BatchItemStatus.Running

        OperationStepStatus.Succeeded -> BatchItemStatus.Succeeded

        OperationStepStatus.Skipped -> BatchItemStatus.Skipped

        OperationStepStatus.Failed,
        OperationStepStatus.Interrupted,
        OperationStepStatus.Indeterminate,
        -> BatchItemStatus.Failed
    }

private fun ZephyrUiState.Ready.displaysCandidate(candidate: String): Boolean =
    when (val currentRoute = route) {
        is ZephyrRoute.JdkDetail -> currentRoute.candidate == candidate
        is ZephyrRoute.SdkDetail -> currentRoute.candidate == candidate
        ZephyrRoute.BrowseJdks -> candidate == "java"
        else -> false
    }

private fun ZephyrUiState.Ready.hasActiveOperation(): Boolean =
    liveOperationIds.isNotEmpty() || isRefreshing ||
        isCatalogLoading ||
        localOnlyScanInProgress ||
        storageScanInProgress ||
        detailLoadingCandidate != null ||
        journalExportInProgress ||
        diagnosticsExportInProgress ||
        transactionPreviewLoading

private fun ZephyrUiState.Ready.trustedCleanupVersions(candidate: String): Set<String> {
    val completed =
        localOnlyScanProgress
            ?.candidates
            ?.firstOrNull {
                it.candidate == candidate && it.status == LocalOnlyCandidateScanStatus.Completed
            }?.finding ?: return emptySet()
    return cleanupEligibility(completed, protectedVersions, evidenceTrusted = true).eligibleVersions.toSet()
}

private object UnconfiguredJournalExporter : OperationJournalExporter {
    override suspend fun export(entries: List<OperationJournalEntry>): com.worxbend.zephyr.domain.JournalExportResult =
        error("Operation journal exporter is not configured.")
}

private object UnconfiguredDiagnosticsExporter : DiagnosticsExporter {
    override suspend fun export(snapshot: DiagnosticsSnapshot): com.worxbend.zephyr.domain.SupportBundleExportResult =
        error("Diagnostics exporter is not configured.")
}

private const val MAX_ACTIVITY_EVENTS = 100
private const val MAX_ACTIVITY_MESSAGE_LENGTH = 1_000
