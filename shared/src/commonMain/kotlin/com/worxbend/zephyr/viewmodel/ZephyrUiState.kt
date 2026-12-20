package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.application.operation.SDKMAN_UPDATED_OUTCOME
import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.BatchInstallProgress
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.BatchUninstallProgress
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateMetadataStatus
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.JournalExportResult
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.ReadRetryStatus
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.SnapshotRestoreProgress
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.SupportBundleExportResult
import com.worxbend.zephyr.domain.cleanupEligibility
import com.worxbend.zephyr.domain.hasIndeterminateSteps
import com.worxbend.zephyr.domain.withInstalledCandidates
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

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
        val operationLedgerRetryAvailable: Boolean = false,
        val catalogRefreshGeneration: Long = 0L,
    ) : ZephyrUiState
}

internal data class LoadResult<T>(
    val value: T,
    val warning: String? = null,
)

internal data class StartupSnapshot(
    val status: SdkmanStatus,
    val candidates: LoadResult<List<Candidate>>,
    val cachedCatalog: LoadResult<CandidateMetadataCache?>,
    val protectedVersions: LoadResult<Set<ProtectedVersion>>,
    val integrityChecks: LoadResult<List<IntegrityCheck>>,
    val versionWarning: String?,
)

internal fun buildHydratedReadyState(
    snapshot: StartupSnapshot,
    route: ZephyrRoute,
    operationState: OperationCoordinatorState,
    activityEvents: LoadResult<List<ActivityEvent>>,
    localOnlyAuditGeneration: Long,
    storageInventoryGeneration: Long,
    transactionPreviewGeneration: Long,
    fallbackError: String?,
    pendingCompletedEntry: OperationJournalEntry? = null,
    viewModelBusyTokens: Set<Long> = emptySet(),
): ZephyrUiState.Ready {
    val operationJournal = operationState.entries
    val ledgerFailure = operationState.ledgerFailure
    val startupError =
        listOfNotNull(
            fallbackError?.takeIf(String::isNotBlank),
            snapshot.versionWarning,
            snapshot.candidates.warning,
            snapshot.cachedCatalog.warning,
            snapshot.protectedVersions.warning,
            snapshot.integrityChecks.warning,
            activityEvents.warning,
        ).takeIf { it.isNotEmpty() }?.joinToString(" ")
    val combinedError =
        listOfNotNull(
            ledgerFailure?.takeIf(String::isNotBlank),
            startupError,
        ).takeIf { it.isNotEmpty() }?.joinToString(" ")
    val catalogCache = snapshot.cachedCatalog.value
    val ready =
        ZephyrUiState.Ready(
            sdkmanStatus = snapshot.status,
            route = route,
            previousRoute = null,
            candidates = snapshot.candidates.value,
            catalog = catalogCache?.items.orEmpty().withInstalledCandidates(snapshot.candidates.value),
            catalogCachedAtEpochMillis = catalogCache?.cachedAtEpochMillis,
            catalogIsCached = catalogCache != null,
            selectedCandidate = null,
            isRefreshing = operationState.liveOperationIds.isNotEmpty() || viewModelBusyTokens.isNotEmpty(),
            isCatalogLoading = false,
            localOnlyScanInProgress = false,
            errorMessage = combinedError,
            lastOutcome =
                if (fallbackError == null) {
                    "Loaded ${snapshot.candidates.value.size} installed SDKMAN package(s)."
                } else {
                    null
                },
            operationJournal = operationJournal,
            operationLedgerError = ledgerFailure,
            operationLedgerRetryAvailable = operationState.ledgerRetryAvailable,
            liveOperationIds = operationState.liveOperationIds,
            activityEvents = activityEvents.value,
            protectedVersions = snapshot.protectedVersions.value,
            integrityChecks = snapshot.integrityChecks.value,
            localOnlyAuditGeneration = localOnlyAuditGeneration,
            storageInventoryGeneration = storageInventoryGeneration,
            transactionPreviewGeneration = transactionPreviewGeneration,
            viewModelBusyTokens = viewModelBusyTokens,
        )
    val withPending =
        pendingCompletedEntry?.let { entry ->
            ready.withCompletedOperationReceipt(entry = entry, ledgerFailure = ledgerFailure)
        } ?: ready
    return operationJournal.firstOrNull()?.let(withPending::withBatchProgress) ?: withPending
}

