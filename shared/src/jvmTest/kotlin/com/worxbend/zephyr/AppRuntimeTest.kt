package com.worxbend.zephyr

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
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
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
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
            val failingOperationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) = error("ledger write denied")
                }
            val failedRepository = missingRepository()
            val failedViewModel =
                ZephyrViewModel(
                    repository = failedRepository,
                    dispatcher = dispatcher,
                    operationStore = failingOperationStore,
                )
            val failedPolicies = AppPolicyCoordinator(failedViewModel.state, failingSettings, silentNotifications, {}, dispatcher)
            val failedRuntime = AppRuntime(failedViewModel, failingSettings, MemoryRouteServices().services, failedPolicies)
            runCurrent()

            val failedOutput =
                captureStderr {
                    assertIs<SettingsCloseResult.Saved>(failedRuntime.requestClose(retry = true))
                }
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
            val hangingOperationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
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
            val hangingRuntime = AppRuntime(hangingViewModel, hangingSettings, MemoryRouteServices().services, hangingPolicies)
            runCurrent()

            val timeoutOutput =
                captureStderr {
                    val close = async { hangingRuntime.requestClose(retry = true) }
                    runCurrent()
                    advanceTimeBy(AppRuntime.OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS + 1L)
                    runCurrent()
                    assertIs<SettingsCloseResult.Saved>(close.await())
                }
            assertTrue(timeoutOutput.contains("timed out"))
            assertEquals(emptyList(), failedRepository.unexpectedCalls)
            assertEquals(emptyList(), hangingRepository.unexpectedCalls)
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
private class StartupOnlySdkmanRepository(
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
        whenInstalled("checkConnectivity") { ConnectivityStatus(ConnectivityState.Online) }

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
