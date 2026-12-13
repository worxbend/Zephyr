package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.application.operation.OperationAdmission
import com.worxbend.zephyr.application.operation.OperationCoordinator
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
    private val activeRefreshAllJob = MutableStateFlow<Job?>(null)
    private val scheduledMetadataRefreshTracker = ScheduledMetadataRefreshTracker()
    private val operations = OperationCoordinator(repository, operationStore, dispatcher, clock, ::operationCompleted)

    init {
        workScope.launch {
            operations.state.collect { operationState ->
                _state.tryUpdateReady(Unit) { ready ->
                    val latest = operations.state.value
                    if (operationState != latest) {
                        return@tryUpdateReady ready to Unit
                    }
                    val nextErrorMessage =
                        when {
                            latest.ledgerFailure != null -> latest.ledgerFailure
                            ready.operationLedgerError != null && ready.errorMessage == ready.operationLedgerError -> null
                            else -> ready.errorMessage
                        }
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
        }
        refreshAll()
    }

    fun close() {
        workScope.cancel()
        operations.close()
        rootJob.cancel()
    }

    suspend fun shutdownAndJoin(timeoutMillis: Long = 10_000L): Boolean {
        val totalBudgetMillis = timeoutMillis.coerceAtLeast(0L)
        val started = TimeSource.Monotonic.markNow()

        fun remainingBudgetMillis(): Long = (totalBudgetMillis - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)

        var persisted = false
        var activityDrained = false
        var activityDrainTimedOut = false
        var joined = false
        val completedWithinBudget =
            try {
                withTimeoutOrNull(totalBudgetMillis) {
                    var drainingActivity = false
                    try {
                        // Cancel UI/read/review coroutines first so in-flight reviewRemaining/initialize
                        // release OperationCoordinator.lifecycle promptly while activityPersistScope stays alive.
                        workScope.cancel()
                        persisted = operations.shutdownAndJoin(remainingBudgetMillis())
                        drainingActivity = true
                        activityDrained = drainActivityPersistence(remainingBudgetMillis())
                        drainingActivity = false
                        if (!activityDrained) {
                            activityDrainTimedOut = true
                        }
                    } catch (cancelled: CancellationException) {
                        if (drainingActivity && !activityDrained) {
                            activityDrainTimedOut = true
                        }
                        throw cancelled
                    } finally {
                        rootJob.cancel()
                    }
                    joined = joinRootScope(remainingBudgetMillis())
                    true
                } != null
            } finally {
                workScope.cancel()
                operations.close()
                rootJob.cancel()
            }
        if (activityDrainTimedOut) {
            ZephyrLogger.warn("Activity ledger persistence drain timed out during shutdown.")
        } else if (!completedWithinBudget) {
            ZephyrLogger.warn("ViewModel shutdown timed out after ${totalBudgetMillis}ms.")
        }
        return completedWithinBudget && persisted && activityDrained && joined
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
                                    lastOutcome = { candidates -> "Loaded ${candidates.size} installed SDKMAN package(s)." },
                                )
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
                                        fallbackError = "Initial SDKMAN load failed: ${failureDetail(failure)}",
                                        allowDegradedInstalledCandidates = true,
                                    )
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
        storageInventoryGeneration: Long = 0L,
        fallbackError: String? = null,
        lastOutcome: ((List<Candidate>) -> String?)? = null,
        allowDegradedInstalledCandidates: Boolean = false,
    ): ZephyrUiState.Ready {
        val warnings = mutableListOf<String>()
        val version =
            runCatchingCancellable { repository.cliVersion() }
                .getOrElse { failure ->
                    ZephyrLogger.warn("Unable to read SDKMAN CLI version.", failure)
                    warnings += "SDKMAN CLI version could not be read: ${failureDetail(failure)}"
                    null
                }
        val status = detected.copy(cliVersion = version)
        val candidates =
            if (allowDegradedInstalledCandidates) {
                runCatchingCancellable { repository.installedCandidates() }
                    .getOrElse { failure ->
                        ZephyrLogger.warn("Unable to load installed SDKMAN candidates during startup recovery.", failure)
                        warnings += "Installed SDKMAN candidates could not be read: ${failureDetail(failure)}"
                        emptyList()
                    }
            } else {
                repository.installedCandidates()
            }
        val cachedCatalog =
            runCatchingCancellable { repository.cachedCatalog() }
                .getOrElse { failure ->
                    ZephyrLogger.warn("Unable to load cached candidate catalog.", failure)
                    warnings += "Cached candidate catalog could not be loaded: ${failureDetail(failure)}"
                    null
                }
        val protectedVersions = loadProtectedVersions(warnings)
        val integrityChecks = loadIntegrityChecks(warnings)
        val operationJournal = loadAndReconcileOperations()
        val activityEvents = loadActivityEvents(warnings)
        val operationState = operations.state.value
        val ledgerFailure = operationState.ledgerFailure
        val startupError =
            buildList {
                fallbackError?.takeIf(String::isNotBlank)?.let(::add)
                addAll(warnings)
            }.takeIf { it.isNotEmpty() }?.joinToString(" ")
        val ready =
            ZephyrUiState.Ready(
                sdkmanStatus = status,
                route = route,
                previousRoute = null,
                candidates = candidates,
                catalog = cachedCatalog?.items.orEmpty().withInstalledCandidates(candidates),
                catalogCachedAtEpochMillis = cachedCatalog?.cachedAtEpochMillis,
                catalogIsCached = cachedCatalog != null,
                selectedCandidate = null,
                isRefreshing = operationState.liveOperationIds.isNotEmpty(),
                isCatalogLoading = false,
                localOnlyScanInProgress = false,
                errorMessage = ledgerFailure ?: startupError,
                lastOutcome = lastOutcome?.invoke(candidates),
                operationJournal = operationJournal,
                operationLedgerError = ledgerFailure,
                liveOperationIds = operationState.liveOperationIds,
                activityEvents = activityEvents,
                protectedVersions = protectedVersions,
                integrityChecks = integrityChecks,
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
        launchOperation {
            val token = beginRefresh() ?: return@launchOperation
            try {
                runCatchingCancellable {
                    retryRead(RetryableReadOperation.IntegrityChecks) {
                        repository.integrityChecks()
                    }
                }.onSuccess { checks ->
                    _state.updateReady {
                        it
                            .withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                            .copy(
                                integrityChecks = checks,
                                lastOutcome = "SDKMAN integrity checks completed.",
                                errorMessage = null,
                            )
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("SDKMAN integrity checks failed.", failure)
                    fail("SDKMAN integrity checks failed: ${failureDetail(failure)}") {
                        it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token) }
                throw cancelled
            }
        }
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
        workScope.launch {
            runCatchingCancellable {
                operations.reviewRemaining(entryId)
            }.onSuccess { review ->
                when (review) {
                    OperationReview.Busy -> {
                        _state.updateReady { it.copy(errorMessage = "This task is still owned by a live operation.") }
                    }

                    is OperationReview.Rejected -> {
                        _state.updateReady { it.copy(errorMessage = review.reason) }
                    }

                    is OperationReview.Reviewed -> {
                        if (review.transaction != null) {
                            requestTransaction(review.transaction)
                        } else {
                            _state.updateReady {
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
            }.onFailure { failure ->
                ZephyrLogger.warn("Task resume review failed for operation #$entryId.", failure)
                _state.updateReady {
                    it.copy(errorMessage = "Unable to review remaining task steps: ${failureDetail(failure)}")
                }
            }
        }
    }

    fun dismissTransaction() {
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
        transactionPreviewSlot.cancelUpTo(claim.previewGeneration)
        localOnlyAuditSlot.cancelUpTo(claim.auditGeneration)
        localOnlyBaseline.value = null
        val admission =
            try {
                operations.submit(transaction) { operationId ->
                    if (mode.trackScheduledMetadataRefresh) {
                        scheduledMetadataRefreshTracker.recordAdmitted(operationId)
                    }
                    _state.updateReady { ready ->
                        ready.withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { ready ->
                    ready
                        .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
                        .let { updated ->
                            if (updated.transactionPreviewGeneration == claim.previewGeneration) {
                                updated.copy(transactionPreviewLoading = false)
                            } else {
                                updated
                            }
                        }
                }
                throw cancelled
            }
        val watcher =
            workScope.launch(start = CoroutineStart.LAZY) {
                when (val result = admission.await()) {
                    is OperationAdmission.Accepted -> {
                        _state.updateReady { ready ->
                            ready
                                .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
                                .let { updated ->
                                    if (updated.transactionPreviewGeneration == claim.previewGeneration) {
                                        updated.copy(transactionPreviewLoading = false)
                                    } else {
                                        updated
                                    }
                                }
                        }
                    }

                    is OperationAdmission.Rejected -> {
                        _state.updateReady { ready ->
                            ready
                                .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
                                .copy(
                                    transactionPreviewLoading =
                                        if (ready.transactionPreviewGeneration == claim.previewGeneration) {
                                            false
                                        } else {
                                            ready.transactionPreviewLoading
                                        },
                                    errorMessage = result.reason,
                                )
                        }
                    }
                }
            }
        watcher.invokeOnCompletion { cause ->
            if (cause != null) {
                _state.updateReady { ready ->
                    ready
                        .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens - submissionToken)
                        .let { updated ->
                            if (updated.transactionPreviewGeneration == claim.previewGeneration) {
                                updated.copy(transactionPreviewLoading = false)
                            } else {
                                updated
                            }
                        }
                }
            }
        }
        watcher.start()
        return admission
    }

    fun exportJournal() {
        val toExport =
            _state.tryUpdateReady(default = null) { ready ->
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
            } ?: return
        workScope.launch {
            try {
                runCatchingCancellable {
                    journalExporter.export(toExport)
                }.onSuccess { result ->
                    _state.updateReady {
                        it.copy(
                            journalExportInProgress = false,
                            lastOutcome = "Exported ${result.exportedEntries} journal entries to ${result.path}.",
                        )
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("Operation journal export failed.", failure)
                    _state.updateReady {
                        it.copy(
                            journalExportInProgress = false,
                            errorMessage = "Operation journal export failed: ${failureDetail(failure)}",
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(journalExportInProgress = false) }
                throw cancelled
            }
        }
    }

    fun exportDiagnostics() {
        val ready =
            _state.tryUpdateReady(default = null) { current ->
                if (current.diagnosticsExportInProgress) {
                    current to null
                } else {
                    current.copy(diagnosticsExportInProgress = true, errorMessage = null) to current
                }
            } ?: return
        val snapshot =
            DiagnosticsSnapshot(
                generatedAtEpochMillis = clock(),
                sdkmanStatus = ready.sdkmanStatus,
                connectivityStatus = ready.connectivityStatus,
                integrityChecks = ready.integrityChecks,
                installedCandidates = ready.candidates.size,
                installedVersions =
                    ready.candidates.sumOf { candidate ->
                        candidate.installedVersions.count { it.isInstalled }
                    },
                localOnlyVersions = ready.candidates.sumOf { it.localOnlyVersionCount },
                protectedVersions = ready.protectedVersions.size,
                journal = ready.operationJournal,
            )
        workScope.launch {
            try {
                runCatchingCancellable {
                    diagnosticsExporter.export(snapshot)
                }.onSuccess { result ->
                    _state.updateReady {
                        it.copy(
                            diagnosticsExportInProgress = false,
                            lastOutcome = "Exported a redacted support bundle to ${result.path}.",
                        )
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("Support bundle export failed.", failure)
                    _state.updateReady {
                        it.copy(
                            diagnosticsExportInProgress = false,
                            errorMessage = "Support bundle export failed: ${failureDetail(failure)}",
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(diagnosticsExportInProgress = false) }
                throw cancelled
            }
        }
    }

    fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ) {
        launchOperation {
            val token = beginRefresh() ?: return@launchOperation
            try {
                runCatchingCancellable {
                    val outcome = repository.setVersionProtected(candidate, version, protected)
                    outcome to repository.protectedVersions()
                }.onSuccess { (outcome, protectedVersions) ->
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
                }.onFailure { failure ->
                    ZephyrLogger.warn("Protected-version update failed.", failure)
                    fail("Protected-version update failed: ${failureDetail(failure)}") {
                        it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token) }
                throw cancelled
            }
        }
    }

    fun refreshInstalled() {
        launchOperation {
            val token = beginRefresh() ?: return@launchOperation
            try {
                runCatchingCancellable {
                    val candidates =
                        retryRead(RetryableReadOperation.InstalledCandidates) {
                            repository.installedCandidates()
                        }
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
                }.onFailure { failure ->
                    ZephyrLogger.warn("Refresh failed.", failure)
                    fail("Refresh failed: ${failureDetail(failure)}") {
                        it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token)
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.withDerivedRefreshing(busyTokens = it.viewModelBusyTokens - token) }
                throw cancelled
            }
        }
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
                    ZephyrLogger.warn("Storage inventory failed.", failure)
                    fail(
                        message = "Storage inventory failed: ${failureDetail(failure)}",
                        shouldPublish = { it.storageInventoryGeneration == storageGeneration },
                        clearWhenStale = { it.copy(storageScanInProgress = false) },
                        clearBusy = { it.copy(storageScanInProgress = false) },
                    )
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(storageScanInProgress = false) }
                throw cancelled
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
        val ready =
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
            } ?: return
        val generation = ready.localOnlyAuditGeneration
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                if (!operationMutex.tryLock()) {
                    _state.updateReady { currentReady ->
                        if (currentReady.localOnlyAuditGeneration == generation) {
                            currentReady.copy(localOnlyScanInProgress = false)
                        } else {
                            currentReady
                        }
                    }
                    return@launch
                }
                try {
                    if (!isCurrentLocalOnlyAudit(generation)) return@launch
                    if (!checkOnline(auditGeneration = generation)) {
                        fail(
                            message = "Local-only scanning requires the SDKMAN service, but Zephyr is offline.",
                            shouldPublish = { it.localOnlyAuditGeneration == generation },
                            clearBusy = { it.copy(localOnlyScanInProgress = false) },
                        )
                        return@launch
                    }
                    if (!isCurrentLocalOnlyAudit(generation)) return@launch
                    runCatchingCancellable {
                        val plan = buildLocalOnlyAuditPlan(mode, ready, generation) ?: return@runCatchingCancellable
                        localOnlyBaseline.value = LocalOnlyAuditBaseline(generation, plan.snapshot, plan.baseline)
                        localOnlyAudit.scan(
                            installedSnapshot = plan.snapshot,
                            initialProgress = plan.initialProgress,
                            targetCandidates = plan.targets,
                            readCandidate = repository::mergedCandidate,
                        ) { progress ->
                            val findings =
                                progress.candidates
                                    .mapNotNull { item -> item.finding?.let { item.candidate to it } }
                                    .toMap()
                            val audited = plan.baseline.map { candidate -> findings[candidate.name] ?: candidate }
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
                    }.onFailure { failure ->
                        if (isCurrentLocalOnlyAudit(generation)) {
                            ZephyrLogger.warn("Local-only scan failed.", failure)
                        }
                        fail(
                            message = "Local-only scan failed: ${failureDetail(failure)}",
                            shouldPublish = { it.localOnlyAuditGeneration == generation },
                            clearBusy = { it.copy(localOnlyScanInProgress = false) },
                        )
                    }
                } finally {
                    _state.updateReady { currentReady ->
                        if (currentReady.localOnlyAuditGeneration == generation && currentReady.localOnlyScanInProgress) {
                            currentReady.copy(localOnlyScanInProgress = false)
                        } else {
                            currentReady
                        }
                    }
                    operationMutex.unlock()
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                _state.updateReady { currentReady ->
                    if (currentReady.localOnlyAuditGeneration == generation) {
                        currentReady.copy(localOnlyScanInProgress = false)
                    } else {
                        currentReady
                    }
                }
            }
        }
        if (localOnlyAuditSlot.installForGeneration(generation, job)) {
            job.start()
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
                        errorMessage =
                            operationState.ledgerFailure ?: if (entry.status == OperationStatus.Succeeded) {
                                null
                            } else {
                                if (entry.transaction == SdkmanTransaction.SelfUpdate) "SDKMAN self-update failed: $message" else message
                            },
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
        if (entry.status == OperationStatus.Interrupted || !operationState.accepting) return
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
                ready
                    .withOperationReceiptStatus(entry)
                    .withDerivedRefreshing(busyTokens = ready.viewModelBusyTokens + token)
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
                            refreshSelectedDetailIfNeeded()
                        }
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("Post-operation refresh failed for ${entry.transaction.title}.", failure)
                    val detail = failureDetail(failure)
                    val warning =
                        if (entry.transaction == SdkmanTransaction.RefreshMetadata) {
                            "Candidate metadata refresh failed: $detail"
                        } else {
                            "Operation completed; refresh failed: $detail"
                        }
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
                    ZephyrLogger.warn("Catalog load failed.", failure)
                    fail("Catalog load failed: ${failureDetail(failure)}") {
                        it.copy(isCatalogLoading = false)
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(isCatalogLoading = false) }
                throw cancelled
            }
        }
    }

    private fun loadDetail(
        candidate: String,
        mutationRefresh: Boolean = false,
    ) {
        val generation = detailReadSlot.nextGeneration()
        val job =
            launchQueuedOperation {
                val shouldLoad =
                    _state.tryUpdateReady(default = false) { state ->
                        if (state.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                            state.copy(detailLoadingCandidate = candidate, errorMessage = null) to true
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
                        val published =
                            fail(
                                message =
                                    if (mutationRefresh) {
                                        "Operation completed; detail refresh failed: $detail"
                                    } else {
                                        "Version load failed: $detail"
                                    },
                                shouldPublish = { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                                clearBusy = {
                                    it.copy(
                                        detailLoadingCandidate =
                                            if (it.detailLoadingCandidate == candidate) null else it.detailLoadingCandidate,
                                    )
                                },
                            )
                        if (published) {
                            ZephyrLogger.warn("Version load failed for $candidate.", failure)
                        }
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

    private fun refreshSelectedDetailIfNeeded() {
        val ready = _state.value as? ZephyrUiState.Ready ?: return
        val selected = ready.selectedCandidate ?: return
        loadDetail(selected.name, mutationRefresh = true)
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
        ZephyrLogger.warn(message)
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

    private suspend fun loadActivityEvents(warnings: MutableList<String>): List<ActivityEvent> {
        val loaded =
            runCatchingCancellable { activityStore.load() }
                .onSuccess { activityLedgerReadable.value = true }
                .getOrElse { failure ->
                    activityLedgerReadable.value = false
                    ZephyrLogger.warn("Unable to load the activity ledger.", failure)
                    warnings += "Activity ledger could not be loaded: ${failureDetail(failure)}"
                    emptyList()
                }.sortedByDescending(ActivityEvent::timestampEpochMillis)
                .take(MAX_ACTIVITY_EVENTS)
        val nextId = (loaded.maxOfOrNull(ActivityEvent::id) ?: 0L) + 1L
        nextActivityId.update { current -> maxOf(current, nextId) }
        return loaded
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

    private suspend fun loadAndReconcileOperations(): List<OperationJournalEntry> = operations.initialize().entries

    private suspend fun loadProtectedVersions(warnings: MutableList<String>): Set<ProtectedVersion> =
        runCatchingCancellable {
            repository.protectedVersions()
        }.getOrElse { failure ->
            ZephyrLogger.warn("Unable to load protected SDKMAN versions.", failure)
            warnings += "Protected SDKMAN versions could not be loaded: ${failureDetail(failure)}"
            emptySet()
        }

    private suspend fun loadIntegrityChecks(warnings: MutableList<String>): List<IntegrityCheck> =
        runCatchingCancellable {
            repository.integrityChecks()
        }.getOrElse { failure ->
            ZephyrLogger.warn("Unable to run SDKMAN integrity checks.", failure)
            warnings += "SDKMAN integrity checks could not be loaded: ${failureDetail(failure)}"
            emptyList()
        }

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