internal sealed interface DetailLoadTrigger {
    data object Navigation : DetailLoadTrigger

    data object PairedNavigation : DetailLoadTrigger

    data class PostMutation(
        val operationError: String? = null,
    ) : DetailLoadTrigger
}

internal fun ZephyrRoute.displayedCandidate(): String? =
    when (this) {
        is ZephyrRoute.JdkDetail -> candidate

        is ZephyrRoute.SdkDetail -> candidate

        ZephyrRoute.BrowseJdks -> "java"

        ZephyrRoute.Overview,
        ZephyrRoute.InstalledJdk,
        ZephyrRoute.InstalledSdks,
        ZephyrRoute.BrowseSdks,
        ZephyrRoute.LocalOnly,
        ZephyrRoute.Storage,
        ZephyrRoute.UpdateCenter,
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
        -> null
    }

internal fun ZephyrUiState.Ready.displaysCandidate(candidate: String): Boolean = route.displayedCandidate() == candidate

/**
 * Sets or clears [ZephyrUiState.Ready.errorMessage] while preserving an active
 * [ZephyrUiState.Ready.operationLedgerError] unless [preserveLedgerError] is explicitly `false`.
 */
internal fun ZephyrUiState.Ready.withErrorMessage(
    message: String?,
    ledgerFailure: String? = operationLedgerError,
    preserveLedgerError: Boolean = true,
): ZephyrUiState.Ready {
    val activeLedgerError = if (preserveLedgerError) ledgerFailure ?: operationLedgerError else null
    return copy(errorMessage = activeLedgerError ?: message)
}

internal fun ZephyrUiState.Ready.withClearedError(ledgerFailure: String? = operationLedgerError): ZephyrUiState.Ready =
    withErrorMessage(message = null, ledgerFailure = ledgerFailure, preserveLedgerError = true)

internal fun ZephyrUiState.Ready.hasActiveOrLiveOperation(coordinatorLiveOperationIds: Set<Long> = emptySet()): Boolean =
    liveOperationIds.isNotEmpty() ||
        coordinatorLiveOperationIds.isNotEmpty() ||
        isRefreshing ||
        isCatalogLoading ||
        localOnlyScanInProgress ||
        storageScanInProgress ||
        detailLoadingCandidate != null ||
        journalExportInProgress ||
        diagnosticsExportInProgress ||
        transactionPreviewLoading

internal fun ZephyrUiState.Ready.withDerivedRefreshing(
    busyTokens: Set<Long> = viewModelBusyTokens,
    liveOperationIds: Set<Long> = this.liveOperationIds,
): ZephyrUiState.Ready =
    copy(
        viewModelBusyTokens = busyTokens,
        isRefreshing = busyTokens.isNotEmpty() || liveOperationIds.isNotEmpty(),
    )

internal fun ZephyrUiState.Ready.withSyncedCandidates(candidates: List<Candidate>): ZephyrUiState.Ready =
    copy(
        candidates = candidates,
        catalog = catalog.withInstalledCandidates(candidates),
        selectedCandidate = selectedCandidate?.let { selected -> candidates.firstOrNull { it.name == selected.name } },
    )

internal fun ZephyrUiState.Ready.invalidateStorageInventory(): ZephyrUiState.Ready =
    copy(
        storageInventory = null,
        storageScanInProgress = false,
        storageInventoryGeneration = storageInventoryGeneration + 1L,
    )

internal fun ZephyrUiState.Ready.invalidateLocalOnlyAudit(): ZephyrUiState.Ready =
    copy(
        localOnlyScanInProgress = false,
        localOnlyScanProgress = null,
        localOnlyAuditGeneration = localOnlyAuditGeneration + 1L,
    )

internal fun ZephyrUiState.Ready.clearDetailLoading(candidate: String): ZephyrUiState.Ready =
    if (detailLoadingCandidate == candidate) copy(detailLoadingCandidate = null) else this

internal fun ConnectivityStatus.restoreNonChecking(): ConnectivityStatus =
    if (state == ConnectivityState.Checking) {
        diagnostic?.let(ConnectivityStatus::from) ?: ConnectivityStatus(ConnectivityState.Unknown)
    } else {
        this
    }

internal fun ZephyrUiState.Ready.isEligibleLocalOnlyCleanup(transaction: SdkmanTransaction.CleanLocalOnly): Boolean {
    val eligible = trustedCleanupVersions(transaction.candidate)
    return transaction.versions.isNotEmpty() && transaction.versions.all { it in eligible }
}

