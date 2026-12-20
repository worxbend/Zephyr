package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.ReadRetryStatus
import com.worxbend.zephyr.domain.RetryableReadOperation
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.withInstalledCandidates
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ViewModelReadCoordinator(
    private val repository: SdkmanRepository,
    private val journalExporter: OperationJournalExporter,
    private val diagnosticsExporter: DiagnosticsExporter,
    private val readRetryDelaysMillis: List<Long>,
    private val clock: () -> Long,
    private val state: MutableStateFlow<ZephyrUiState>,
    private val workScope: CoroutineScope,
    private val operationMutex: Mutex,
    private val currentOperationState: () -> OperationCoordinatorState,
    private val launchOperation: ((() -> Unit)?, suspend ((() -> Unit) -> Unit) -> Unit) -> Unit,
    private val launchQueuedOperation: (CoroutineStart, suspend ((() -> Unit) -> Unit) -> Unit) -> Job,
    private val beginRefresh: (dismissPendingReview: Boolean) -> Long?,
    private val releaseBusyToken: (Long) -> Unit,
    private val onCancelLocalOnlyAuditUpTo: (Long) -> Unit,
    private val onClearLocalOnlyBaseline: () -> Unit,
    private val onFail: (message: String, cause: Throwable?, shouldPublish: (ZephyrUiState.Ready) -> Boolean) -> Unit,
) {
    private val connectivityMutex = Mutex()
    private val detailReadSlot = GenerationJobSlot()
    private val catalogReadSlot = GenerationJobSlot()
    private val storageReadSlot = GenerationJobSlot()
    private val connectivitySlot = GenerationJobSlot()

    val currentStorageGeneration: Long
        get() = storageReadSlot.currentGeneration

    fun cancelDetailRead() {
        detailReadSlot.cancel()
    }

    fun cancelStorageReadUpTo(generation: Long) {
        storageReadSlot.cancelUpTo(generation)
    }

    fun cancelPendingReads(storageGenerationUpTo: Long?) {
        detailReadSlot.cancel()
        catalogReadSlot.cancel()
        connectivitySlot.cancel()
        if (storageGenerationUpTo != null) {
            storageReadSlot.cancelUpTo(storageGenerationUpTo)
        } else {
            storageReadSlot.cancel()
        }
    }

    fun refreshConnectivity() {
        if (!workScope.isActive) return
        if (state.value !is ZephyrUiState.Ready) return
        val generation = connectivitySlot.nextGeneration()
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                val enteredChecking =
                    state.tryUpdateReady(default = false) { ready ->
                        if (connectivitySlot.isCurrent(generation)) {
                            ready.copy(
                                connectivityStatus = ready.connectivityStatus.copy(state = ConnectivityState.Checking),
                            ) to true
                        } else {
                            ready to false
                        }
                    }
                if (!enteredChecking) return@launch
                checkOnline(connectivityGeneration = generation)
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                state.updateReady { ready ->
                    if (connectivitySlot.isCurrent(generation)) {
                        ready.copy(connectivityStatus = ready.connectivityStatus.restoreNonChecking())
                    } else {
                        ready
                    }
                }
            }
        }
        if (connectivitySlot.install(generation, job)) {
            job.start()
        }
    }

    suspend fun checkOnline(
        auditGeneration: Long? = null,
        connectivityGeneration: Long? = null,
    ): Boolean =
        connectivityMutex.withLock {
            val status =
                runCatchingCancellable {
                    repository.checkConnectivity()
                }.getOrElse { failure ->
                    ZephyrLogger.warn("SDKMAN connectivity check failed.", failure)
                    ConnectivityStatus.from(
                        ConnectivityDiagnostic(
                            route =
                                (state.value as? ZephyrUiState.Ready)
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
            state.updateReady {
                val auditCurrent = auditGeneration == null || it.localOnlyAuditGeneration == auditGeneration
                val connectivityCurrent =
                    connectivityGeneration == null || connectivitySlot.isCurrent(connectivityGeneration)
                if (auditCurrent && connectivityCurrent) it.copy(connectivityStatus = status) else it
            }
            status.diagnostic?.outcome == ConnectivityOutcome.Online
        }

    fun refreshIntegrity() {
        runBusyRefresh(
            failurePrefix = "SDKMAN integrity checks failed",
            load = {
                retryRead(RetryableReadOperation.IntegrityChecks) {
                    repository.integrityChecks()
                }
            },
            onSuccess = { checks ->
                state.updateReady {
                    it
                        .copy(
                            integrityChecks = checks,
                            lastOutcome = "SDKMAN integrity checks completed.",
                        ).withClearedError()
                }
            },
        )
    }

    fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ) {
        runBusyRefresh(
            failurePrefix = "Protected-version update failed",
            dismissPendingReview = true,
            load = {
                val outcome = repository.setVersionProtected(candidate, version, protected)
                outcome to repository.protectedVersions()
            },
            onSuccess = { (outcome, protectedVersions) ->
                state.updateReady {
                    it
                        .copy(
                            protectedVersions = protectedVersions,
                            storageInventory =
                                it.storageInventory?.copy(
                                    versions =
                                        it.storageInventory.versions.map { entry ->
                                            entry.copy(
                                                isProtected =
                                                    ProtectedVersion(entry.candidate, entry.version) in protectedVersions,
                                            )
                                        },
                                ),
                            lastOutcome = outcome.message,
                        ).withErrorMessage(if (outcome.success) null else outcome.message)
                }
            },
            onRefused = {
                state.updateReady {
                    it.withErrorMessage(
                        "Another task is running; protection for $candidate $version was not changed. " +
                            "Try again when it finishes.",
                    )
                }
            },
        )
    }

    fun refreshInstalled() {
        runBusyRefresh(
            failurePrefix = "Refresh failed",
            dismissPendingReview = true,
            load = {
                retryRead(RetryableReadOperation.InstalledCandidates) {
                    repository.installedCandidates()
                }
            },
            onSuccess = { candidates ->
                val invalidatedGenerations =
                    state.tryUpdateReady<Pair<Long, Long>?>(default = null) { ready ->
                        val invalidated = ready.invalidateStorageInventory().invalidateLocalOnlyAudit()
                        invalidated
                            .withSyncedCandidates(candidates)
                            .withClearedError() to
                            (invalidated.storageInventoryGeneration to invalidated.localOnlyAuditGeneration)
                    }
                if (invalidatedGenerations != null) {
                    val (nextStorageGeneration, nextAuditGeneration) = invalidatedGenerations
                    storageReadSlot.cancelUpTo(nextStorageGeneration)
                    onCancelLocalOnlyAuditUpTo(nextAuditGeneration)
                } else {
                    onClearLocalOnlyBaseline()
                }
                refreshSelectedDetailIfNeeded()
            },
        )
    }

    fun refreshStorage() {
        if (!workScope.isActive) return
        val claimed =
            state.tryUpdateReady<Pair<List<Candidate>, Long>?>(default = null) { ready ->
                if (ready.hasActiveOrLiveOperation(currentOperationState().liveOperationIds)) {
                    ready to null
                } else {
                    ready.copy(storageScanInProgress = true) to (ready.candidates to ready.storageInventoryGeneration)
                }
            } ?: return
        val (candidates, storageGeneration) = claimed
        val clearBusy: () -> Unit = {
            state.updateReady { ready ->
                if (ready.storageInventoryGeneration == storageGeneration && ready.storageScanInProgress) {
                    ready.copy(storageScanInProgress = false)
                } else {
                    ready
                }
            }
        }
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                if (!operationMutex.tryLock()) {
                    clearBusy()
                    return@launch
                }
                try {
                    try {
                        val stillCurrent =
                            state.tryUpdateReady(default = false) { ready ->
                                if (ready.storageInventoryGeneration == storageGeneration) {
                                    ready.withClearedError(ledgerFailure = currentOperationState().ledgerFailure) to true
                                } else {
                                    ready to false
                                }
                            }
                        if (!stillCurrent) {
                            return@launch
                        }
                        runCatchingCancellable {
                            repository.storageInventory(candidates)
                        }.onSuccess { inventory ->
                            state.updateReady { ready ->
                                if (ready.storageInventoryGeneration == storageGeneration) {
                                    ready.copy(
                                        storageInventory = inventory,
                                        lastOutcome = "Measured ${inventory.versions.size} installed version payload(s).",
                                    )
                                } else {
                                    ready
                                }
                            }
                        }.onFailure { failure ->
                            onFail(
                                "Storage inventory failed: ${failureDetail(failure)}",
                                failure,
                                { it.storageInventoryGeneration == storageGeneration },
                            )
                        }
                    } finally {
                        operationMutex.unlock()
                    }
                } finally {
                    clearBusy()
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearBusy()
            }
        }
        if (storageReadSlot.installForGeneration(storageGeneration, job)) {
            job.start()
        } else {
            clearBusy()
        }
    }

    fun ensureCatalog() {
        val ready = state.value as? ZephyrUiState.Ready ?: return
        if (ready.catalog.isNotEmpty() && !ready.catalogIsCached) return
        if (!workScope.isActive) return
        val generation = catalogReadSlot.nextGeneration()
        val clearCatalogBusy: () -> Unit = {
            state.updateReady { readyState ->
                if (catalogReadSlot.isCurrent(generation) && readyState.isCatalogLoading) {
                    readyState.copy(isCatalogLoading = false)
                } else {
                    readyState
                }
            }
        }
        val job =
            launchQueuedOperation(CoroutineStart.LAZY) { onAfterUnlock ->
                val claim = claimCatalogLoad(generation) ?: return@launchQueuedOperation
                onAfterUnlock(clearCatalogBusy)
                val current = claim.snapshot
                if (!checkOnline()) {
                    if (current.catalogIsCached && current.catalog.isNotEmpty()) {
                        state.updateReady {
                            if (catalogReadSlot.isCurrent(generation)) {
                                it
                                    .withClearedError()
                                    .copy(lastOutcome = "Showing cached candidate metadata while offline.")
                            } else {
                                it
                            }
                        }
                    } else {
                        onFail(
                            "Catalog loading requires the SDKMAN service, but Zephyr is offline.",
                            null,
                            { catalogReadSlot.isCurrent(generation) },
                        )
                    }
                    return@launchQueuedOperation
                }
                runCatchingCancellable {
                    var refreshPending = claim.refreshMetadata
                    val catalog =
                        retryRead(RetryableReadOperation.CandidateCatalog) {
                            val refreshMetadata = refreshPending
                            refreshPending = false
                            repository.catalog(refreshMetadata = refreshMetadata)
                        }
                    state.updateReady {
                        if (!catalogReadSlot.isCurrent(generation)) {
                            it
                        } else if (claim.refreshMetadata) {
                            it.copy(
                                catalog = catalog.withInstalledCandidates(it.candidates),
                                catalogCachedAtEpochMillis = null,
                                catalogIsCached = false,
                                lastOutcome = "Loaded ${catalog.size} SDKMAN packages.",
                            )
                        } else {
                            it.copy(
                                catalog = catalog.withInstalledCandidates(it.candidates),
                                catalogCachedAtEpochMillis = current.catalogCachedAtEpochMillis,
                                catalogIsCached = true,
                                lastOutcome =
                                    "Loaded ${catalog.size} SDKMAN packages. Metadata refresh waits until the running task finishes.",
                            )
                        }
                    }
                }.onFailure { failure ->
                    onFail(
                        "Catalog load failed: ${failureDetail(failure)}",
                        failure,
                        { catalogReadSlot.isCurrent(generation) },
                    )
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearCatalogBusy()
            }
        }
        if (catalogReadSlot.install(generation, job)) {
            job.start()
        }
    }

    fun loadDetail(
        candidate: String,
        trigger: DetailLoadTrigger = DetailLoadTrigger.Navigation,
    ) {
        if (!workScope.isActive) return
        val generation = detailReadSlot.nextGeneration()
        val clearDetailBusy: () -> Unit = {
            state.updateReady { ready ->
                if (detailReadSlot.isCurrent(generation)) {
                    ready.clearDetailLoading(candidate)
                } else {
                    ready
                }
            }
        }
        val job =
            launchQueuedOperation(CoroutineStart.LAZY) { onAfterUnlock ->
                val shouldLoad =
                    state.tryUpdateReady(default = false) { ready ->
                        if (ready.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                            val preserveExistingError =
                                trigger is DetailLoadTrigger.PairedNavigation ||
                                    (trigger is DetailLoadTrigger.PostMutation && !trigger.operationError.isNullOrBlank())
                            val base = ready.copy(detailLoadingCandidate = candidate)
                            val updated =
                                if (preserveExistingError) {
                                    base.withErrorMessage(
                                        message = base.errorMessage,
                                        ledgerFailure = currentOperationState().ledgerFailure,
                                    )
                                } else {
                                    base.withClearedError(ledgerFailure = currentOperationState().ledgerFailure)
                                }
                            updated to true
                        } else {
                            ready to false
                        }
                    }
                if (!shouldLoad) return@launchQueuedOperation
                onAfterUnlock(clearDetailBusy)
                if (!checkOnline()) {
                    onFail(
                        detailLoadErrorMessage(trigger, offline = true),
                        null,
                        { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                    )
                    return@launchQueuedOperation
                }
                runCatchingCancellable {
                    val merged =
                        retryRead(RetryableReadOperation.CandidateDetail) {
                            repository.mergedCandidate(candidate)
                        }
                    if (merged != null && merged.name != candidate) {
                        onFail(
                            detailLoadErrorMessage(
                                trigger,
                                detail = "Received candidate '${merged.name}' while loading '$candidate'.",
                            ),
                            null,
                            { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                        )
                        return@runCatchingCancellable
                    }
                    val verifiedMerged: Candidate? = merged
                    val invalidatedStorageGeneration =
                        state.tryUpdateReady<Long?>(default = null) { ready ->
                            if (ready.displaysCandidate(candidate) && detailReadSlot.isCurrent(generation)) {
                                if (verifiedMerged != null) {
                                    val invalidated = ready.invalidateStorageInventory()
                                    invalidated.copy(
                                        selectedCandidate = verifiedMerged,
                                        candidates = invalidated.candidates.replaceCandidate(verifiedMerged),
                                    ) to invalidated.storageInventoryGeneration
                                } else {
                                    ready.copy(selectedCandidate = null) to null
                                }
                            } else {
                                ready to null
                            }
                        }
                    if (invalidatedStorageGeneration != null) {
                        storageReadSlot.cancelUpTo(invalidatedStorageGeneration)
                    }
                }.onFailure { failure ->
                    val detail = failureDetail(failure)
                    onFail(
                        detailLoadErrorMessage(trigger, detail = detail),
                        failure,
                        { detailReadSlot.isCurrent(generation) && it.displaysCandidate(candidate) },
                    )
                }
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearDetailBusy()
            }
        }
        if (detailReadSlot.install(generation, job)) {
            job.start()
        }
    }

    fun refreshSelectedDetailIfNeeded(preserveOperationError: String? = null) {
        val ready = state.value as? ZephyrUiState.Ready ?: return
        val candidate = ready.route.displayedCandidate() ?: return
        loadDetail(candidate, trigger = DetailLoadTrigger.PostMutation(preserveOperationError))
    }

    fun exportJournal() {
        runExport(
            ExportSpec(
                claim = { ready ->
                    when {
                        ready.journalExportInProgress -> {
                            ready to null
                        }

                        ready.operationJournal.isEmpty() -> {
                            ready.copy(lastOutcome = "The operation journal is empty.") to null
                        }

                        else -> {
                            ready.withClearedError().copy(journalExportInProgress = true) to ready.operationJournal
                        }
                    }
                },
                clearBusy = { if (it.journalExportInProgress) it.copy(journalExportInProgress = false) else it },
                failureLogMessage = "Operation journal export failed.",
                failurePrefix = "Operation journal export failed",
                export = { entries -> journalExporter.export(entries) },
                successOutcome = { result -> "Exported ${result.exportedEntries} journal entries to ${result.path}." },
            ),
        )
    }

    fun exportDiagnostics() {
        runExport(
            ExportSpec(
                claim = { current ->
                    if (current.diagnosticsExportInProgress) {
                        current to null
                    } else {
                        current.withClearedError().copy(diagnosticsExportInProgress = true) to current
                    }
                },
                clearBusy = { if (it.diagnosticsExportInProgress) it.copy(diagnosticsExportInProgress = false) else it },
                failureLogMessage = "Support bundle export failed.",
                failurePrefix = "Support bundle export failed",
                export = { ready -> diagnosticsExporter.export(ready.toDiagnosticsSnapshot(clock())) },
                successOutcome = { result -> "Exported a redacted support bundle to ${result.path}." },
            ),
        )
    }

    suspend fun loadStartupSnapshot(
        detected: SdkmanStatus,
        fallbackMode: Boolean,
    ): StartupSnapshot {
        val version =
            loadWithWarning(
                logMessage = "Unable to read SDKMAN CLI version.",
                warningPrefix = "SDKMAN CLI version could not be read",
                defaultValue = null,
            ) { repository.cliVersion() }
        val candidates =
            if (!fallbackMode) {
                LoadResult(repository.installedCandidates())
            } else {
                loadWithWarning(
                    logMessage = "Unable to load installed SDKMAN candidates during startup recovery.",
                    warningPrefix = "Installed SDKMAN candidates could not be read",
                    defaultValue = emptyList(),
                ) { repository.installedCandidates() }
            }
        val cachedCatalog =
            loadWithWarning(
                logMessage = "Unable to load cached candidate catalog.",
                warningPrefix = "Cached candidate catalog could not be loaded",
                defaultValue = null,
            ) { repository.cachedCatalog() }
        return StartupSnapshot(
            status = detected.copy(cliVersion = version.value),
            candidates = candidates,
            cachedCatalog = cachedCatalog,
            protectedVersions = loadProtectedVersions(),
            integrityChecks = loadIntegrityChecks(),
            versionWarning = version.warning,
        )
    }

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

    /**
     * Atomically decides how a navigation loads the catalog and marks the load busy before any repository call.
     *
     * A metadata refresh mutates local SDKMAN candidate metadata outside [OperationCoordinator] ownership, so it is
     * requested only while no reviewed operation is live, under review, or being submitted. Otherwise a non-empty
     * catalog is kept as is, and an empty one is read without a refresh and stays marked cached, so the next idle
     * navigation performs the deferred refresh.
     */
    private fun claimCatalogLoad(generation: Long): CatalogLoadClaim? =
        state.tryUpdateReady(default = null) { current ->
            if (!catalogReadSlot.isCurrent(generation)) {
                return@tryUpdateReady current to null
            }
            val mayRefreshMetadata = current.allowsCatalogMetadataRefresh()
            when {
                current.catalog.isNotEmpty() && !current.catalogIsCached -> {
                    current.copy(isCatalogLoading = false) to null
                }

                !mayRefreshMetadata && current.catalog.isNotEmpty() -> {
                    current.copy(
                        isCatalogLoading = false,
                        lastOutcome = "Showing cached candidate metadata until the running task finishes.",
                    ) to null
                }

                else -> {
                    current.copy(isCatalogLoading = true) to
                        CatalogLoadClaim(snapshot = current, refreshMetadata = mayRefreshMetadata)
                }
            }
        }

    private fun ZephyrUiState.Ready.allowsCatalogMetadataRefresh(): Boolean =
        currentOperationState().liveOperationIds.isEmpty() &&
            liveOperationIds.isEmpty() &&
            pendingTransaction == null &&
            !transactionPreviewLoading &&
            viewModelBusyTokens.isEmpty()

    /** [onRefused] runs when another operation owns the mutex or keeps the UI busy; omit it to stay first-wins and silent. */
    private fun <T> runBusyRefresh(
        failurePrefix: String,
        dismissPendingReview: Boolean = false,
        load: suspend () -> T,
        onSuccess: (T) -> Unit,
        onRefused: (() -> Unit)? = null,
    ) {
        launchOperation(onRefused) { onAfterUnlock ->
            val token =
                beginRefresh(dismissPendingReview) ?: run {
                    onRefused?.invoke()
                    return@launchOperation
                }
            onAfterUnlock { releaseBusyToken(token) }
            runCatchingCancellable { load() }
                .onSuccess { result -> onSuccess(result) }
                .onFailure { failure ->
                    onFail(
                        "$failurePrefix: ${failureDetail(failure)}",
                        failure,
                        { true },
                    )
                }
        }
    }

    private fun <Payload, Result> runExport(spec: ExportSpec<Payload, Result>) {
        if (!workScope.isActive) return
        val payload = state.tryUpdateReady(default = null, transform = spec.claim) ?: return
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingCancellable {
                        spec.export(payload)
                    }.onSuccess { result ->
                        state.updateReady { ready ->
                            spec.clearBusy(ready).copy(lastOutcome = spec.successOutcome(result))
                        }
                    }.onFailure { failure ->
                        ZephyrLogger.warn(spec.failureLogMessage, failure)
                        state.updateReady { ready ->
                            spec.clearBusy(ready).withErrorMessage("${spec.failurePrefix}: ${failureDetail(failure)}")
                        }
                    }
                } finally {
                    state.updateReady(spec.clearBusy)
                }
            }
        job.invokeOnCompletion { state.updateReady(spec.clearBusy) }
        job.start()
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
                        state.updateReady {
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
            state.updateReady { it.copy(readRetryStatus = null) }
        }
    }
}

private data class ExportSpec<Payload, Result>(
    val claim: (ZephyrUiState.Ready) -> Pair<ZephyrUiState.Ready, Payload?>,
    val clearBusy: (ZephyrUiState.Ready) -> ZephyrUiState.Ready,
    val failureLogMessage: String,
    val failurePrefix: String,
    val export: suspend (Payload) -> Result,
    val successOutcome: (Result) -> String,
)

private data class CatalogLoadClaim(
    val snapshot: ZephyrUiState.Ready,
    val refreshMetadata: Boolean,
)
