package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.currentEpochMillis
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.reconcileLocalOnlyObservations
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Application-lifetime policy, independent of recomposition and route lifetime. */
class AppPolicyCoordinator(
    states: StateFlow<ZephyrUiState>,
    private val settings: AppSettingsStore,
    private val notifications: DesktopNotificationService,
    refreshMetadataIfIdle: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = ::currentEpochMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    init {
        launchMetadataRefreshPolicy(refreshMetadataIfIdle)
        launchOperationCompletionPolicy(states)
        launchLocalOnlyObservationPolicy(states)
        launchUpdateNotificationPolicy(states)
    }

    private fun launchMetadataRefreshPolicy(refreshMetadataIfIdle: () -> Unit) {
        scope.launch {
            settings.state.map { it.metadataRefreshSchedule }.distinctUntilChanged().collectLatest { schedule ->
                val interval = schedule.intervalMillis ?: return@collectLatest
                // This is the user's opt-in schedule, not lifecycle/status polling.
                while (true) {
                    delay(interval)
                    try {
                        refreshMetadataIfIdle()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ZephyrLogger.warn("Scheduled metadata refresh failed.", failure)
                    }
                }
            }
        }
    }

    private fun launchOperationCompletionPolicy(states: StateFlow<ZephyrUiState>) {
        scope.launch {
            val tracker = OperationCompletionTracker()
            states
                .map { (it as? ZephyrUiState.Ready)?.operationJournal }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { journal ->
                    val completed = tracker.observe(journal)
                    if (completed.isEmpty()) return@collect
                    settings.saveStatus.first { it !is SettingsSaveStatus.Loading }
                    for (entry in completed) {
                        operationNotification(settings.state.value.operationNotificationPolicy, entry)?.let {
                            show(it.title, it.message)
                        }
                    }
                }
        }
    }

    private fun launchLocalOnlyObservationPolicy(states: StateFlow<ZephyrUiState>) {
        scope.launch {
            settings.saveStatus.first { status ->
                status !is SettingsSaveStatus.Loading &&
                    !(status is SettingsSaveStatus.Failed && status.reason == SettingsFailureReason.Load)
            }
            combine(
                states
                    .map { (it as? ZephyrUiState.Ready)?.localOnlyScanProgress?.trustedFindings.orEmpty() }
                    .distinctUntilChanged(),
                settings.state.map { it.cleanupGracePeriod }.distinctUntilChanged(),
            ) { findings, gracePeriod -> findings to gracePeriod }.collect { (findings, gracePeriod) ->
                if (gracePeriod == CleanupGracePeriod.Off) {
                    if (settings.state.value.localOnlyObservations
                            .isEmpty()
                    ) {
                        return@collect
                    }
                    settings.update { it.reconcileLocalOnlyObservations(emptySet(), 0L, emptySet()) }
                    return@collect
                }
                val validFindings = findings.filter { isValidSdkmanCandidateName(it.name) }
                val verified = validFindings.mapTo(linkedSetOf(), Candidate::name)
                if (verified.isEmpty()) return@collect
                val targets =
                    validFindings
                        .flatMap { candidate ->
                            candidate.localOnlyVersions
                                .filter(::isValidSdkmanVersion)
                                .map { ProtectedVersion(candidate.name, it) }
                        }.toSet()
                val observedAt =
                    try {
                        clock().coerceAtLeast(0L)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ZephyrLogger.warn("Unable to read wall clock for local-only observation reconciliation.", failure)
                        return@collect
                    }
                settings.update { it.reconcileLocalOnlyObservations(targets, observedAt, verified) }
            }
        }
    }

    private fun launchUpdateNotificationPolicy(states: StateFlow<ZephyrUiState>) {
        scope.launch {
            val tracker = UpdateNotificationTracker()
            combine(
                states
                    .map { state ->
                        (state as? ZephyrUiState.Ready)?.let {
                            UpdateEvidence(
                                candidates = it.candidates,
                                catalog = it.catalog,
                                loading = it.isCatalogLoading,
                                catalogIsCached = it.catalogIsCached,
                                catalogRefreshGeneration = it.catalogRefreshGeneration,
                            )
                        }
                    }.distinctUntilChanged(),
                settings.state.map { it.updateNotificationPolicy }.distinctUntilChanged(),
            ) { evidence, policy -> evidence to policy }.collect { (evidence, policy) ->
                tracker.observe(evidence, policy)?.let { notification ->
                    show(notification.title, notification.message)
                }
            }
        }
    }

    private suspend fun show(
        title: String,
        message: String,
    ) {
        try {
            notifications.showAsync(title, message)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("Unable to deliver desktop notification.", exception)
        }
    }

    fun close() {
        scope.cancel()
    }

    suspend fun closeAndJoin(timeoutMillis: Long = 5_000L): Boolean {
        close()
        val root = scope.coroutineContext[Job]
        if (root == null || root.isCompleted) return true
        if (timeoutMillis <= 0L) return false
        return withTimeoutOrNull(timeoutMillis) {
            root.join()
            true
        } ?: false
    }
}
