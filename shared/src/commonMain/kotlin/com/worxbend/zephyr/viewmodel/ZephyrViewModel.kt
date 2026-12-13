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
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _state = MutableStateFlow<ZephyrUiState>(ZephyrUiState.Loading)
    val state: StateFlow<ZephyrUiState> = _state
    private val operationMutex = Mutex()
    private val connectivityMutex = Mutex()
    private val activityStoreMutex = Mutex()
    private val localOnlyAudit = LocalOnlyAudit(localOnlyScanConcurrency)
    private val localOnlyBaseline = MutableStateFlow<LocalOnlyAuditBaseline?>(null)
    private val nextActivityId = MutableStateFlow(1L)
    private val activityLedgerReadable = MutableStateFlow(false)
    private val pendingActivityPersistJobs = MutableStateFlow<Set<Job>>(emptySet())
    private val detailReadSlot = GenerationJobSlot()
    private val transactionPreviewSlot = GenerationJobSlot()
    private val refreshAllPending = MutableStateFlow(false)
    private val scheduledMetadataRefreshTracker = ScheduledMetadataRefreshTracker()
    private val operations = OperationCoordinator(repository, operationStore, dispatcher, clock, ::operationCompleted)

    init {
        scope.launch {
            operations.state.collect { operationState ->
                _state.updateReady { ready ->
                    val updated =
                        ready.copy(
                            operationJournal = operationState.entries,
                            liveOperationIds = operationState.liveOperationIds,
                            isRefreshing = ready.isRefreshing || operationState.liveOperationIds.isNotEmpty(),
                            operationLedgerError = operationState.ledgerFailure,
                            errorMessage = operationState.ledgerFailure ?: ready.errorMessage,
                        )
                    operationState.entries.firstOrNull()?.let(updated::withBatchProgress) ?: updated
                }
            }
        }
        refreshAll()
    }

    fun close() {
        operations.close()
        scope.cancel()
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
                        scope.cancel()
                    }
                    joined = joinScope(remainingBudgetMillis())
                    true
                } != null
            } finally {
                operations.close()
                scope.cancel()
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

    private suspend fun joinScope(budgetMillis: Long): Boolean {
        val job = scope.coroutineContext[Job] ?: return true
        if (job.isCompleted) return true
        if (budgetMillis <= 0L) return false
        return withTimeoutOrNull(budgetMillis) {
            job.join()
            true
        } ?: false
    }

    suspend fun retryOperationPersistence(): Boolean = operations.retryPersistence()

    fun refreshAll() {
        if (!refreshAllPending.compareAndSet(false, true)) return
        detailReadSlot.cancel()
        transactionPreviewSlot.cancel()
        _state.updateReady { ready ->
            ready.copy(
                detailLoadingCandidate = null,
                transactionPreviewLoading = false,
                transactionPreviewGeneration = ready.transactionPreviewGeneration + 1L,
            )
        }
        val job =
            launchQueuedOperation {
                try {
                    detailReadSlot.cancel()
                    transactionPreviewSlot.cancel()
                    _state.value = ZephyrUiState.Loading
                    runCatchingCancellable {
                        val detected = repository.detect()
                        if (!detected.isInstalled) {
                            _state.value = ZephyrUiState.SdkmanMissing(detected.reason ?: "SDKMAN could not be found.")
                        } else {
                            _state.value =
                                hydrateReadyState(
                                    detected = detected,
                                    route = ZephyrRoute.Overview,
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
                } finally {
                    refreshAllPending.value = false
                }
            }
        job.invokeOnCompletion { refreshAllPending.value = false }
    }

    private suspend fun hydrateReadyState(
        detected: SdkmanStatus,
        route: ZephyrRoute,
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
        val protectedVersions = loadProtectedVersions()
        val integrityChecks = loadIntegrityChecks()
        val operationJournal = loadAndReconcileOperations()
        val activityEvents = loadActivityEvents()
        val operationState = operations.state.value
        val ledgerFailure = operationState.ledgerFailure
        val startupWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
        return ZephyrUiState.Ready(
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
            errorMessage = ledgerFailure ?: fallbackError ?: startupWarning,
            lastOutcome = lastOutcome?.invoke(candidates),
            operationJournal = operationJournal,
            operationLedgerError = ledgerFailure,
            liveOperationIds = operationState.liveOperationIds,
            activityEvents = activityEvents,
            protectedVersions = protectedVersions,
            integrityChecks = integrityChecks,
        )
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
        var acknowledgedActivity = false
        _state.updateReady { ready ->
            acknowledgedActivity = false
            val currentId = ready.activityEvents.firstOrNull { !it.acknowledged }?.id
            val updatedEvents =
                if (currentId == null) {
                    ready.activityEvents
                } else {
                    acknowledgedActivity = true
                    ready.activityEvents.map { event ->
                        if (event.id == currentId) event.copy(acknowledged = true) else event
                    }
                }
            ready.copy(
                errorMessage = null,
                lastOutcome = null,
                activityEvents = updatedEvents,
            )
        }
        if (acknowledgedActivity) {
            persistActivityEventsAsync()
        }
    }

    fun toggleActivityCenter() {
        _state.updateReady { it.copy(activityCenterOpen = !it.activityCenterOpen) }
    }

    fun dismissActivity(eventId: Long) {
        var changed = false
        _state.updateReady { ready ->
            changed = false
            val updatedEvents =
                ready.activityEvents.map { event ->
                    if (event.id == eventId && !event.acknowledged) {
                        changed = true
                        event.copy(acknowledged = true)
                    } else {
                        event
                    }
                }
            if (changed) ready.copy(activityEvents = updatedEvents) else ready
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
        var admitted = false
        var previewGeneration = 0L
        _state.updateReady { ready ->
            admitted = false
            when {
                ready.operationLedgerError != null -> {
                    ready.copy(errorMessage = ready.operationLedgerError)
                }

                ready.hasActiveOperation() || ready.pendingTransaction != null -> {
                    ready
                }

                transaction is SdkmanTransaction.CleanLocalOnly && !ready.isEligibleLocalOnlyCleanup(transaction) -> {
                    ready.copy(
                        errorMessage =
                            "Only findings completed with trusted evidence in the latest local-only audit can be reviewed for cleanup.",
                    )
                }

                else -> {
                    admitted = true
                    previewGeneration = ready.transactionPreviewGeneration + 1L
                    ready.copy(
                        transactionPreviewLoading = true,
                        pendingTransactionDiskImpact = null,
                        transactionPreviewGeneration = previewGeneration,
                    )
                }
            }
        }
        if (!admitted) return
        val slotGeneration = transactionPreviewSlot.nextGeneration()
        if ((_state.value as? ZephyrUiState.Ready)?.transactionPreviewGeneration != previewGeneration) return
        val job =
            scope.launch {
                try {
                    if (transaction.requiresNetwork && !checkOnline()) {
                        _state.updateReady {
                            if (it.transactionPreviewGeneration == previewGeneration && transactionPreviewSlot.isCurrent(slotGeneration)) {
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
                        if (it.transactionPreviewGeneration == previewGeneration && transactionPreviewSlot.isCurrent(slotGeneration)) {
                            it.copy(
                                pendingTransaction = transaction,
                                pendingTransactionDiskImpact = estimate,
                                transactionPreviewLoading = false,
                            )
                        } else {
                            it
                        }
                    }
                } catch (cancelled: CancellationException) {
                    _state.updateReady {
                        if (it.transactionPreviewGeneration == previewGeneration) {
                            it.copy(transactionPreviewLoading = false)
                        } else {
                            it
                        }
                    }
                    throw cancelled
                }
            }
        transactionPreviewSlot.install(slotGeneration, job)
    }

    fun refreshConnectivity() {
        if (_state.value !is ZephyrUiState.Ready) return
        _state.updateReady {
            it.copy(connectivityStatus = it.connectivityStatus.copy(state = ConnectivityState.Checking))
        }
        scope.launch {
            checkOnline()
        }
    }

    fun refreshIntegrity() {
        launchOperation {
            if (!beginRefresh()) return@launchOperation
            try {
                runCatchingCancellable {
                    retryRead(RetryableReadOperation.IntegrityChecks) {
                        repository.integrityChecks()
                    }
                }.onSuccess { checks ->
                    _state.updateReady {
                        it.copy(
                            integrityChecks = checks,
                            isRefreshing = it.liveOperationIds.isNotEmpty(),
                            lastOutcome = "SDKMAN integrity checks completed.",
                            errorMessage = null,
                        )
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("SDKMAN integrity checks failed.", failure)
                    fail("SDKMAN integrity checks failed: ${failureDetail(failure)}") {
                        it.copy(isRefreshing = it.liveOperationIds.isNotEmpty())
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(isRefreshing = it.liveOperationIds.isNotEmpty()) }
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
        scope.launch {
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
        transactionPreviewSlot.cancel()
        _state.updateReady {
            it.copy(
                pendingTransaction = null,
                pendingTransactionDiskImpact = null,
                transactionPreviewLoading = false,
                transactionPreviewGeneration = it.transactionPreviewGeneration + 1L,
            )
        }
    }

    fun confirmTransaction(): Deferred<OperationAdmission>? {
        var transaction: SdkmanTransaction? = null
        _state.updateReady { ready ->
            transaction = null
            val pending = ready.pendingTransaction ?: return@updateReady ready
            transaction = pending
            ready.copy(
                pendingTransaction = null,
                pendingTransactionDiskImpact = null,
                transactionPreviewLoading = false,
                transactionPreviewGeneration = ready.transactionPreviewGeneration + 1L,
            )
        }
        val confirmed = transaction ?: return null
        transactionPreviewSlot.cancel()
        return submitTransaction(confirmed)
    }

    private fun submitTransaction(
        transaction: SdkmanTransaction,
        mode: SubmissionMode = SubmissionMode.Immediate,
    ): Deferred<OperationAdmission>? {
        var admitted = false
        var previewGeneration = 0L
        _state.updateReady { ready ->
            admitted = false
            if (
                mode.requireIdle &&
                (ready.operationLedgerError != null || ready.hasActiveOperation() || ready.pendingTransaction != null)
            ) {
                ready
            } else {
                admitted = true
                previewGeneration = ready.transactionPreviewGeneration + 1L
                ready.copy(
                    localOnlyAuditGeneration = ready.localOnlyAuditGeneration + 1L,
                    localOnlyScanProgress = null,
                    localOnlyScanInProgress = false,
                    transactionPreviewLoading = true,
                    transactionPreviewGeneration = previewGeneration,
                    isRefreshing = true,
                    errorMessage = null,
                )
            }
        }
        if (!admitted) return null
        localOnlyBaseline.value = null
        if (mode.trackScheduledMetadataRefresh) {
            scheduledMetadataRefreshTracker.recordSubmission()
        }
        val admission =
            try {
                operations.submit(transaction)
            } catch (cancelled: CancellationException) {
                if (mode.trackScheduledMetadataRefresh) {
                    scheduledMetadataRefreshTracker.recordRejected()
                }
                throw cancelled
            }
        scope.launch {
            try {
                when (val result = admission.await()) {
                    is OperationAdmission.Accepted -> {
                        if (mode.trackScheduledMetadataRefresh) {
                            scheduledMetadataRefreshTracker.recordAccepted(result.operationId)
                        }
                        _state.updateReady { ready ->
                            if (ready.transactionPreviewGeneration == previewGeneration) {
                                ready.copy(transactionPreviewLoading = false)
                            } else {
                                ready
                            }
                        }
                    }

                    is OperationAdmission.Rejected -> {
                        if (mode.trackScheduledMetadataRefresh) {
                            scheduledMetadataRefreshTracker.recordRejected()
                        }
                        _state.updateReady { ready ->
                            ready.copy(
                                transactionPreviewLoading =
                                    if (ready.transactionPreviewGeneration == previewGeneration) {
                                        false
                                    } else {
                                        ready.transactionPreviewLoading
                                    },
                                isRefreshing = ready.liveOperationIds.isNotEmpty(),
                                errorMessage = result.reason,
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { ready ->
                    if (ready.transactionPreviewGeneration == previewGeneration) {
                        ready.copy(transactionPreviewLoading = false)
                    } else {
                        ready
                    }
                }
                throw cancelled
            }
        }
        return admission
    }

    fun exportJournal() {
        var entries: List<OperationJournalEntry>? = null
        _state.updateReady { ready ->
            entries = null
            when {
                ready.journalExportInProgress -> {
                    ready
                }

                ready.operationJournal.isEmpty() -> {
                    ready.copy(lastOutcome = "The operation journal is empty.")
                }

                else -> {
                    entries = ready.operationJournal
                    ready.copy(journalExportInProgress = true, errorMessage = null)
                }
            }
        }
        val toExport = entries ?: return
        scope.launch {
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
        var claimedReady: ZephyrUiState.Ready? = null
        _state.updateReady { ready ->
            claimedReady = null
            if (ready.diagnosticsExportInProgress) {
                ready
            } else {
                claimedReady = ready
                ready.copy(diagnosticsExportInProgress = true, errorMessage = null)
            }
        }
        val ready = claimedReady ?: return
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
        scope.launch {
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
            if (!beginRefresh()) return@launchOperation
            try {
                runCatchingCancellable {
                    val outcome = repository.setVersionProtected(candidate, version, protected)
                    outcome to repository.protectedVersions()
                }.onSuccess { (outcome, protectedVersions) ->
                    _state.updateReady {
                        it.copy(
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
                            isRefreshing = it.liveOperationIds.isNotEmpty(),
                            lastOutcome = outcome.message,
                            errorMessage = if (outcome.success) null else outcome.message,
                        )
                    }
                }.onFailure { failure ->
                    ZephyrLogger.warn("Protected-version update failed.", failure)
                    fail("Protected-version update failed: ${failureDetail(failure)}") {
                        it.copy(isRefreshing = it.liveOperationIds.isNotEmpty())
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(isRefreshing = it.liveOperationIds.isNotEmpty()) }
                throw cancelled
            }
        }
    }

    fun refreshInstalled() {
        launchOperation {
            if (!beginRefresh()) return@launchOperation
            try {
                runCatchingCancellable {
                    val candidates =
                        retryRead(RetryableReadOperation.InstalledCandidates) {
                            repository.installedCandidates()
                        }
                    _state.updateReady {
                        it.copy(
                            candidates = candidates,
                            catalog = it.catalog.withInstalledCandidates(candidates),
                            storageInventory = null,
                            storageInventoryGeneration = it.storageInventoryGeneration + 1L,
                            localOnlyScanProgress = null,
                            localOnlyAuditGeneration = it.localOnlyAuditGeneration + 1L,
                            isRefreshing = it.liveOperationIds.isNotEmpty(),
                            errorMessage = null,
                        )
                    }
                    localOnlyBaseline.value = null
                    refreshSelectedDetailIfNeeded()
                }.onFailure { failure ->
                    ZephyrLogger.warn("Refresh failed.", failure)
                    fail("Refresh failed: ${failureDetail(failure)}") {
                        it.copy(isRefreshing = it.liveOperationIds.isNotEmpty())
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { it.copy(isRefreshing = it.liveOperationIds.isNotEmpty()) }
                throw cancelled
            }
        }
    }

    fun refreshStorage() {
        launchOperation {
            var admittedCandidates: List<Candidate>? = null
            var storageGeneration = 0L
            _state.updateReady { ready ->
                admittedCandidates = null
                if (ready.hasActiveOperation()) {
                    ready
                } else {
                    admittedCandidates = ready.candidates
                    storageGeneration = ready.storageInventoryGeneration
                    ready.copy(
                        storageScanInProgress = true,
                        errorMessage = null,
                    )
                }
            }
            val candidates = admittedCandidates ?: return@launchOperation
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
                    val isCurrent = (_state.value as? ZephyrUiState.Ready)?.storageInventoryGeneration == storageGeneration
                    if (isCurrent) {
                        fail("Storage inventory failed: ${failureDetail(failure)}") {
                            it.copy(storageScanInProgress = false)
                        }
                    } else {
                        _state.updateReady { it.copy(storageScanInProgress = false) }
                    }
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
        scope.launch {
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
        val current = _state.value as? ZephyrUiState.Ready ?: return
        if (current.pendingTransaction != null || current.transactionPreviewLoading) {
            _state.updateReady {
                it.copy(errorMessage = "Finish or dismiss the pending transaction review before starting an audit.")
            }
            return
        }
        if (current.hasActiveOperation() ||
            operations.state.value.liveOperationIds
                .isNotEmpty()
        ) {
            return
        }
        launchOperation {
            var admittedReady: ZephyrUiState.Ready? = null
            _state.updateReady { ready ->
                admittedReady = null
                val canAdmitMode =
                    when (mode) {
                        LocalOnlyAuditMode.Full -> true
                        LocalOnlyAuditMode.RetryFailedReads -> !ready.localOnlyScanProgress?.failures.isNullOrEmpty()
                    }
                when {
                    !canAdmitMode -> {
                        ready
                    }

                    ready.pendingTransaction != null || ready.transactionPreviewLoading -> {
                        ready.copy(
                            errorMessage = "Finish or dismiss the pending transaction review before starting an audit.",
                        )
                    }

                    ready.hasActiveOperation() ||
                        operations.state.value.liveOperationIds
                            .isNotEmpty()
                    -> {
                        ready
                    }

                    else -> {
                        admittedReady = ready
                        ready.copy(localOnlyScanInProgress = true, errorMessage = null)
                    }
                }
            }
            val ready = admittedReady ?: return@launchOperation
            val generation = ready.localOnlyAuditGeneration
            try {
                if (!checkOnline(auditGeneration = generation)) {
                    fail(
                        "Local-only scanning requires the SDKMAN service, but Zephyr is offline.",
                        auditGeneration = generation,
                    ) {
                        it.copy(localOnlyScanInProgress = false)
                    }
                    return@launchOperation
                }
                if (!isCurrentLocalOnlyAudit(generation)) return@launchOperation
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
                        fail("Local-only scan failed: ${failureDetail(failure)}", auditGeneration = generation) {
                            it.copy(localOnlyScanInProgress = false)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.updateReady { currentReady ->
                    if (currentReady.localOnlyAuditGeneration == generation) {
                        currentReady.copy(localOnlyScanInProgress = false)
                    } else {
                        currentReady
                    }
                }
                throw cancelled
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
        _state.updateReady {
            it.copy(
                operationJournal = operationState.entries,
                liveOperationIds = operationState.liveOperationIds,
                storageInventory = null,
                storageInventoryGeneration = it.storageInventoryGeneration + 1L,
                localOnlyScanProgress = null,
                localOnlyScanInProgress = false,
                localOnlyAuditGeneration = it.localOnlyAuditGeneration + 1L,
                transactionPreviewLoading = false,
                isRefreshing = operationState.liveOperationIds.isNotEmpty(),
                lastOutcome = message,
                errorMessage =
                    operationState.ledgerFailure ?: if (entry.status == OperationStatus.Succeeded) {
                        null
                    } else {
                        if (entry.transaction == SdkmanTransaction.SelfUpdate) "SDKMAN self-update failed: $message" else message
                    },
            )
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
        if (entry.status == OperationStatus.Interrupted || !operationState.accepting) return
        refreshAfterOperation(entry)
    }

    /** Read failures are presentation warnings, never execution receipts. */
    private fun refreshAfterOperation(entry: OperationJournalEntry) {
        val scheduled =
            entry.transaction == SdkmanTransaction.RefreshMetadata && scheduledMetadataRefreshTracker.consume(entry.id)
        launchQueuedOperation {
            _state.updateReady { ready ->
                ready
                    .withOperationReceiptStatus(entry)
                    .copy(isRefreshing = true)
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
                _state.updateReady { it.copy(isRefreshing = it.liveOperationIds.isNotEmpty(), isCatalogLoading = false) }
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
                var shouldLoad = false
                _state.update { state ->
                    shouldLoad = false
                    if (state is ZephyrUiState.Ready && state.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                        shouldLoad = true
                        state.copy(detailLoadingCandidate = candidate, errorMessage = null)
                    } else {
                        state
                    }
                }
                if (!shouldLoad) return@launchQueuedOperation
                try {
                    if (!checkOnline()) {
                        if (detailReadSlot.isCurrent(generation)) {
                            fail("Version loading requires the SDKMAN service, but Zephyr is offline.") {
                                it.copy(
                                    detailLoadingCandidate =
                                        if (it.detailLoadingCandidate == candidate) null else it.detailLoadingCandidate,
                                )
                            }
                        }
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
                        if (detailReadSlot.isCurrent(generation) &&
                            (_state.value as? ZephyrUiState.Ready)?.displaysCandidate(candidate) == true
                        ) {
                            ZephyrLogger.warn("Version load failed for $candidate.", failure)
                            val detail = failureDetail(failure)
                            fail(
                                if (mutationRefresh) {
                                    "Operation completed; detail refresh failed: $detail"
                                } else {
                                    "Version load failed: $detail"
                                },
                            ) {
                                it.copy(
                                    detailLoadingCandidate =
                                        if (it.detailLoadingCandidate == candidate) null else it.detailLoadingCandidate,
                                )
                            }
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

    private fun beginRefresh(): Boolean {
        var admitted = false
        _state.updateReady { ready ->
            admitted = false
            if (ready.hasActiveOperation()) {
                ready
            } else {
                admitted = true
                ready.copy(isRefreshing = true, errorMessage = null, lastOutcome = null)
            }
        }
        return admitted
    }

    private fun launchOperation(block: suspend () -> Unit) {
        scope.launch {
            if (!operationMutex.tryLock()) return@launch
            try {
                block()
            } finally {
                operationMutex.unlock()
            }
        }
    }

    private fun launchQueuedOperation(block: suspend () -> Unit): Job =
        scope.launch {
            operationMutex.withLock { block() }
        }

    private fun isCurrentLocalOnlyAudit(generation: Long): Boolean =
        (_state.value as? ZephyrUiState.Ready)?.localOnlyAuditGeneration == generation

    private fun fail(
        message: String,
        auditGeneration: Long? = null,
        clearBusy: (ZephyrUiState.Ready) -> ZephyrUiState.Ready = { it },
    ) {
        var published = false
        _state.updateReady { ready ->
            published = auditGeneration == null || ready.localOnlyAuditGeneration == auditGeneration
            if (!published) {
                ready
            } else {
                val cleared = clearBusy(ready)
                cleared.copy(
                    isRefreshing = cleared.isRefreshing || cleared.liveOperationIds.isNotEmpty(),
                    errorMessage = message,
                )
            }
        }
        if (!published) return
        ZephyrLogger.warn(message)
        recordActivity(message, ActivitySeverity.Error)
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

    private suspend fun loadActivityEvents(): List<ActivityEvent> {
        val loaded =
            runCatchingCancellable { activityStore.load() }
                .onSuccess { activityLedgerReadable.value = true }
                .getOrElse { failure ->
                    activityLedgerReadable.value = false
                    ZephyrLogger.warn("Unable to load the activity ledger.", failure)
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
            scope.launch(start = CoroutineStart.LAZY) {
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

    private suspend fun loadProtectedVersions(): Set<ProtectedVersion> =
        runCatchingCancellable {
            repository.protectedVersions()
        }.getOrElse { failure ->
            ZephyrLogger.warn("Unable to load protected SDKMAN versions.", failure)
            emptySet()
        }

    private suspend fun loadIntegrityChecks(): List<IntegrityCheck> =
        runCatchingCancellable {
            repository.integrityChecks()
        }.getOrElse { failure ->
            ZephyrLogger.warn("Unable to run SDKMAN integrity checks.", failure)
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

private data class LocalOnlyAuditPlan(
    val snapshot: List<Candidate>,
    val baseline: List<Candidate>,
    val targets: Set<String>,
    val initialProgress: LocalOnlyScanProgress?,
)

internal class ScheduledMetadataRefreshTracker {
    private data class State(
        val pendingSubmissions: Int = 0,
        val acceptedOperationIds: Set<Long> = emptySet(),
        val consumedDuringSubmitIds: Set<Long> = emptySet(),
    )

    private val state = MutableStateFlow(State())

    fun recordSubmission() {
        state.update { it.copy(pendingSubmissions = it.pendingSubmissions + 1) }
    }

    fun recordAccepted(operationId: Long) {
        state.update { tracker ->
            if (operationId in tracker.consumedDuringSubmitIds) {
                tracker.copy(consumedDuringSubmitIds = tracker.consumedDuringSubmitIds - operationId)
            } else {
                tracker.copy(
                    pendingSubmissions = (tracker.pendingSubmissions - 1).coerceAtLeast(0),
                    acceptedOperationIds = tracker.acceptedOperationIds + operationId,
                )
            }
        }
    }

    fun recordRejected() {
        state.update { it.copy(pendingSubmissions = (it.pendingSubmissions - 1).coerceAtLeast(0)) }
    }

    fun consume(operationId: Long): Boolean {
        var matched = false
        state.update { tracker ->
            matched = false
            when {
                operationId in tracker.acceptedOperationIds -> {
                    matched = true
                    tracker.copy(acceptedOperationIds = tracker.acceptedOperationIds - operationId)
                }

                tracker.pendingSubmissions > 0 -> {
                    matched = true
                    tracker.copy(
                        pendingSubmissions = tracker.pendingSubmissions - 1,
                        consumedDuringSubmitIds = tracker.consumedDuringSubmitIds + operationId,
                    )
                }

                else -> {
                    tracker
                }
            }
        }
        return matched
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
