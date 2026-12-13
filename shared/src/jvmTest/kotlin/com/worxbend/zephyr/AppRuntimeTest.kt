package com.worxbend.zephyr

import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.SdkmanStatus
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
import java.lang.reflect.Proxy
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
            val viewModel = ZephyrViewModel(missingRepository(), dispatcher)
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
            val viewModel = ZephyrViewModel(missingRepository(), dispatcher)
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
            val viewModel = ZephyrViewModel(missingRepository(), dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()

            assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
            val savesAfterClose = saveCalls
            assertIs<SettingsCloseResult.Saved>(runtime.requestClose(retry = true))
            assertEquals(savesAfterClose, saveCalls)
            assertEquals(true, runtime.isClosed)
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
            val viewModel = ZephyrViewModel(missingRepository(), dispatcher)
            val policies = AppPolicyCoordinator(viewModel.state, settings, silentNotifications, {}, dispatcher)
            val runtime = AppRuntime(viewModel, settings, MemoryRouteServices().services, policies)
            runCurrent()

            runtime.closeBestEffort()
            runCurrent()
            assertFalse(runtime.isClosed)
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
            val failedViewModel =
                ZephyrViewModel(
                    repository = missingRepository(),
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
            val hangingViewModel =
                ZephyrViewModel(
                    repository = installedRepository(),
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

    private fun installedRepository() =
        Proxy.newProxyInstance(
            SdkmanRepository::class.java.classLoader,
            arrayOf(SdkmanRepository::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "detect" -> SdkmanStatus(true, "/tmp/sdkman")
                "cliVersion" -> "SDKMAN 5"
                "installedCandidates" -> emptyList<Any>()
                "cachedCatalog" -> null
                "protectedVersions" -> emptySet<Any>()
                "integrityChecks" -> emptyList<Any>()
                "checkConnectivity" -> ConnectivityStatus(ConnectivityState.Online)
                else -> error("Unexpected repository call: ${method.name}")
            }
        } as SdkmanRepository

    private fun missingRepository() =
        Proxy.newProxyInstance(
            SdkmanRepository::class.java.classLoader,
            arrayOf(SdkmanRepository::class.java),
        ) { _, method, _ ->
            if (method.name == "detect") {
                SdkmanStatus(false, null, reason = "Memory-only missing SDKMAN")
            } else {
                error("Unexpected repository call: ${method.name}")
            }
        } as SdkmanRepository

    private val silentNotifications =
        object : DesktopNotificationService {
            override fun show(
                title: String,
                message: String,
            ) = true
        }
}
