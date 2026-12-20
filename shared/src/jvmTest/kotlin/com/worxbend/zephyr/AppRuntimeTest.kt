package com.worxbend.zephyr

import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.runtime.AppPolicyCoordinator
import com.worxbend.zephyr.runtime.AppRuntime
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.OperationNotificationPolicy
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppRuntimeTest {
    @Test
    fun runtimeRetainsFailedSettingsUntilExplicitRetryAndAcknowledgement() =
        runTest {
            var fail = true
            var saved = AppSettings()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = saved

                        override suspend fun save(settings: AppSettings) {
                            if (fail) error("memory save failure")
                            saved = settings
                        }
                    },
                    dispatcher,
                )
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository, dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()
            settings.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertIs<SettingsCloseResult.Failed>(runtime.requestClose())
            assertFalse(runtime.isClosed)
            fail = false
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
            assertEquals(ThemePreference.Dark, saved.themePreference)
            assertEquals(true, runtime.isClosed)
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun runtimeTimeoutIsNotAnExitAcknowledgementAndCanDrainLater() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) {
                            gate.await()
                        }
                    },
                    dispatcher,
                )
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository, dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()
            settings.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            val close = async { runtime.requestClose(settingsTimeoutMillis = 100) }
            runCurrent()
            advanceTimeBy(101)
            runCurrent()
            assertIs<SettingsCloseResult.TimedOut>(close.await())
            assertFalse(runtime.isClosed)
            gate.complete(Unit)
            runCurrent()
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun retryCloseDoesNotRunPreQuiesceAfterRuntimeIsAlreadyClosed() =
        runTest {
            var saveCalls = 0
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) {
                            saveCalls++
                        }
                    },
                    dispatcher,
                )
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository, dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()

            assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
            val savesAfterClose = saveCalls
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
            assertEquals(savesAfterClose, saveCalls)
            assertEquals(true, runtime.isClosed)
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun closeBestEffortStopsRuntimeWithoutThrowing() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository, dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()

            runtime.closeBestEffort()
            runCurrent()
            assertFalse(runtime.isClosed)
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun retryCloseLogsDistinctWarningsForFailedAndTimedOutOperationPersistenceRetries() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val failingSettings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            var failedOperationSaveCalls = 0
            val failingOperationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        failedOperationSaveCalls++
                        error("ledger write denied")
                    }
                }
            val failedRepository = installedRepository()
            val failedViewModel =
                ZephyrViewModel(
                    repository = failedRepository,
                    dispatcher = dispatcher,
                    operationStore = failingOperationStore,
                )
            val failedPolicies = AppPolicyCoordinator(failedViewModel.state, failingSettings, silentNotifications, {}, dispatcher)
            val failedRuntime = AppRuntime(failedViewModel, failingSettings, MemoryRouteServices().services, failedPolicies, testTimeSource)
            runCurrent()
            failedViewModel.retryOperationLedgerSave()
            runCurrent()
            assertEquals(1, failedOperationSaveCalls)
            assertTrue(failedViewModel.hasPendingOperationPersistence())

            val failedOutput =
                captureStderr {
                    assertIs<SettingsCloseResult.Saved>(failedRuntime.requestClose(retry = true))
                }
            assertEquals(2, failedOperationSaveCalls, "retry close must invoke failingOperationStore.save()")
            assertTrue(failedOutput.contains("did not succeed"))
            assertFalse(failedOutput.contains("timed out"))

            val hangingSettings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            var failInitialSave = true
            var hangingOperationSaveCalls = 0
            val hangingOperationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        hangingOperationSaveCalls++
                        if (failInitialSave) error("initial ledger write failed")
                        awaitCancellation()
                    }
                }
            val hangingRepository = installedRepository()
            val hangingViewModel =
                ZephyrViewModel(
                    repository = hangingRepository,
                    dispatcher = dispatcher,
                    operationStore = hangingOperationStore,
                )
            val hangingPolicies = AppPolicyCoordinator(hangingViewModel.state, hangingSettings, silentNotifications, {}, dispatcher)
            val hangingRuntime =
                AppRuntime(hangingViewModel, hangingSettings, MemoryRouteServices().services, hangingPolicies, testTimeSource)
            runCurrent()
            hangingViewModel.retryOperationLedgerSave()
            runCurrent()
            assertEquals(1, hangingOperationSaveCalls)
            assertTrue(hangingViewModel.hasPendingOperationPersistence())
            failInitialSave = false

            val timeoutOutput =
                captureStderr {
                    val close = async { hangingRuntime.requestClose(retry = true) }
                    runCurrent()
                    advanceTimeBy(AppRuntime.OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS + 1L)
                    runCurrent()
                    assertIs<SettingsCloseResult.Saved>(close.await())
                }
            assertEquals(2, hangingOperationSaveCalls)
            assertTrue(timeoutOutput.contains("timed out"))
            assertEquals(emptyList(), failedRepository.unexpectedCalls)
            assertEquals(emptyList(), hangingRepository.unexpectedCalls)
        }

    @Test
    fun settingsOnlyRetryDoesNotRewriteCleanOperationLedger() =
        runTest {
            var failSettings = true
            var savedSettings = AppSettings()
            var operationSaveCalls = 0
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = savedSettings

                        override suspend fun save(settings: AppSettings) {
                            if (failSettings) error("disk temporarily full")
                            savedSettings = settings
                        }
                    },
                    dispatcher,
                )
            val operationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        operationSaveCalls++
                    }
                }
            val repository = installedRepository()
            val viewModel = ZephyrViewModel(repository = repository, dispatcher = dispatcher, operationStore = operationStore)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies, testTimeSource)
            runCurrent()

            settings.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertIs<SettingsCloseResult.Failed>(runtime.requestClose())
            assertFalse(runtime.isClosed)
            assertEquals(0, operationSaveCalls)

            failSettings = false
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
            assertTrue(runtime.isClosed)
            assertEquals(ThemePreference.Dark, savedSettings.themePreference)
            assertEquals(0, operationSaveCalls, "settings-only retry must not rewrite a clean operation ledger")
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun sdkmanMissingRetryLogsZeroSpuriousLedgerWarnings() =
        runTest {
            var operationSaveCalls = 0
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            val operationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        operationSaveCalls++
                    }
                }
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository = repository, dispatcher = dispatcher, operationStore = operationStore)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies, testTimeSource)
            runCurrent()

            val output =
                captureStderr {
                    assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
                }
            assertTrue(runtime.isClosed)
            assertEquals(0, operationSaveCalls)
            assertFalse(output.contains("Operation ledger persistence retry"), output)
            assertFalse(output.contains("did not succeed"), output)
            assertFalse(output.contains("timed out"), output)
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun nonPositiveShutdownTimeoutFailsBeforeClosingPoliciesOrSettings() =
        runTest {
            var savedSettings = AppSettings()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = savedSettings

                        override suspend fun save(settings: AppSettings) {
                            savedSettings = settings
                        }
                    },
                    dispatcher,
                )
            val repository = missingRepository()
            val viewModel = ZephyrViewModel(repository, dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies, testTimeSource)
            runCurrent()

            assertFailsWith<IllegalArgumentException> { runtime.requestClose(settingsTimeoutMillis = 0L) }
            assertFailsWith<IllegalArgumentException> { runtime.requestClose(settingsTimeoutMillis = -10L) }
            assertFailsWith<IllegalArgumentException> { runtime.requestCloseForShutdownHook(timeoutMillis = 0L) }
            assertFailsWith<IllegalArgumentException> { runtime.requestCloseForShutdownHook(timeoutMillis = -1L) }
            assertFalse(runtime.isClosed)

            settings.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
            assertEquals(ThemePreference.Dark, savedSettings.themePreference)
            assertTrue(runtime.isClosed)
            assertEquals(emptyList(), repository.unexpectedCalls)
        }

    @Test
    fun retryCloseCancelsLiveOperationBeforeRetryingUnpersistedLedger() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val installStarted = CompletableDeferred<Unit>()
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    dispatcher,
                )
            var saveAttempt = 0
            val savedSnapshots = mutableListOf<List<OperationJournalEntry>>()
            val operationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveAttempt++
                        if (saveAttempt == 3) {
                            error("transient receipt write error on interrupt")
                        }
                        savedSnapshots += entries
                    }
                }
            val repository =
                object : StartupOnlySdkmanRepository(installed = true) {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
                        DiskImpactEstimate(
                            kind = DiskImpactKind.Unknown,
                            confidence = EstimateConfidence.Unknown,
                            explanation = "Test estimate",
                        )

                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        installStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            val viewModel = ZephyrViewModel(repository = repository, dispatcher = dispatcher, operationStore = operationStore)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies, testTimeSource)
            runCurrent()

            viewModel.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            viewModel.confirmTransaction()
            runCurrent()
            installStarted.await()

            // Calling requestClose(retry = true) while the operation is still live must cancel/quiesce first
            // rather than blocking behind the live operation, then retry the failed interrupt receipt save.
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
            assertTrue(runtime.isClosed)
            assertEquals(4, saveAttempt)
            assertFalse(viewModel.hasPendingOperationPersistence())
            assertTrue(savedSnapshots.last().isNotEmpty())
        }

    @Test
    fun shutdownHookBudgetReservesSettingsFlushWindowDespiteStalledNotificationAndSlowViewModel() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var savedSettings = AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions)
            val settingsSaveGate = CompletableDeferred<Unit>()
            val settings =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = savedSettings

                        override suspend fun save(settings: AppSettings) {
                            settingsSaveGate.await()
                            savedSettings = settings
                        }
                    },
                    dispatcher,
                )
            val notifyStarted = CompletableDeferred<Unit>()
            val notifyGate = CompletableDeferred<Unit>()
            val stalledNotifications =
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
                }
            val activitySaveGate = CompletableDeferred<Unit>()
            val stalledActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = emptyList()

                    override suspend fun save(events: List<ActivityEvent>) {
                        activitySaveGate.await()
                    }
                }
            val repository =
                object : StartupOnlySdkmanRepository(installed = true) {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
                        DiskImpactEstimate(
                            kind = DiskImpactKind.Unknown,
                            confidence = EstimateConfidence.Unknown,
                            explanation = "Test estimate",
                        )

                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome = CommandOutcome(true, "Installed $candidate $version")
                }
            val viewModel =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = dispatcher,
                    activityStore = stalledActivityStore,
                )
            val policies = AppPolicyCoordinator(viewModel.state, settings, stalledNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies, testTimeSource)
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                // Complete one operation so both a stalled notification AND a pending activity save exist.
                viewModel.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                viewModel.confirmTransaction()
                runCurrent()
                notifyStarted.await()

                // Queue a dirty settings update whose persistence completes after the quiesce slice expires.
                settings.update { it.copy(themePreference = ThemePreference.Dark) }
                runCurrent()

                val hookClose = async { runtime.requestCloseForShutdownHook(timeoutMillis = 5_000L) }
                runCurrent()

                // Advance past the 3,000ms quiesce budget; both notification and activity drain stall out,
                // leaving a guaranteed 2,000ms settings flush window.
                advanceTimeBy(3_500L)
                runCurrent()
                assertFalse(hookClose.isCompleted)

                // Complete settings save inside the reserved flush slice (at 3,500ms < 5,000ms).
                settingsSaveGate.complete(Unit)
                runCurrent()

                assertIs<SettingsCloseResult.Saved>(hookClose.await())
                assertEquals(ThemePreference.Dark, savedSettings.themePreference)
                assertFalse(runtime.isClosed, "quiesce did not complete cleanly, so full close acknowledgement remains false")
            } finally {
                notifyGate.complete(Unit)
                activitySaveGate.complete(Unit)
                settingsSaveGate.complete(Unit)
                runtime.closeBestEffort()
                runCurrent()
            }
        }

    private suspend inline fun captureStderr(block: suspend () -> Unit): String {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        System.setErr(PrintStream(buffer))
        return try {
            block()
            buffer.toString(Charsets.UTF_8)
        } finally {
            System.setErr(original)
        }
    }

    private fun installedRepository() = StartupOnlySdkmanRepository(installed = true)

    private fun missingRepository() = StartupOnlySdkmanRepository(installed = false)

    private val silentNotifications =
        object : DesktopNotificationService {
            override fun show(
                title: String,
                message: String,
            ) = true
        }
}

