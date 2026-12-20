package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanProgress
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.LocalOnlyObservation
import com.worxbend.zephyr.settings.MetadataRefreshSchedule
import com.worxbend.zephyr.settings.OperationNotificationPolicy
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.UpdateNotificationPolicy
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppPolicyCoordinatorTest {
    private fun ready(
        journal: List<OperationJournalEntry> = emptyList(),
        scan: LocalOnlyScanProgress? = null,
        candidates: List<Candidate> = emptyList(),
        catalog: List<CandidateCatalogItem> = emptyList(),
        isCatalogLoading: Boolean = false,
        catalogIsCached: Boolean = false,
        catalogRefreshGeneration: Long = 0L,
    ) = ZephyrUiState.Ready(
        sdkmanStatus = SdkmanStatus(true, "fixture"),
        route = ZephyrRoute.Overview,
        previousRoute = null,
        candidates = candidates,
        catalog = catalog,
        catalogIsCached = catalogIsCached,
        selectedCandidate = null,
        isRefreshing = false,
        isCatalogLoading = isCatalogLoading,
        localOnlyScanInProgress = false,
        errorMessage = null,
        lastOutcome = null,
        operationJournal = journal,
        localOnlyScanProgress = scan,
        catalogRefreshGeneration = catalogRefreshGeneration,
    )

    private fun entry(id: Long) =
        OperationJournalEntry(
            id,
            SdkmanTransaction.Install("gradle", "8.0"),
            1L,
            2L,
            OperationStatus.Succeeded,
            "fixture",
        )

    @Test
    fun policyTogglesNeverReplayHydratedOrAlreadyObservedCompletions() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready(listOf(entry(1))))
            val notifications = mutableListOf<String>()
            val service =
                object : DesktopNotificationService {
                    override fun show(
                        title: String,
                        message: String,
                    ): Boolean {
                        notifications += title
                        return true
                    }
                }
            val coordinator = AppPolicyCoordinator(states, settings, service, {}, dispatcher) { 100L }
            try {
                runCurrent()
                assertTrue(notifications.isEmpty())
                settings.update { it.copy(operationNotificationPolicy = OperationNotificationPolicy.Off) }
                runCurrent()
                states.value = ready(listOf(entry(2), entry(1)))
                runCurrent()
                settings.update { it.copy(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions) }
                runCurrent()
                assertTrue(notifications.isEmpty())
                states.value = ready(listOf(entry(3), entry(2), entry(1)))
                runCurrent()
                assertEquals(1, notifications.size)
            } finally {
                coordinator.close()
                settings.close()
            }
        }

    @Test
    fun blockedSettingsHydrationNeverErasesPersistedObservationHistory() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val initial =
                AppSettings(
                    cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                    localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1L)),
                )
            val saved = mutableListOf<AppSettings>()
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings {
                            gate.await()
                            return initial
                        }

                        override suspend fun save(settings: AppSettings) {
                            saved += settings
                        }
                    },
                    dispatcher,
                )
            val coordinator =
                AppPolicyCoordinator(
                    MutableStateFlow<ZephyrUiState>(ready()),
                    settings,
                    object : DesktopNotificationService {
                        override fun show(
                            title: String,
                            message: String,
                        ) = true
                    },
                    {},
                    dispatcher,
                ) { 100L }
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(initial.localOnlyObservations, settings.state.value.localOnlyObservations)
            assertTrue(saved.all { it.localOnlyObservations == initial.localOnlyObservations })
            assertTrue(coordinator.closeAndJoin())
            settings.close()
            runCurrent()
        }

    @Test
    fun policyShutdownStopsFutureCompletionNotifications() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            var shown = 0
            val coordinator =
                AppPolicyCoordinator(
                    states,
                    settings,
                    object : DesktopNotificationService {
                        override fun show(
                            title: String,
                            message: String,
                        ): Boolean {
                            shown++
                            return true
                        }
                    },
                    {},
                    dispatcher,
                )
            runCurrent()
            assertTrue(coordinator.closeAndJoin())
            states.value = ready(listOf(entry(1)))
            runCurrent()
            assertEquals(0, shown)
            settings.close()
            runCurrent()
        }

    @Test
    fun partialAuditPreservesUnauditedHistoryAndVerifiedResolutionRemovesOnlyItsCandidate() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val initial =
                AppSettings(
                    cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                    localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1L), LocalOnlyObservation("java", "17-tem", 1L)),
                )
            val settings = AppSettingsStore(MemorySettings(initial), dispatcher)
            val states = MutableStateFlow<ZephyrUiState>(ready())
            val coordinator =
                AppPolicyCoordinator(
                    states,
                    settings,
                    object : DesktopNotificationService {
                        override fun show(
                            title: String,
                            message: String,
                        ) = true
                    },
                    {},
                    dispatcher,
                ) { 100L }
            try {
                runCurrent()
                assertEquals(initial.localOnlyObservations, settings.state.value.localOnlyObservations)
                val resolved =
                    Candidate(
                        "java",
                        "JDK",
                        kind = CandidateKind.Jdk,
                        installedVersions = emptyList(),
                        defaultVersion = null,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                states.value =
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(
                                    LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, resolved),
                                    LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Failed),
                                ),
                                false,
                            ),
                    )
                runCurrent()
                assertEquals(listOf(LocalOnlyObservation("gradle", "7.6", 1L)), settings.state.value.localOnlyObservations)
            } finally {
                coordinator.close()
                settings.close()
            }
        }

    @Test
    fun updateNotificationPolicyDeduplicatesAndRespectsLoadingResetForAllChecks() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(updateNotificationPolicy = UpdateNotificationPolicy.AllChecks)),
                    dispatcher,
                )
            val candidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                    defaultVersion = "8.14",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val catalog =
                listOf(
                    CandidateCatalogItem(
                        name = "gradle",
                        displayName = "Gradle",
                        stableVersion = "8.14",
                        description = null,
                        websiteUrl = "https://gradle.org",
                        kind = CandidateKind.Sdk,
                        isInstalled = true,
                    ),
                )
            val states = MutableStateFlow<ZephyrUiState>(ready(candidates = listOf(candidate), catalog = catalog))
            val notifications = mutableListOf<String>()
            val coordinator =
                AppPolicyCoordinator(
                    states,
                    settings,
                    object : DesktopNotificationService {
                        override fun show(
                            title: String,
                            message: String,
                        ): Boolean {
                            notifications += title
                            return true
                        }
                    },
                    {},
                    dispatcher,
                )
            try {
                runCurrent()
                assertEquals(listOf("Zephyr update check"), notifications)

                states.value = ready(candidates = listOf(candidate), catalog = catalog, isCatalogLoading = true)
                runCurrent()
                states.value = ready(candidates = listOf(candidate), catalog = catalog, isCatalogLoading = false)
                runCurrent()
                assertEquals(listOf("Zephyr update check", "Zephyr update check"), notifications)
            } finally {
                coordinator.close()
                settings.close()
            }
        }

    @Test
    fun notificationsUseMainSafeAsyncPortMethod() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            var syncCalls = 0
            val asyncTitles = mutableListOf<String>()
            val service =
                object : DesktopNotificationService {
                    override fun show(
                        title: String,
                        message: String,
                    ): Boolean {
                        syncCalls++
                        return true
                    }

                    override suspend fun showAsync(
                        title: String,
                        message: String,
                    ): Boolean {
                        asyncTitles += title
                        return true
                    }
                }
            val coordinator = AppPolicyCoordinator(states, settings, service, {}, dispatcher)
            try {
                runCurrent()
                states.value = ready(listOf(entry(1)))
                runCurrent()
                assertEquals(0, syncCalls)
                assertEquals(1, asyncTitles.size)
            } finally {
                coordinator.close()
                settings.close()
            }
        }

    @Test
    fun scheduledMetadataRefreshSurvivesThrowingRefreshCallback() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(metadataRefreshSchedule = MetadataRefreshSchedule.Hourly)),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            var refreshAttempts = 0
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {
                        refreshAttempts += 1
                        if (refreshAttempts == 1) {
                            throw IllegalStateException("transient refresh error")
                        }
                    },
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                val interval = requireNotNull(MetadataRefreshSchedule.Hourly.intervalMillis)
                advanceTimeBy(interval)
                runCurrent()
                assertEquals(1, refreshAttempts)

                advanceTimeBy(interval)
                runCurrent()
                assertEquals(2, refreshAttempts)
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun localOnlyObservationPolicyClampsNegativeClockAndFiltersInvalidIdentifiers() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(cleanupGracePeriod = CleanupGracePeriod.SevenDays)),
                    dispatcher,
                )
            val validCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", isInstalled = true, isDefault = false, isRemoteAvailable = false)),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 4,
                    localOnlyVersions = listOf("8.14", "../escape", "current", "   "),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val invalidCandidate =
                Candidate(
                    name = "../invalid",
                    displayName = "Invalid",
                    kind = CandidateKind.Sdk,
                    installedVersions = emptyList(),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("1.0"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val states =
                MutableStateFlow<ZephyrUiState>(
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(
                                    LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, validCandidate),
                                    LocalOnlyCandidateScanProgress("../invalid", LocalOnlyCandidateScanStatus.Completed, invalidCandidate),
                                ),
                                running = false,
                            ),
                    ),
                )
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                    clock = { -500L },
                )
            try {
                runCurrent()
                assertEquals(
                    listOf(LocalOnlyObservation("gradle", "8.14", 0L)),
                    settings.state.value.localOnlyObservations,
                )
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun operationCompletionPolicyAwaitsSettingsHydrationBeforeEvaluatingLiveCompletions() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)

            // 1. Live completion observed while settings are still loading notifies once AllCompletions hydrates.
            val enabledGate = CompletableDeferred<Unit>()
            val enabledSettings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings {
                            enabledGate.await()
                            return AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)
                        }

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            val enabledStates = MutableStateFlow<ZephyrUiState>(ready(listOf(entry(1))))
            val enabledNotifications = mutableListOf<String>()
            val enabledCoordinator =
                AppPolicyCoordinator(
                    states = enabledStates,
                    settings = enabledSettings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ): Boolean {
                                enabledNotifications += title
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                assertTrue(enabledNotifications.isEmpty())

                enabledStates.value = ready(listOf(entry(2), entry(1)))
                runCurrent()
                assertTrue(enabledNotifications.isEmpty())

                enabledGate.complete(Unit)
                runCurrent()
                assertEquals(1, enabledNotifications.size)
            } finally {
                assertTrue(enabledCoordinator.closeAndJoin())
                enabledSettings.close()
                runCurrent()
            }

            // 2. When hydrated policy is Off, the live completion is not notified and is never replayed after toggling on.
            val disabledGate = CompletableDeferred<Unit>()
            val disabledSettings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings {
                            disabledGate.await()
                            return AppSettings(operationNotificationPolicy = OperationNotificationPolicy.Off)
                        }

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            val disabledStates = MutableStateFlow<ZephyrUiState>(ready(listOf(entry(1))))
            val disabledNotifications = mutableListOf<String>()
            val disabledCoordinator =
                AppPolicyCoordinator(
                    states = disabledStates,
                    settings = disabledSettings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ): Boolean {
                                disabledNotifications += title
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                disabledStates.value = ready(listOf(entry(2), entry(1)))
                runCurrent()

                disabledGate.complete(Unit)
                runCurrent()
                assertTrue(disabledNotifications.isEmpty())

                disabledSettings.update { it.copy(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions) }
                runCurrent()
                assertTrue(disabledNotifications.isEmpty())

                disabledStates.value = ready(listOf(entry(3), entry(2), entry(1)))
                runCurrent()
                assertEquals(1, disabledNotifications.size)
            } finally {
                assertTrue(disabledCoordinator.closeAndJoin())
                disabledSettings.close()
                runCurrent()
            }
        }

    @Test
    fun localOnlyObservationPolicySkipsSpuriousStartupAndInvalidationUpdatesWhilePreservingOffClearing() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val loadGate = CompletableDeferred<Unit>()
            var failSaves = false
            var saveCalls = 0
            var clockCalls = 0
            val initial =
                AppSettings(
                    cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                    localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1L)),
                )
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings {
                            loadGate.await()
                            return initial
                        }

                        override suspend fun save(settings: AppSettings) {
                            saveCalls += 1
                            if (failSaves) error("disk unavailable")
                        }
                    },
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                    clock = {
                        clockCalls += 1
                        100L
                    },
                )
            try {
                // While settings are still loading, no update or clock read occurs.
                runCurrent()
                assertEquals(0, saveCalls)
                assertEquals(0, clockCalls)

                // Once loaded with empty scan findings and SevenDays grace period, still no spurious update.
                loadGate.complete(Unit)
                runCurrent()
                assertEquals(0, saveCalls)
                assertEquals(0, clockCalls)
                assertEquals(initial.localOnlyObservations, settings.state.value.localOnlyObservations)

                // Even when a prior settings save failed (dirty state), scan invalidation (empty findings) must not
                // issue a spurious settings.update or trigger an unintended save retry.
                failSaves = true
                settings.update { it.copy(showSdkmanHome = false) }
                runCurrent()
                assertEquals(1, saveCalls)

                val verifiedCandidate =
                    Candidate(
                        name = "java",
                        displayName = "JDK",
                        kind = CandidateKind.Jdk,
                        installedVersions = emptyList(),
                        defaultVersion = null,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                failSaves = false
                states.value =
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, verifiedCandidate)),
                                running = false,
                            ),
                    )
                runCurrent()
                assertEquals(2, saveCalls)
                assertEquals(1, clockCalls)

                // Invalidating scan back to empty while SevenDays is active must short-circuit without updating.
                failSaves = true
                settings.update { it.copy(showSdkmanHome = true) }
                runCurrent()
                assertEquals(3, saveCalls)

                states.value = ready(scan = null)
                runCurrent()
                assertEquals(3, saveCalls)
                assertEquals(1, clockCalls)

                // Transitioning SevenDays -> Off with empty findings MUST still clear persisted observations.
                failSaves = false
                settings.update { it.copy(cleanupGracePeriod = CleanupGracePeriod.Off) }
                runCurrent()
                assertTrue(
                    settings.state.value.localOnlyObservations
                        .isEmpty(),
                )
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun closeAndJoinRespectsNonPositiveTimeoutsForActiveAndCompletedCoordinators() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            val notifyStarted = CompletableDeferred<Unit>()
            val notifyGate = CompletableDeferred<Unit>()
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true

                            override suspend fun showAsync(
                                title: String,
                                message: String,
                            ): Boolean {
                                withContext(NonCancellable) {
                                    notifyStarted.complete(Unit)
                                    notifyGate.await()
                                }
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                states.value = ready(listOf(entry(1)))
                runCurrent()
                notifyStarted.await()

                // Active non-cancellable notification keeps root Job incomplete -> non-positive timeout returns false.
                assertFalse(coordinator.closeAndJoin(timeoutMillis = 0L))
                assertFalse(coordinator.closeAndJoin(timeoutMillis = -10L))

                notifyGate.complete(Unit)
                runCurrent()
                assertTrue(coordinator.closeAndJoin())

                // Already completed root Job returns true even for non-positive timeouts.
                assertTrue(coordinator.closeAndJoin(timeoutMillis = 0L))
                assertTrue(coordinator.closeAndJoin(timeoutMillis = -1L))
            } finally {
                notifyGate.complete(Unit)
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun localOnlyObservationPolicyOffShortCircuitsNonEmptyTrustedFindingsWithoutSaveOrClock() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var failSaves = false
            var saveCalls = 0
            var clockCalls = 0
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings =
                            AppSettings(
                                cleanupGracePeriod = CleanupGracePeriod.Off,
                                localOnlyObservations = emptyList(),
                            )

                        override suspend fun save(settings: AppSettings) {
                            saveCalls += 1
                            if (failSaves) error("disk full")
                        }
                    },
                    dispatcher,
                )
            val trustedCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", isInstalled = true, isDefault = false, isRemoteAvailable = false)),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("8.14"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val states =
                MutableStateFlow<ZephyrUiState>(
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, trustedCandidate)),
                                running = false,
                            ),
                    ),
                )
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                    clock = {
                        clockCalls += 1
                        100L
                    },
                )
            try {
                runCurrent()
                assertEquals(0, saveCalls)
                assertEquals(0, clockCalls)

                // Even after a prior settings save failure (dirty state), new trusted findings under Off must not
                // call clock() or issue settings.update (which would trigger an unintended save retry).
                failSaves = true
                settings.update { it.copy(showSdkmanHome = false) }
                runCurrent()
                assertEquals(1, saveCalls)

                val secondTrustedCandidate =
                    Candidate(
                        name = "java",
                        displayName = "JDK",
                        kind = CandidateKind.Jdk,
                        installedVersions =
                            listOf(CandidateVersion("21-tem", isInstalled = true, isDefault = false, isRemoteAvailable = false)),
                        defaultVersion = null,
                        hasLocalOnlyVersions = true,
                        localOnlyVersionCount = 1,
                        localOnlyVersions = listOf("21-tem"),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                states.value =
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(
                                    LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, trustedCandidate),
                                    LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, secondTrustedCandidate),
                                ),
                                running = false,
                            ),
                    )
                runCurrent()
                assertEquals(1, saveCalls)
                assertEquals(0, clockCalls)

                // Transitioning to SevenDays records observations using clock(), and transitioning back to Off
                // clears persisted observations without reading clock() again.
                failSaves = false
                settings.update { it.copy(cleanupGracePeriod = CleanupGracePeriod.SevenDays) }
                runCurrent()
                assertEquals(1, clockCalls)
                assertEquals(2, settings.state.value.localOnlyObservations.size)

                val clockBeforeOff = clockCalls
                settings.update { it.copy(cleanupGracePeriod = CleanupGracePeriod.Off) }
                runCurrent()
                assertEquals(clockBeforeOff, clockCalls)
                assertTrue(
                    settings.state.value.localOnlyObservations
                        .isEmpty(),
                )
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun desktopNotificationExceptionsAreIsolatedAndCancellationPropagates() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(
                        AppSettings(
                            operationNotificationPolicy = OperationNotificationPolicy.AllCompletions,
                            updateNotificationPolicy = UpdateNotificationPolicy.AllChecks,
                        ),
                    ),
                    dispatcher,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            val seenTitles = mutableListOf<String>()
            var opAttempts = 0
            val service =
                object : DesktopNotificationService {
                    override fun show(
                        title: String,
                        message: String,
                    ): Boolean {
                        seenTitles += title
                        if (title.contains("Zephyr update check")) {
                            return true
                        }
                        opAttempts += 1
                        when (opAttempts) {
                            1 -> throw IllegalStateException("notify-send failed")
                            2 -> return true
                            3 -> throw CancellationException("notification cancelled")
                            else -> return true
                        }
                    }
                }
            val coordinator = AppPolicyCoordinator(states, settings, service, {}, dispatcher)
            try {
                runCurrent()

                // 1. Throwing a regular Exception in show() is isolated; the collector keeps processing future events.
                states.value = ready(listOf(entry(1)))
                runCurrent()
                assertEquals(1, opAttempts)

                states.value = ready(listOf(entry(2), entry(1)))
                runCurrent()
                assertEquals(2, opAttempts)

                // 2. Throwing CancellationException in show() propagates and terminates the operation-completion collector,
                //    so subsequent completions do not call show() again while sibling policies stay alive.
                states.value = ready(listOf(entry(3), entry(2), entry(1)))
                runCurrent()
                assertEquals(3, opAttempts)

                states.value = ready(listOf(entry(4), entry(3), entry(2), entry(1)))
                runCurrent()
                assertEquals(3, opAttempts)

                val candidate =
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                        defaultVersion = "8.14",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    )
                val catalog =
                    listOf(
                        CandidateCatalogItem(
                            name = "gradle",
                            displayName = "Gradle",
                            stableVersion = "8.14",
                            description = null,
                            websiteUrl = "https://gradle.org",
                            kind = CandidateKind.Sdk,
                            isInstalled = true,
                        ),
                    )
                states.value =
                    ready(journal = listOf(entry(4), entry(3), entry(2), entry(1)), candidates = listOf(candidate), catalog = catalog)
                runCurrent()
                assertTrue(seenTitles.any { it.contains("Zephyr update check") })
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun localOnlyObservationPolicyAwaitsSuccessfulLoadAfterLoadFailureAndClearsOffObservations() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var failLoad = true
            var saveCalls = 0
            var persisted =
                AppSettings(
                    cleanupGracePeriod = CleanupGracePeriod.Off,
                    localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1L)),
                )
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings {
                            if (failLoad) error("settings unreadable")
                            return persisted
                        }

                        override suspend fun save(settings: AppSettings) {
                            saveCalls += 1
                            persisted = settings
                        }
                    },
                    dispatcher,
                )
            val coordinator =
                AppPolicyCoordinator(
                    states = MutableStateFlow<ZephyrUiState>(ready()),
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                val failedStatus = settings.saveStatus.value as SettingsSaveStatus.Failed
                assertEquals(SettingsFailureReason.Load, failedStatus.reason)
                assertEquals(0, saveCalls)

                failLoad = false
                settings.retry()
                runCurrent()

                assertTrue(
                    settings.state.value.localOnlyObservations
                        .isEmpty(),
                )
                assertTrue(persisted.localOnlyObservations.isEmpty())
                assertEquals(1, saveCalls)
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun localOnlyObservationPolicySurvivesThrowingClockAndProcessesSubsequentFindings() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var saveCalls = 0
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load(): AppSettings = AppSettings(cleanupGracePeriod = CleanupGracePeriod.SevenDays)

                        override suspend fun save(settings: AppSettings) {
                            saveCalls += 1
                        }
                    },
                    dispatcher,
                )
            val firstCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(CandidateVersion("8.14", isInstalled = true, isDefault = false, isRemoteAvailable = false)),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("8.14"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val secondCandidate =
                Candidate(
                    name = "java",
                    displayName = "JDK",
                    kind = CandidateKind.Jdk,
                    installedVersions =
                        listOf(CandidateVersion("21-tem", isInstalled = true, isDefault = false, isRemoteAvailable = false)),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("21-tem"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val states = MutableStateFlow<ZephyrUiState>(ready())
            var clockCalls = 0
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ) = true
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                    clock = {
                        clockCalls += 1
                        if (clockCalls == 1) {
                            throw IllegalStateException("wall clock unavailable")
                        }
                        500L
                    },
                )
            try {
                runCurrent()
                states.value =
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, firstCandidate)),
                                running = false,
                            ),
                    )
                runCurrent()
                assertEquals(1, clockCalls)
                assertEquals(0, saveCalls)
                assertTrue(
                    settings.state.value.localOnlyObservations
                        .isEmpty(),
                )

                states.value =
                    ready(
                        scan =
                            LocalOnlyScanProgress(
                                listOf(
                                    LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, firstCandidate),
                                    LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, secondCandidate),
                                ),
                                running = false,
                            ),
                    )
                runCurrent()
                assertEquals(2, clockCalls)
                assertEquals(1, saveCalls)
                assertEquals(
                    listOf(
                        LocalOnlyObservation("gradle", "8.14", 500L),
                        LocalOnlyObservation("java", "21-tem", 500L),
                    ),
                    settings.state.value.localOnlyObservations,
                )
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }

    @Test
    fun warmCachedStartupCatalogSkipsNotificationsWithoutPoisoningDeduplication() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val outdatedCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.10", true, true, true)),
                    defaultVersion = "8.10",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val currentCandidate =
                outdatedCandidate.copy(
                    installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                    defaultVersion = "8.14",
                )
            val catalog =
                listOf(
                    CandidateCatalogItem(
                        name = "gradle",
                        displayName = "Gradle",
                        stableVersion = "8.14",
                        description = null,
                        websiteUrl = "https://gradle.org",
                        kind = CandidateKind.Sdk,
                        isInstalled = true,
                    ),
                )

            // 1. UpdatesOnly: warm cached startup catalog does not notify and does not poison live update notification.
            val updatesSettings =
                AppSettingsStore(
                    MemorySettings(AppSettings(updateNotificationPolicy = UpdateNotificationPolicy.UpdatesOnly)),
                    dispatcher,
                )
            val updatesStates =
                MutableStateFlow<ZephyrUiState>(
                    ready(
                        candidates = listOf(outdatedCandidate),
                        catalog = catalog,
                        catalogIsCached = true,
                        catalogRefreshGeneration = 0L,
                    ),
                )
            val updatesNotifications = mutableListOf<String>()
            val updatesCoordinator =
                AppPolicyCoordinator(
                    states = updatesStates,
                    settings = updatesSettings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ): Boolean {
                                updatesNotifications += title
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                assertTrue(updatesNotifications.isEmpty())

                updatesStates.value =
                    ready(
                        candidates = listOf(outdatedCandidate),
                        catalog = catalog,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 1L,
                    )
                runCurrent()
                assertEquals(listOf("1 toolchain update available"), updatesNotifications)

                // Offline fallback emits cached catalog without resetting UpdatesOnly deduplication.
                updatesStates.value =
                    ready(
                        candidates = listOf(outdatedCandidate),
                        catalog = catalog,
                        catalogIsCached = true,
                        catalogRefreshGeneration = 1L,
                    )
                runCurrent()
                updatesStates.value =
                    ready(
                        candidates = listOf(outdatedCandidate),
                        catalog = catalog,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 2L,
                    )
                runCurrent()
                assertEquals(listOf("1 toolchain update available"), updatesNotifications)
            } finally {
                assertTrue(updatesCoordinator.closeAndJoin())
                updatesSettings.close()
                runCurrent()
            }

            // 2. AllChecks: warm cached startup catalog does not fire a false check notification.
            val allChecksSettings =
                AppSettingsStore(
                    MemorySettings(AppSettings(updateNotificationPolicy = UpdateNotificationPolicy.AllChecks)),
                    dispatcher,
                )
            val allChecksStates =
                MutableStateFlow<ZephyrUiState>(
                    ready(
                        candidates = listOf(currentCandidate),
                        catalog = catalog,
                        catalogIsCached = true,
                        catalogRefreshGeneration = 0L,
                    ),
                )
            val allChecksNotifications = mutableListOf<String>()
            val allChecksCoordinator =
                AppPolicyCoordinator(
                    states = allChecksStates,
                    settings = allChecksSettings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ): Boolean {
                                allChecksNotifications += title
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                assertTrue(allChecksNotifications.isEmpty())

                allChecksStates.value =
                    ready(
                        candidates = listOf(currentCandidate),
                        catalog = catalog,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 1L,
                    )
                runCurrent()
                assertEquals(listOf("Zephyr update check"), allChecksNotifications)
            } finally {
                assertTrue(allChecksCoordinator.closeAndJoin())
                allChecksSettings.close()
                runCurrent()
            }
        }

    @Test
    fun allChecksNotifiesRepeatedlyAcrossRefreshMetadataGenerationIncrementsWithoutLoadingPulse() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    MemorySettings(AppSettings(updateNotificationPolicy = UpdateNotificationPolicy.AllChecks)),
                    dispatcher,
                )
            val candidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                    defaultVersion = "8.14",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val catalog =
                listOf(
                    CandidateCatalogItem(
                        name = "gradle",
                        displayName = "Gradle",
                        stableVersion = "8.14",
                        description = null,
                        websiteUrl = "https://gradle.org",
                        kind = CandidateKind.Sdk,
                        isInstalled = true,
                    ),
                )
            val states =
                MutableStateFlow<ZephyrUiState>(
                    ready(
                        candidates = listOf(candidate),
                        catalog = catalog,
                        isCatalogLoading = false,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 1L,
                    ),
                )
            val notifications = mutableListOf<String>()
            val coordinator =
                AppPolicyCoordinator(
                    states = states,
                    settings = settings,
                    notifications =
                        object : DesktopNotificationService {
                            override fun show(
                                title: String,
                                message: String,
                            ): Boolean {
                                notifications += title
                                return true
                            }
                        },
                    refreshMetadataIfIdle = {},
                    dispatcher = dispatcher,
                )
            try {
                runCurrent()
                assertEquals(listOf("Zephyr update check"), notifications)

                // Unrelated state emission at the same catalogRefreshGeneration stays deduplicated.
                states.value =
                    ready(
                        journal = listOf(entry(1)),
                        candidates = listOf(candidate),
                        catalog = catalog,
                        isCatalogLoading = false,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 1L,
                    )
                runCurrent()
                assertEquals(listOf("Zephyr update check"), notifications)

                // Scheduled or manual RefreshMetadata completions advance catalogRefreshGeneration without isCatalogLoading = true.
                states.value =
                    ready(
                        journal = listOf(entry(1)),
                        candidates = listOf(candidate),
                        catalog = catalog,
                        isCatalogLoading = false,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 2L,
                    )
                runCurrent()
                assertEquals(listOf("Zephyr update check", "Zephyr update check"), notifications)

                states.value =
                    ready(
                        journal = listOf(entry(1)),
                        candidates = listOf(candidate),
                        catalog = catalog,
                        isCatalogLoading = false,
                        catalogIsCached = false,
                        catalogRefreshGeneration = 3L,
                    )
                runCurrent()
                assertEquals(listOf("Zephyr update check", "Zephyr update check", "Zephyr update check"), notifications)
            } finally {
                assertTrue(coordinator.closeAndJoin())
                settings.close()
                runCurrent()
            }
        }
}

private class MemorySettings(
    private var settings: AppSettings,
) : AppSettingsRepository {
    override suspend fun load() = settings

    override suspend fun save(settings: AppSettings) {
        this.settings = settings
    }
}
