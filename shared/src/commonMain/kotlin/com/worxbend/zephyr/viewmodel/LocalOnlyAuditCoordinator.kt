package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.LocalOnlyAudit
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.withInstalledCandidates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal sealed interface LocalOnlyAuditMode {
    data object Full : LocalOnlyAuditMode

    data object RetryFailedReads : LocalOnlyAuditMode
}

internal class LocalOnlyAuditCoordinator(
    private val repository: SdkmanRepository,
    private val state: MutableStateFlow<ZephyrUiState>,
    private val workScope: CoroutineScope,
    private val operationMutex: Mutex,
    private val nextBusyToken: () -> Long,
    private val currentOperationState: () -> OperationCoordinatorState,
    private val checkOnline: suspend (auditGeneration: Long?) -> Boolean,
    private val onCancelStorageReadUpTo: (Long) -> Unit,
    private val onFail: (message: String, cause: Throwable?, shouldPublish: (ZephyrUiState.Ready) -> Boolean) -> Unit,
    concurrencyLimit: Int = LocalOnlyAudit.DEFAULT_CONCURRENCY_LIMIT,
) {
    private val localOnlyAudit = LocalOnlyAudit(concurrencyLimit)
    private val localOnlyBaseline = MutableStateFlow<LocalOnlyAuditBaseline?>(null)
    private val activeLocalOnlyScanToken = MutableStateFlow(LocalOnlyScanLease())
    private val localOnlyAuditSlot = GenerationJobSlot()

    val currentGeneration: Long
        get() = localOnlyAuditSlot.currentGeneration

    fun scanLocalOnly() {
        scanLocalOnly(LocalOnlyAuditMode.Full)
    }

    fun retryFailedLocalOnlyReads() {
        scanLocalOnly(LocalOnlyAuditMode.RetryFailedReads)
    }

    fun clearBaseline() {
        localOnlyBaseline.value = null
    }

    fun cancelAll() {
        val cancelledAuditGeneration = localOnlyAuditSlot.cancel()
        cancelLocalOnlyScanLeaseUpTo(cancelledAuditGeneration)
        localOnlyBaseline.value = null
    }

    fun cancelUpTo(generation: Long) {
        localOnlyAuditSlot.cancelUpTo(generation)
        cancelLocalOnlyScanLeaseUpTo(generation)
        localOnlyBaseline.value = null
    }

    private fun scanLocalOnly(mode: LocalOnlyAuditMode) {
        if (!workScope.isActive) return
        val ready = tryClaimAudit(mode) ?: return
        val generation = ready.localOnlyAuditGeneration
        val scanToken = nextBusyToken()
        if (!claimLocalOnlyScanLease(generation, scanToken)) {
            state.updateReady { currentReady ->
                if (currentReady.localOnlyAuditGeneration == generation && currentReady.localOnlyScanInProgress) {
                    currentReady.copy(localOnlyScanInProgress = false)
                } else {
                    currentReady
                }
            }
            return
        }
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                executeAudit(mode, ready, generation, scanToken)
            }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearScanBusy(generation, scanToken)
            }
        }
        if (localOnlyAuditSlot.installForGeneration(generation, job)) {
            job.start()
        }
    }

    private fun tryClaimAudit(mode: LocalOnlyAuditMode): ZephyrUiState.Ready? =
        state.tryUpdateReady(default = null) { current ->
            val canAdmitMode =
                when (mode) {
                    LocalOnlyAuditMode.Full -> true
                    LocalOnlyAuditMode.RetryFailedReads -> !current.localOnlyScanProgress?.failures.isNullOrEmpty()
                }
            when {
                current.pendingTransaction != null || current.transactionPreviewLoading -> {
                    current.withErrorMessage(
                        "Finish or dismiss the pending transaction review before starting an audit.",
                    ) to null
                }

                !canAdmitMode -> {
                    current to null
                }

                current.hasActiveOrLiveOperation(currentOperationState().liveOperationIds) -> {
                    current to null
                }

                else -> {
                    current.copy(localOnlyScanInProgress = true) to current
                }
            }
        }

    private suspend fun executeAudit(
        mode: LocalOnlyAuditMode,
        ready: ZephyrUiState.Ready,
        generation: Long,
        scanToken: Long,
    ) {
        if (!operationMutex.tryLock()) {
            clearScanBusy(generation, scanToken)
            return
        }
        try {
            try {
                val stillCurrent =
                    state.tryUpdateReady(default = false) { current ->
                        if (current.localOnlyAuditGeneration == generation) {
                            current.withClearedError(ledgerFailure = currentOperationState().ledgerFailure) to true
                        } else {
                            current to false
                        }
                    }
                if (!stillCurrent) return
                if (!checkOnline(generation)) {
                    onFail(
                        "Local-only scanning requires the SDKMAN service, but Zephyr is offline.",
                        null,
                        { it.localOnlyAuditGeneration == generation },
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
                        publishAuditProgress(generation, scanToken, plan.baseline, progress)
                    }
                }.onFailure { failure ->
                    onFail(
                        "Local-only scan failed: ${failureDetail(failure)}",
                        failure,
                        { it.localOnlyAuditGeneration == generation },
                    )
                }
            } finally {
                operationMutex.unlock()
            }
        } finally {
            clearScanBusy(generation, scanToken)
        }
    }

    private fun publishAuditProgress(
        generation: Long,
        scanToken: Long,
        baseline: List<Candidate>,
        progress: LocalOnlyScanProgress,
    ) {
        val findings =
            progress.candidates
                .mapNotNull { item -> item.finding?.let { item.candidate to it } }
                .toMap()
        val audited = baseline.map { candidate -> findings[candidate.name] ?: candidate }
        val invalidatedStorageGeneration =
            state.tryUpdateReady<Long?>(default = null) { ready ->
                if (
                    ready.localOnlyAuditGeneration != generation ||
                    activeLocalOnlyScanToken.value != LocalOnlyScanLease(generation, scanToken)
                ) {
                    ready to null
                } else {
                    val invalidated = ready.invalidateStorageInventory()
                    invalidated.copy(
                        candidates = audited,
                        catalog = invalidated.catalog.withInstalledCandidates(audited),
                        localOnlyScanInProgress = true,
                        localOnlyScanProgress = progress,
                        selectedCandidate =
                            invalidated.selectedCandidate?.let { selected ->
                                audited.firstOrNull { candidate -> candidate.name == selected.name } ?: selected
                            },
                        lastOutcome =
                            if (!progress.running) {
                                "Audited ${progress.completed} of ${progress.total} installed candidates; " +
                                    "${progress.failures.size} read(s) failed."
                            } else {
                                invalidated.lastOutcome
                            },
                    ) to invalidated.storageInventoryGeneration
                }
            }
        if (invalidatedStorageGeneration != null) {
            onCancelStorageReadUpTo(invalidatedStorageGeneration)
        }
    }

    private fun claimLocalOnlyScanLease(
        generation: Long,
        scanToken: Long,
    ): Boolean {
        while (true) {
            val current = activeLocalOnlyScanToken.value
            if (generation < current.generation) return false
            if (generation == current.generation && current.token != null) return false
            if (activeLocalOnlyScanToken.compareAndSet(current, LocalOnlyScanLease(generation, scanToken))) return true
        }
    }

    private fun cancelLocalOnlyScanLeaseUpTo(generation: Long) {
        activeLocalOnlyScanToken.update { current ->
            if (current.generation <= generation) {
                LocalOnlyScanLease(generation = generation, token = null)
            } else {
                current
            }
        }
    }

    private fun clearScanBusy(
        generation: Long,
        scanToken: Long,
    ) {
        if (
            !activeLocalOnlyScanToken.compareAndSet(
                LocalOnlyScanLease(generation, scanToken),
                LocalOnlyScanLease(generation, null),
            )
        ) {
            return
        }
        state.updateReady { currentReady ->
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

    private fun isCurrentLocalOnlyAudit(generation: Long): Boolean =
        (state.value as? ZephyrUiState.Ready)?.localOnlyAuditGeneration == generation
}

private data class LocalOnlyScanLease(
    val generation: Long = 0L,
    val token: Long? = null,
)

private data class LocalOnlyAuditPlan(
    val snapshot: List<Candidate>,
    val baseline: List<Candidate>,
    val targets: Set<String>,
    val initialProgress: LocalOnlyScanProgress?,
)

private data class LocalOnlyAuditBaseline(
    val generation: Long,
    val installedSnapshot: List<Candidate>,
    val displayBaseline: List<Candidate>,
)