/**
 * Typed SDKMAN double answering only the startup reads the runtime performs. A missing installation is only
 * detected; every other call, including mutations, fails loudly so unexpected repository traffic surfaces.
 * The view model turns repository failures into UI state, so each such call is also recorded in
 * [unexpectedCalls] for the test to assert on.
 */
private open class StartupOnlySdkmanRepository(
    private val installed: Boolean,
) : SdkmanRepository {
    val unexpectedCalls = CopyOnWriteArrayList<String>()

    override suspend fun detect(): SdkmanStatus =
        if (installed) SdkmanStatus(true, "/tmp/sdkman") else SdkmanStatus(false, null, reason = "Memory-only missing SDKMAN")

    override suspend fun cliVersion(): String? = whenInstalled("cliVersion") { "SDKMAN 5" }

    override suspend fun installedCandidates(): List<Candidate> = whenInstalled("installedCandidates") { emptyList() }

    override suspend fun cachedCatalog(): CandidateMetadataCache? = whenInstalled("cachedCatalog") { null }

    override suspend fun protectedVersions(): Set<ProtectedVersion> = whenInstalled("protectedVersions") { emptySet() }

    override suspend fun integrityChecks(): List<IntegrityCheck> = whenInstalled("integrityChecks") { emptyList() }

    override suspend fun checkConnectivity(): ConnectivityStatus =
        whenInstalled("checkConnectivity") {
            ConnectivityStatus.from(
                ConnectivityDiagnostic(
                    route = ConnectivityRouteKind.Direct,
                    checkedAtEpochMillis = 0L,
                    latencyMillis = 1L,
                    outcome = ConnectivityOutcome.Online,
                ),
            )
        }

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> = unexpected("catalog")

    override suspend fun versions(candidate: String): List<CandidateVersion> = unexpected("versions")

    override suspend fun mergedCandidate(candidate: String): Candidate? = unexpected("mergedCandidate")

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate = unexpected("estimateDiskImpact")

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory = unexpected("storageInventory")

    override suspend fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ): CommandOutcome = unexpected("setVersionProtected")

    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction = unexpected("commandSatisfaction")

    override suspend fun refreshCandidateMetadata(): CommandOutcome = unexpected("refreshCandidateMetadata")

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = unexpected("selfUpdate")

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome = unexpected("install")

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome = unexpected("uninstall")

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome = unexpected("setDefault")

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome = unexpected("cleanLocalOnly")

    private inline fun <T> whenInstalled(
        call: String,
        answer: () -> T,
    ): T = if (installed) answer() else unexpected(call)

    private fun unexpected(call: String): Nothing {
        unexpectedCalls += call
        error("Unexpected repository call: $call")
    }
}