internal fun ZephyrUiState.Ready.trustedCleanupVersions(candidate: String): Set<String> {
    val completed =
        localOnlyScanProgress
            ?.candidates
            ?.firstOrNull {
                it.candidate == candidate && it.status == LocalOnlyCandidateScanStatus.Completed
            }?.finding ?: return emptySet()
    return cleanupEligibility(completed, protectedVersions, evidenceTrusted = true).eligibleVersions.toSet()
}

internal fun ZephyrUiState.Ready.withOperationReceiptStatus(entry: OperationJournalEntry): ZephyrUiState.Ready =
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
                                    SdkmanSelfUpdateStatus.Failed(
                                        message = entry.outcome.orEmpty(),
                                        indeterminate =
                                            entry.status == OperationStatus.Indeterminate ||
                                                entry.hasIndeterminateSteps(),
                                    )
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

internal fun ZephyrUiState.Ready.withCompletedOperationReceipt(
    entry: OperationJournalEntry,
    ledgerFailure: String? = operationLedgerError,
): ZephyrUiState.Ready {
    val activeLedgerFailure = (ledgerFailure ?: operationLedgerError)?.takeIf(String::isNotBlank)
    val existingWithoutLedger =
        when {
            errorMessage.isNullOrBlank() -> {
                null
            }

            activeLedgerFailure != null && errorMessage == activeLedgerFailure -> {
                null
            }

            activeLedgerFailure != null && errorMessage.startsWith("$activeLedgerFailure ") -> {
                errorMessage.removePrefix("$activeLedgerFailure ").takeIf(String::isNotBlank)
            }

            else -> {
                errorMessage.takeIf(String::isNotBlank)
            }
        }
    val entryError = operationErrorMessage(entry)?.takeIf(String::isNotBlank)
    val mergedError =
        listOfNotNull(
            activeLedgerFailure,
            existingWithoutLedger,
            entryError?.takeUnless {
                containsErrorSegment(activeLedgerFailure, it) ||
                    containsErrorSegment(existingWithoutLedger, it)
            },
        ).takeIf { it.isNotEmpty() }?.joinToString(" ")
    return withOperationReceiptStatus(entry)
        .withBatchProgress(entry)
        .copy(
            lastOutcome = entry.outcome.orEmpty(),
            errorMessage = mergedError,
        )
}

private fun containsErrorSegment(
    existing: String?,
    segment: String,
): Boolean {
    if (existing.isNullOrBlank()) return false
    return existing == segment ||
        existing.startsWith("$segment ") ||
        existing.endsWith(" $segment") ||
        existing.contains(" $segment ")
}

internal class GenerationLease {
    private data class LeaseState(
        val generation: Long = 0L,
        val token: Long? = null,
    )

    private val state = MutableStateFlow(LeaseState())
    private val nextToken = MutableStateFlow(1L)

    fun claim(
        generation: Long,
        token: Long = nextToken.getAndUpdate { it + 1L },
    ): Long? {
        while (true) {
            val current = state.value
            if (generation < current.generation) return null
            if (generation == current.generation && current.token != null) return null
            if (state.compareAndSet(current, LeaseState(generation, token))) return token
        }
    }

    fun isActive(
        generation: Long,
        token: Long,
    ): Boolean = state.value == LeaseState(generation, token)

    fun isIdleAt(generation: Long): Boolean = state.value == LeaseState(generation, null)

    fun release(
        generation: Long,
        token: Long,
    ): Boolean = state.compareAndSet(LeaseState(generation, token), LeaseState(generation, null))

    fun cancelUpTo(generation: Long) {
        state.update { current ->
            if (current.generation <= generation) {
                LeaseState(generation = generation, token = null)
            } else {
                current
            }
        }
    }
}

internal fun ZephyrUiState.Ready.withBatchProgress(entry: OperationJournalEntry): ZephyrUiState.Ready {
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

internal fun ZephyrUiState.Ready.toDiagnosticsSnapshot(generatedAtEpochMillis: Long): DiagnosticsSnapshot =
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

internal val OperationCoordinatorState.ledgerRetryAvailable: Boolean
    get() = ledgerReadable && ledgerFailure != null

internal fun resolveOperationErrorMessage(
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

internal fun operationErrorMessage(entry: OperationJournalEntry): String? {
    if (entry.status == OperationStatus.Succeeded) return null
    val detail = entry.outcome?.takeIf(String::isNotBlank)
    if (entry.transaction == SdkmanTransaction.SelfUpdate) {
        return when (entry.status) {
            OperationStatus.Succeeded -> {
                null
            }

            OperationStatus.Failed -> {
                if (detail != null) {
                    "SDKMAN home verification and metadata refresh failed: $detail"
                } else {
                    "SDKMAN home verification and metadata refresh failed."
                }
            }

            OperationStatus.Interrupted -> {
                if (detail != null) {
                    "SDKMAN home verification and metadata refresh was interrupted: $detail"
                } else {
                    "SDKMAN home verification and metadata refresh was interrupted."
                }
            }

            OperationStatus.Indeterminate -> {
                if (detail != null) {
                    "SDKMAN home verification and metadata refresh outcome could not be verified: $detail"
                } else {
                    "SDKMAN home verification and metadata refresh outcome could not be verified."
                }
            }

            OperationStatus.Running -> {
                if (detail != null) {
                    "SDKMAN home verification and metadata refresh did not complete: $detail"
                } else {
                    "SDKMAN home verification and metadata refresh did not complete."
                }
            }
        }
    }
    val fallback =
        when (entry.status) {
            OperationStatus.Succeeded -> return null
            OperationStatus.Failed -> "Operation failed."
            OperationStatus.Interrupted -> "Operation was interrupted."
            OperationStatus.Indeterminate -> "Operation outcome could not be verified."
            OperationStatus.Running -> "Operation did not complete."
        }
    return detail ?: fallback
}

internal fun detailLoadErrorMessage(
    trigger: DetailLoadTrigger,
    detail: String? = null,
    offline: Boolean = false,
): String {
    val reason = if (offline) "Zephyr is offline" else requireNotNull(detail)
    return when (trigger) {
        is DetailLoadTrigger.PostMutation -> {
            val operationError = trigger.operationError?.takeIf(String::isNotBlank)
            if (operationError != null) {
                "$operationError (detail refresh failed: $reason)"
            } else {
                "Operation completed; detail refresh failed: $reason"
            }
        }

        DetailLoadTrigger.Navigation,
        DetailLoadTrigger.PairedNavigation,
        -> {
            if (offline) {
                "Version loading requires the SDKMAN service, but Zephyr is offline."
            } else {
                "Version load failed: $reason"
            }
        }
    }
}

internal fun postOperationRefreshWarning(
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

internal fun failureDetail(
    failure: Throwable,
    fallback: String = "unexpected error",
): String = failure.message?.takeIf(String::isNotBlank) ?: fallback

internal fun List<Candidate>.replaceCandidate(candidate: Candidate?): List<Candidate> {
    if (candidate == null) return this
    val index = indexOfFirst { it.name == candidate.name }
    return if (index < 0) this else toMutableList().also { it[index] = candidate }
}

internal fun OperationStepStatus.toBatchItemStatus(): BatchItemStatus =
    when (this) {
        OperationStepStatus.Pending -> BatchItemStatus.Pending
        OperationStepStatus.Running -> BatchItemStatus.Running
        OperationStepStatus.Succeeded -> BatchItemStatus.Succeeded
        OperationStepStatus.Skipped -> BatchItemStatus.Skipped
        OperationStepStatus.Failed -> BatchItemStatus.Failed
        OperationStepStatus.Interrupted -> BatchItemStatus.Interrupted
        OperationStepStatus.Indeterminate -> BatchItemStatus.Indeterminate
    }

internal fun MutableStateFlow<ZephyrUiState>.updateReady(transform: (ZephyrUiState.Ready) -> ZephyrUiState.Ready) {
    update { state ->
        if (state is ZephyrUiState.Ready) transform(state) else state
    }
}

internal inline fun <R> MutableStateFlow<ZephyrUiState>.tryUpdateReady(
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

internal suspend inline fun <T> runCatchingCancellable(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        Result.failure(exception)
    }

internal suspend inline fun <T> loadWithWarning(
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

internal object UnconfiguredJournalExporter : OperationJournalExporter {
    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult =
        error("Operation journal exporter is not configured.")
}

internal object UnconfiguredDiagnosticsExporter : DiagnosticsExporter {
    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult = error("Diagnostics exporter is not configured.")
}
