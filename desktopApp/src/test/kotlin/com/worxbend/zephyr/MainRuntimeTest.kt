package com.worxbend.zephyr

import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.BrowserLauncher
import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.ClipboardService
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.data.EnvironmentSnapshotExportResult
import com.worxbend.zephyr.data.EnvironmentSnapshotService
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.PortablePreferencesService
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.ProxyConfigurationService
import com.worxbend.zephyr.data.ProxySaveResult
import com.worxbend.zephyr.data.SdkmanHomeConfigurationService
import com.worxbend.zephyr.data.SdkmanHomeSelectionResult
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.data.SdkmanRcExportResult
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.JournalExportResult
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.SupportBundleExportResult
import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.PortablePreferences
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MainRuntimeTest {
    @BeforeTest
    fun clearUnexpectedPortCalls() {
        unexpectedPortCalls.clear()
    }

    @Test
    fun createRuntimeWiresInjectedAdaptersIntoOneOwnedRuntime() =
        runBlocking {
            val settings = MemorySettingsRepository(AppSettings(themePreference = ThemePreference.Dark))
            val sdkman = MissingSdkmanRepository()
            val adapters = memoryAdapters(settings, sdkman)

            val runtime = createRuntime(adapters)
            try {
                assertSame(adapters.services, runtime.services)
                withTimeout(10.seconds) {
                    sdkman.detected.await()
                    runtime.settings.state.first { it.themePreference == ThemePreference.Dark }
                    assertEquals(
                        ZephyrUiState.SdkmanMissing("Memory-only missing SDKMAN"),
                        runtime.viewModel.state.first { it !is ZephyrUiState.Loading },
                    )
                }
                // Shutdown joins the policies, view model and settings store the runtime was assembled with.
                assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
                assertTrue(runtime.isClosed)
                assertEquals(emptyList(), unexpectedPortCalls)
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun failedAssemblyClosesCreatedComponentsNewestFirstAndSuppressesCloseFailures() {
        val closed = mutableListOf<String>()
        val closeFailure = IllegalStateException("view model close failed")
        val assemblyFailure = AssertionError("policies failed to start")

        val thrown =
            assertFailsWith<AssertionError> {
                assembleOrRollBack<Unit> {
                    closeOnFailure("settings") { closed += it }
                    closeOnFailure("view model") {
                        closed += it
                        throw closeFailure
                    }
                    throw assemblyFailure
                }
            }

        assertSame(assemblyFailure, thrown)
        assertEquals(listOf("view model", "settings"), closed)
        assertEquals(listOf<Throwable>(closeFailure), thrown.suppressed.toList())
    }

    @Test
    fun completedAssemblyLeavesEveryComponentOpen() {
        val closed = mutableListOf<String>()

        val runtime = assembleOrRollBack { closeOnFailure("settings") { closed += it } + " runtime" }

        assertEquals("settings runtime", runtime)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun closeStateMachineSuppressesDuplicateCloseRequestsWhileInProgress() =
        runBlocking {
            val enteredClose = CompletableDeferred<Unit>()
            val finishClose = CompletableDeferred<SettingsCloseResult>()
            var runtimeCloseCalls = 0
            var bestEffortCalls = 0
            var exitCalls = 0
            val transitions = mutableListOf<DesktopCloseState>()
            val machine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = { retry ->
                        assertFalse(retry)
                        runtimeCloseCalls++
                        enteredClose.complete(Unit)
                        finishClose.await()
                    },
                    closeBestEffort = { bestEffortCalls++ },
                    exitApplication = { exitCalls++ },
                    logFailure = { _, _ -> error("Unexpected error log") },
                    onStateChanged = { transitions += it },
                )

            val firstAttempt = assertNotNull(machine.requestWindowClose())
            assertEquals(CloseAttempt(token = 1, retry = false), firstAttempt)
            assertTrue(machine.state.inProgress)
            assertNull(machine.state.failure)

            val execution = async { machine.executeAttempt(firstAttempt) }
            withTimeout(5.seconds) { enteredClose.await() }

            val transitionCountBeforeDuplicates = transitions.size
            assertNull(machine.requestWindowClose())
            assertNull(machine.requestRetry())
            assertNull(machine.requestClose(retry = false))
            assertEquals(transitionCountBeforeDuplicates, transitions.size)
            assertEquals(firstAttempt, machine.state.attempt)
            assertTrue(machine.state.inProgress)

            finishClose.complete(savedCloseResult())
            assertIs<SettingsCloseResult.Saved>(withTimeout(5.seconds) { execution.await() })
            assertEquals(1, runtimeCloseCalls)
            assertEquals(0, bestEffortCalls)
            assertEquals(1, exitCalls)
            assertFalse(machine.state.inProgress)
            assertNull(machine.state.failure)
        }

    @Test
    fun closeStateMachineEscalatesRetryAfterFailedTimedOutAndException() =
        runBlocking {
            val receivedRetries = mutableListOf<Boolean>()
            val loggedFailures = mutableListOf<Throwable>()
            var exitCalls = 0
            val outcomes =
                ArrayDeque<() -> SettingsCloseResult>(
                    listOf(
                        { failedCloseResult() },
                        { timedOutCloseResult() },
                        { throw IllegalStateException("Receipt flush failed") },
                        { savedCloseResult() },
                    ),
                )
            val machine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = { retry ->
                        receivedRetries += retry
                        outcomes.removeFirst().invoke()
                    },
                    closeBestEffort = { error("Best-effort close must not run on acknowledged or retried close") },
                    exitApplication = { exitCalls++ },
                    logFailure = { _, throwable -> loggedFailures += throwable },
                )

            val firstAttempt = assertNotNull(machine.requestWindowClose())
            assertEquals(CloseAttempt(token = 1, retry = false), firstAttempt)
            assertIs<SettingsCloseResult.Failed>(machine.executeAttempt(firstAttempt))
            assertFalse(machine.state.inProgress)
            assertEquals("Settings have not been durably saved.", machine.state.failure)
            assertEquals(0, exitCalls)

            val secondAttempt = assertNotNull(machine.requestWindowClose())
            assertEquals(CloseAttempt(token = 2, retry = true), secondAttempt)
            assertNull(machine.state.failure)
            assertIs<SettingsCloseResult.TimedOut>(machine.executeAttempt(secondAttempt))
            assertFalse(machine.state.inProgress)
            assertEquals("Settings shutdown timed out; saving may still be in progress.", machine.state.failure)
            assertEquals(0, exitCalls)

            val thirdAttempt = assertNotNull(machine.requestRetry())
            assertEquals(CloseAttempt(token = 3, retry = true), thirdAttempt)
            assertNull(machine.executeAttempt(thirdAttempt))
            assertFalse(machine.state.inProgress)
            assertEquals("Receipt flush failed", machine.state.failure)
            assertEquals(1, loggedFailures.size)
            assertEquals(0, exitCalls)

            val fourthAttempt = assertNotNull(machine.requestWindowClose())
            assertEquals(CloseAttempt(token = 4, retry = true), fourthAttempt)
            assertIs<SettingsCloseResult.Saved>(machine.executeAttempt(fourthAttempt))
            assertFalse(machine.state.inProgress)
            assertNull(machine.state.failure)
            assertEquals(1, exitCalls)
            assertEquals(listOf(false, true, true, true), receivedRetries)
        }

    @Test
    fun closeStateMachineRedactsSensitiveTextInShutdownExceptionsAndFallsBackWhenBlank() =
        runBlocking {
            registerLogSensitivePathsProvider { listOf("custom-secret-sdkman") }
            try {
                val failures =
                    ArrayDeque<Exception>(
                        listOf(
                            IllegalStateException(
                                "Failed saving /home/alice/private/.sdkman/etc/config and custom-secret-sdkman/var/metadata " +
                                    "via https://alice:super-secret@proxy.example.test:8080/api " +
                                    "Authorization: Bearer top-secret-token",
                            ),
                            IllegalStateException("   \t\n  "),
                            IllegalStateException(),
                        ),
                    )
                val machine =
                    DesktopCloseStateMachine(
                        requestRuntimeClose = { throw failures.removeFirst() },
                        closeBestEffort = {},
                        exitApplication = {},
                        logFailure = { _, _ -> },
                    )

                val sensitiveAttempt = assertNotNull(machine.requestWindowClose())
                assertNull(machine.executeAttempt(sensitiveAttempt))
                val redactedFailure = assertNotNull(machine.state.failure)
                assertFalse(redactedFailure.contains("alice"), redactedFailure)
                assertFalse(redactedFailure.contains("super-secret"), redactedFailure)
                assertFalse(redactedFailure.contains("top-secret-token"), redactedFailure)
                assertFalse(redactedFailure.contains("custom-secret-sdkman"), redactedFailure)
                assertFalse(redactedFailure.contains("/home/alice"), redactedFailure)
                assertTrue(redactedFailure.contains("<redacted-path>"), redactedFailure)
                assertTrue(redactedFailure.contains("<redacted-credentials>"), redactedFailure)

                val blankAttempt = assertNotNull(machine.requestRetry())
                assertNull(machine.executeAttempt(blankAttempt))
                assertEquals("Task shutdown or receipt persistence was not acknowledged.", machine.state.failure)

                val nullMessageAttempt = assertNotNull(machine.requestRetry())
                assertNull(machine.executeAttempt(nullMessageAttempt))
                assertEquals("Task shutdown or receipt persistence was not acknowledged.", machine.state.failure)

                assertEquals(
                    "Task shutdown or receipt persistence was not acknowledged.",
                    redactShutdownFailureMessage("sensitive") { "   " },
                )
            } finally {
                registerLogSensitivePathsProvider(null)
            }
        }

    @Test
    fun closeStateMachinePropagatesCancellationAndResetsInProgress() =
        runBlocking {
            var logged = 0
            val machine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = { throw CancellationException("shutdown coroutine cancelled") },
                    closeBestEffort = {},
                    exitApplication = {},
                    logFailure = { _, _ -> logged++ },
                )

            val attempt = assertNotNull(machine.requestWindowClose())
            assertFailsWith<CancellationException> { machine.executeAttempt(attempt) }
            assertFalse(machine.state.inProgress)
            assertNull(machine.state.failure)
            assertEquals(0, logged)
        }

    @Test
    fun closeStateMachineForcedExitClosesBestEffortAndExitsWithoutAcknowledgement() =
        runBlocking {
            val events = mutableListOf<String>()
            var runtimeCloseCalls = 0
            val machine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = {
                        runtimeCloseCalls++
                        failedCloseResult()
                    },
                    closeBestEffort = { events += "closeBestEffort" },
                    exitApplication = { events += "exitApplication" },
                    logFailure = { _, _ -> events += "logFailure" },
                )

            val attempt = assertNotNull(machine.requestWindowClose())
            assertIs<SettingsCloseResult.Failed>(machine.executeAttempt(attempt))
            machine.exitWithoutAcknowledgement()

            assertEquals(1, runtimeCloseCalls)
            assertEquals(listOf("closeBestEffort", "exitApplication"), events)

            val failingEvents = mutableListOf<String>()
            val failingCloseMachine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = { failedCloseResult() },
                    closeBestEffort = {
                        failingEvents += "closeBestEffort"
                        throw IllegalStateException("best-effort close failed")
                    },
                    exitApplication = { failingEvents += "exitApplication" },
                    logFailure = { _, _ -> failingEvents += "logFailure" },
                )

            failingCloseMachine.exitWithoutAcknowledgement()
            assertEquals(listOf("closeBestEffort", "logFailure", "exitApplication"), failingEvents)
        }

    @Test
    fun shutdownHookIsIdempotentWhenRuntimeIsAlreadyClosed() =
        runBlocking {
            var requestCloseCalls = 0
            var bestEffortCalls = 0
            runShutdownHook(
                isClosed = { true },
                requestClose = {
                    requestCloseCalls++
                    savedCloseResult()
                },
                closeBestEffort = { bestEffortCalls++ },
            )
            assertEquals(0, requestCloseCalls)
            assertEquals(0, bestEffortCalls)

            val settings = MemorySettingsRepository(AppSettings())
            val sdkman = MissingSdkmanRepository()
            val runtime = createRuntime(memoryAdapters(settings, sdkman))
            try {
                withTimeout(10.seconds) { sdkman.detected.await() }
                assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
                assertTrue(runtime.isClosed)

                runShutdownHook(runtime)
                assertTrue(runtime.isClosed)
                assertEquals(emptyList(), unexpectedPortCalls)
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun shutdownHookDrainsWithinTimeoutAndFallsBackToBestEffortOnFailureTimeoutOrException() {
        var closedAfterSave = false
        var bestEffortOnSave = 0
        runShutdownHook(
            isClosed = { closedAfterSave },
            requestClose = {
                closedAfterSave = true
                savedCloseResult()
            },
            closeBestEffort = { bestEffortOnSave++ },
            timeoutMillis = 500L,
        )
        assertTrue(closedAfterSave)
        assertEquals(0, bestEffortOnSave)

        var bestEffortOnFailure = 0
        runShutdownHook(
            isClosed = { false },
            requestClose = { failedCloseResult() },
            closeBestEffort = { bestEffortOnFailure++ },
            timeoutMillis = 500L,
        )
        assertEquals(1, bestEffortOnFailure)

        var bestEffortOnTimeout = 0
        runShutdownHook(
            isClosed = { false },
            requestClose = { awaitCancellation() },
            closeBestEffort = { bestEffortOnTimeout++ },
            timeoutMillis = 50L,
        )
        assertEquals(1, bestEffortOnTimeout)

        var bestEffortOnException = 0
        runShutdownHook(
            isClosed = { false },
            requestClose = { throw IllegalStateException("quiesce failed") },
            closeBestEffort = { bestEffortOnException++ },
            timeoutMillis = 500L,
        )
        assertEquals(1, bestEffortOnException)

        val dummyHook = Thread({}, "test-shutdown-hook")
        assertTrue(registerShutdownHook(dummyHook) {})
        assertFalse(registerShutdownHook(dummyHook) { throw IllegalStateException("Shutdown in progress") })
        assertTrue(unregisterShutdownHook(dummyHook) { true })
        assertFalse(unregisterShutdownHook(dummyHook) { false })
        assertFalse(unregisterShutdownHook(dummyHook) { throw IllegalStateException("Shutdown in progress") })
    }

    @Test
    fun shutdownHookRejectsNonPositiveTimeoutBeforeRunningCallbacks() =
        runBlocking {
            var isClosedCalls = 0
            var requestCloseCalls = 0
            var bestEffortCalls = 0
            for (invalidTimeout in listOf(0L, -1L, -5_000L)) {
                assertFailsWith<IllegalArgumentException> {
                    runShutdownHook(
                        isClosed = {
                            isClosedCalls++
                            false
                        },
                        requestClose = {
                            requestCloseCalls++
                            savedCloseResult()
                        },
                        closeBestEffort = { bestEffortCalls++ },
                        timeoutMillis = invalidTimeout,
                    )
                }
            }
            assertEquals(0, isClosedCalls)
            assertEquals(0, requestCloseCalls)
            assertEquals(0, bestEffortCalls)

            val settings = MemorySettingsRepository(AppSettings())
            val sdkman = MissingSdkmanRepository()
            val runtime = createRuntime(memoryAdapters(settings, sdkman))
            try {
                withTimeout(10.seconds) { sdkman.detected.await() }
                assertFailsWith<IllegalArgumentException> { runShutdownHook(runtime, timeoutMillis = 0L) }
                assertFailsWith<IllegalArgumentException> { runShutdownHook(runtime, timeoutMillis = -10L) }
                assertFalse(runtime.isClosed)
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun shutdownHookDelegatesToRuntimeProcessExitDrainAndFlushesDirtySettings() =
        runBlocking {
            val savedSettings = AtomicReference(AppSettings(themePreference = ThemePreference.System))
            var saveCalls = 0
            val settingsRepository =
                object : AppSettingsRepository {
                    override suspend fun load(): AppSettings = savedSettings.get()

                    override suspend fun save(settings: AppSettings) {
                        saveCalls++
                        savedSettings.set(settings)
                    }
                }
            val sdkman = MissingSdkmanRepository()
            val runtime = createRuntime(memoryAdapters(settingsRepository, sdkman))
            try {
                withTimeout(10.seconds) {
                    sdkman.detected.await()
                    runtime.settings.saveStatus.first { it is SettingsSaveStatus.Saved }
                }

                runtime.settings.update { it.copy(themePreference = ThemePreference.Dark) }
                runShutdownHook(runtime)

                assertTrue(runtime.isClosed)
                assertEquals(ThemePreference.Dark, savedSettings.get().themePreference)
                val savesAfterFirstHook = saveCalls
                assertTrue(savesAfterFirstHook >= 1)

                // Subsequent hook invocation is a no-op once closed.
                runShutdownHook(runtime)
                assertEquals(savesAfterFirstHook, saveCalls)
                assertEquals(emptyList(), unexpectedPortCalls)
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun runDesktopMainNormalExitUnregistersHookAndExitsZero() =
        runBlocking {
            // Case 1: UI already closed the runtime cleanly -> skip closeBestEffort, still exitProcess(0).
            val closedSdkman = MissingSdkmanRepository()
            val closedRuntime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), closedSdkman))
            var registeredHook: Thread? = null
            var unregisteredHook: Thread? = null
            var bestEffortCalls = 0
            val exitCodes = mutableListOf<Int>()
            try {
                runDesktopMain(
                    createRuntime = { closedRuntime },
                    addShutdownHook = { registeredHook = it },
                    removeShutdownHook = {
                        unregisteredHook = it
                        true
                    },
                    runApplication = { runtime ->
                        runBlocking {
                            withTimeout(10.seconds) { closedSdkman.detected.await() }
                            assertIs<SettingsCloseResult.Saved>(runtime.requestClose())
                        }
                    },
                    closeBestEffort = {
                        bestEffortCalls++
                        it.closeBestEffort()
                    },
                    exitProcess = { exitCodes += it },
                )
                assertNotNull(registeredHook)
                assertSame(registeredHook, unregisteredHook)
                assertTrue(closedRuntime.isClosed)
                assertEquals(0, bestEffortCalls)
                assertEquals(listOf(0), exitCodes)
            } finally {
                if (!closedRuntime.isClosed) closedRuntime.closeBestEffort()
            }

            // Case 2: Application returns without closing runtime -> call closeBestEffort and exitProcess(0).
            val unclosedSdkman = MissingSdkmanRepository()
            val unclosedRuntime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), unclosedSdkman))
            var unclosedBestEffortCalls = 0
            val unclosedExitCodes = mutableListOf<Int>()
            try {
                runDesktopMain(
                    createRuntime = { unclosedRuntime },
                    addShutdownHook = {},
                    removeShutdownHook = { true },
                    runApplication = {
                        runBlocking { withTimeout(10.seconds) { unclosedSdkman.detected.await() } }
                    },
                    closeBestEffort = {
                        unclosedBestEffortCalls++
                        it.closeBestEffort()
                    },
                    exitProcess = { unclosedExitCodes += it },
                )
                assertEquals(1, unclosedBestEffortCalls)
                assertEquals(listOf(0), unclosedExitCodes)
            } finally {
                if (!unclosedRuntime.isClosed) unclosedRuntime.closeBestEffort()
            }
        }

    @Test
    fun runDesktopMainApplicationExceptionUnregistersHookClosesBestEffortAndSkipsExit() =
        runBlocking {
            val sdkman = MissingSdkmanRepository()
            val runtime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), sdkman))
            val expectedFailure = IllegalStateException("UI startup crashed")
            var registeredHook: Thread? = null
            var unregisteredHook: Thread? = null
            var bestEffortCalls = 0
            val exitCodes = mutableListOf<Int>()
            try {
                val thrown =
                    assertFailsWith<IllegalStateException> {
                        runDesktopMain(
                            createRuntime = { runtime },
                            addShutdownHook = { registeredHook = it },
                            removeShutdownHook = {
                                unregisteredHook = it
                                true
                            },
                            runApplication = {
                                runBlocking { withTimeout(10.seconds) { sdkman.detected.await() } }
                                throw expectedFailure
                            },
                            closeBestEffort = {
                                bestEffortCalls++
                                it.closeBestEffort()
                            },
                            exitProcess = { exitCodes += it },
                        )
                    }
                assertSame(expectedFailure, thrown)
                assertNotNull(registeredHook)
                assertSame(registeredHook, unregisteredHook)
                assertEquals(1, bestEffortCalls)
                assertTrue(exitCodes.isEmpty())
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun runDesktopMainAlreadyShuttingDownSkipsApplicationClosesBestEffortAndSkipsExit() {
        val runtime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), MissingSdkmanRepository()))
        var runApplicationCalls = 0
        var removeHookCalls = 0
        var bestEffortCalls = 0
        val exitCodes = mutableListOf<Int>()
        try {
            runDesktopMain(
                createRuntime = { runtime },
                addShutdownHook = { throw IllegalStateException("Shutdown in progress") },
                removeShutdownHook = {
                    removeHookCalls++
                    true
                },
                runApplication = { runApplicationCalls++ },
                closeBestEffort = {
                    bestEffortCalls++
                    it.closeBestEffort()
                },
                exitProcess = { exitCodes += it },
            )
            assertEquals(0, runApplicationCalls)
            assertEquals(0, removeHookCalls)
            assertEquals(1, bestEffortCalls)
            assertTrue(exitCodes.isEmpty())
        } finally {
            if (!runtime.isClosed) runtime.closeBestEffort()
        }
    }

    @Test
    fun runDesktopMainSkipsBestEffortAndExitWhenRemoveShutdownHookThrowsSoHookOwnsDrain() =
        runBlocking {
            // Normal exit racing with JVM shutdown: hook owns the drain; main must not cancel it or call exitProcess.
            val sdkman = MissingSdkmanRepository()
            val savedSettings = AtomicReference(AppSettings(themePreference = ThemePreference.System))
            val settingsRepository =
                object : AppSettingsRepository {
                    override suspend fun load(): AppSettings = savedSettings.get()

                    override suspend fun save(settings: AppSettings) {
                        savedSettings.set(settings)
                    }
                }
            val runtime = createRuntime(memoryAdapters(settingsRepository, sdkman))
            var capturedHook: Thread? = null
            var bestEffortCalls = 0
            val exitCodes = mutableListOf<Int>()
            try {
                runDesktopMain(
                    createRuntime = { runtime },
                    addShutdownHook = { capturedHook = it },
                    removeShutdownHook = { throw IllegalStateException("Shutdown in progress") },
                    runApplication = { activeRuntime ->
                        runBlocking {
                            withTimeout(10.seconds) {
                                sdkman.detected.await()
                                activeRuntime.settings.saveStatus.first { it is SettingsSaveStatus.Saved }
                            }
                            activeRuntime.settings.update { it.copy(themePreference = ThemePreference.Dark) }
                        }
                    },
                    closeBestEffort = {
                        bestEffortCalls++
                        it.closeBestEffort()
                    },
                    exitProcess = { exitCodes += it },
                )
                assertEquals(0, bestEffortCalls, "closeBestEffort must be skipped when shutdown hook owns the drain")
                assertTrue(exitCodes.isEmpty(), "exitProcess(0) must be skipped when JVM shutdown is already in progress")
                assertFalse(runtime.isClosed)

                // Now run the captured shutdown hook to prove it cleanly flushes and closes the runtime.
                assertNotNull(capturedHook).run()
                assertTrue(runtime.isClosed)
                assertEquals(ThemePreference.Dark, savedSettings.get().themePreference)
            } finally {
                if (!runtime.isClosed) runtime.closeBestEffort()
            }

            // Application exception racing with JVM shutdown: still skip closeBestEffort and exitProcess.
            val crashingRuntime =
                createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), MissingSdkmanRepository()))
            val crash = IllegalStateException("Crash during SIGTERM")
            var crashingHook: Thread? = null
            var crashingBestEffortCalls = 0
            val crashingExitCodes = mutableListOf<Int>()
            try {
                val thrown =
                    assertFailsWith<IllegalStateException> {
                        runDesktopMain(
                            createRuntime = { crashingRuntime },
                            addShutdownHook = { crashingHook = it },
                            removeShutdownHook = { throw IllegalStateException("Shutdown in progress") },
                            runApplication = { throw crash },
                            closeBestEffort = {
                                crashingBestEffortCalls++
                                it.closeBestEffort()
                            },
                            exitProcess = { crashingExitCodes += it },
                        )
                    }
                assertSame(crash, thrown)
                assertEquals(0, crashingBestEffortCalls)
                assertTrue(crashingExitCodes.isEmpty())
                assertNotNull(crashingHook).run()
                assertTrue(crashingRuntime.isClosed)
            } finally {
                if (!crashingRuntime.isClosed) crashingRuntime.closeBestEffort()
            }
        }

    @Test
    fun closeStateMachineShowsLoadSpecificCopyForSettingsLoadFailure() =
        runBlocking {
            val reasons =
                ArrayDeque(
                    listOf(
                        SettingsFailureReason.Load,
                        SettingsFailureReason.Save,
                        SettingsFailureReason.Transform,
                    ),
                )
            var exitCalls = 0
            val machine =
                DesktopCloseStateMachine(
                    requestRuntimeClose = { failedCloseResult(reasons.removeFirst()) },
                    closeBestEffort = { error("Best-effort close must not run on failed close") },
                    exitApplication = { exitCalls++ },
                    logFailure = { _, _ -> error("Unexpected error log") },
                )

            val loadAttempt = assertNotNull(machine.requestWindowClose())
            assertIs<SettingsCloseResult.Failed>(machine.executeAttempt(loadAttempt))
            assertEquals(
                "Settings could not be loaded; existing settings were not overwritten.",
                machine.state.failure,
            )
            assertEquals(0, exitCalls)

            val saveAttempt = assertNotNull(machine.requestRetry())
            assertIs<SettingsCloseResult.Failed>(machine.executeAttempt(saveAttempt))
            assertEquals("Settings have not been durably saved.", machine.state.failure)
            assertEquals(0, exitCalls)

            val transformAttempt = assertNotNull(machine.requestRetry())
            assertIs<SettingsCloseResult.Failed>(machine.executeAttempt(transformAttempt))
            assertEquals("Settings have not been durably saved.", machine.state.failure)
            assertEquals(0, exitCalls)
        }

    @Test
    fun shutdownHookInnerBudgetLeavesBoundedOuterGraceAndRejectsNonPositive() =
        runBlocking {
            assertFailsWith<IllegalArgumentException> { shutdownHookInnerBudgetMillis(0L) }
            assertFailsWith<IllegalArgumentException> { shutdownHookInnerBudgetMillis(-5L) }
            assertEquals(1L, shutdownHookInnerBudgetMillis(1L))
            assertEquals(4_750L, shutdownHookInnerBudgetMillis(5_000L))
            for (outer in listOf(2L, 10L, 50L, 500L, 1_000L, 5_000L, 60_000L)) {
                val inner = shutdownHookInnerBudgetMillis(outer)
                assertTrue(inner > 0L, "Inner budget must be positive for outer=$outer, got $inner")
                assertTrue(inner < outer, "Inner budget must finish before outer=$outer, got $inner")
                assertTrue(outer - inner <= 250L, "Outer grace must remain bounded for outer=$outer, got ${outer - inner}")
            }

            // Verify runtime overload returns cleanly within the inner budget when save stalls,
            // falling back to best-effort close without falsely reporting durable close.
            val sdkman = MissingSdkmanRepository()
            val saveStarted = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val settingsRepository =
                object : AppSettingsRepository {
                    override suspend fun load(): AppSettings = AppSettings(themePreference = ThemePreference.System)

                    override suspend fun save(settings: AppSettings) {
                        saveStarted.complete(Unit)
                        releaseSave.await()
                    }
                }
            val runtime = createRuntime(memoryAdapters(settingsRepository, sdkman))
            try {
                withTimeout(10.seconds) {
                    sdkman.detected.await()
                    runtime.settings.saveStatus.first { it is SettingsSaveStatus.Saved }
                }
                runtime.settings.update { it.copy(themePreference = ThemePreference.Dark) }
                withTimeout(5.seconds) { saveStarted.await() }
                runShutdownHook(runtime, timeoutMillis = 200L)
                assertFalse(runtime.isClosed)
            } finally {
                releaseSave.complete(Unit)
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun runDesktopMainClosesRuntimeWhenAddShutdownHookThrowsNonIllegalStateException() {
        val runtime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), MissingSdkmanRepository()))
        val hookFailure = SecurityException("Shutdown hook registration denied")
        var runApplicationCalls = 0
        var removeHookCalls = 0
        var bestEffortCalls = 0
        val exitCodes = mutableListOf<Int>()
        try {
            val thrown =
                assertFailsWith<SecurityException> {
                    runDesktopMain(
                        createRuntime = { runtime },
                        addShutdownHook = { throw hookFailure },
                        removeShutdownHook = {
                            removeHookCalls++
                            true
                        },
                        runApplication = { runApplicationCalls++ },
                        closeBestEffort = {
                            bestEffortCalls++
                            it.closeBestEffort()
                        },
                        exitProcess = { exitCodes += it },
                    )
                }
            assertSame(hookFailure, thrown)
            assertEquals(0, runApplicationCalls)
            assertEquals(0, removeHookCalls)
            assertEquals(1, bestEffortCalls)
            assertTrue(exitCodes.isEmpty())
            assertTrue(thrown.suppressed.isEmpty())
        } finally {
            if (!runtime.isClosed) runtime.closeBestEffort()
        }

        // Cleanup failure during addShutdownHook failure attaches via addSuppressed instead of masking.
        val runtimeWithCloseError =
            createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), MissingSdkmanRepository()))
        val primaryFailure = SecurityException("Hook blocked")
        val closeFailure = IllegalStateException("Cleanup failed after hook error")
        try {
            val thrown =
                assertFailsWith<SecurityException> {
                    runDesktopMain(
                        createRuntime = { runtimeWithCloseError },
                        addShutdownHook = { throw primaryFailure },
                        removeShutdownHook = { true },
                        runApplication = { error("Application must not run") },
                        closeBestEffort = {
                            it.closeBestEffort()
                            throw closeFailure
                        },
                        exitProcess = { error("exitProcess must not run") },
                    )
                }
            assertSame(primaryFailure, thrown)
            assertEquals(listOf<Throwable>(closeFailure), thrown.suppressed.toList())
        } finally {
            if (!runtimeWithCloseError.isClosed) runtimeWithCloseError.closeBestEffort()
        }
    }

    @Test
    fun runDesktopMainHandlesThrowingCloseBestEffortOnNormalAndCrashingExits() =
        runBlocking {
            // Normal exit: throwing closeBestEffort must be logged without preventing exitProcess(0).
            val normalSdkman = MissingSdkmanRepository()
            val normalRuntime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), normalSdkman))
            var normalCloseCalls = 0
            val normalExitCodes = mutableListOf<Int>()
            try {
                runDesktopMain(
                    createRuntime = { normalRuntime },
                    addShutdownHook = {},
                    removeShutdownHook = { true },
                    runApplication = {
                        runBlocking { withTimeout(10.seconds) { normalSdkman.detected.await() } }
                    },
                    closeBestEffort = {
                        normalCloseCalls++
                        it.closeBestEffort()
                        throw IllegalStateException("Best-effort close threw on normal exit")
                    },
                    exitProcess = { normalExitCodes += it },
                )
                assertEquals(1, normalCloseCalls)
                assertEquals(listOf(0), normalExitCodes)
            } finally {
                if (!normalRuntime.isClosed) normalRuntime.closeBestEffort()
            }

            // Crashing exit: throwing closeBestEffort attaches via addSuppressed and never masks primary crash.
            val crashingSdkman = MissingSdkmanRepository()
            val crashingRuntime = createRuntime(memoryAdapters(MemorySettingsRepository(AppSettings()), crashingSdkman))
            val primaryCrash = IllegalStateException("Primary UI crash")
            val cleanupCrash = IllegalStateException("Cleanup failed after crash")
            var crashingCloseCalls = 0
            val crashingExitCodes = mutableListOf<Int>()
            try {
                val thrown =
                    assertFailsWith<IllegalStateException> {
                        runDesktopMain(
                            createRuntime = { crashingRuntime },
                            addShutdownHook = {},
                            removeShutdownHook = { true },
                            runApplication = {
                                runBlocking { withTimeout(10.seconds) { crashingSdkman.detected.await() } }
                                throw primaryCrash
                            },
                            closeBestEffort = {
                                crashingCloseCalls++
                                it.closeBestEffort()
                                throw cleanupCrash
                            },
                            exitProcess = { crashingExitCodes += it },
                        )
                    }
                assertSame(primaryCrash, thrown)
                assertEquals(listOf<Throwable>(cleanupCrash), thrown.suppressed.toList())
                assertEquals(1, crashingCloseCalls)
                assertTrue(crashingExitCodes.isEmpty())
            } finally {
                if (!crashingRuntime.isClosed) crashingRuntime.closeBestEffort()
            }
        }

    @Test
    fun loadWindowIconReturnsNullWhenAbsentOrCorruptAndDecodesValidPng() {
        assertNull(loadWindowIcon(resourcePath = "missing-icon.png") { null })
        assertNull(loadWindowIcon(resourcePath = "empty.png") { ByteArrayInputStream(ByteArray(0)) })
        assertNull(loadWindowIcon(resourcePath = "corrupt.png") { ByteArrayInputStream("not-a-png".toByteArray()) })

        val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
        val encoded =
            ByteArrayOutputStream().use { output ->
                assertTrue(ImageIO.write(image, "png", output))
                output.toByteArray()
            }
        val painter = loadWindowIcon(resourcePath = "com.worxbend.zephyr.png") { ByteArrayInputStream(encoded) }
        assertNotNull(painter)
    }

    private fun savedCloseResult(): SettingsCloseResult.Saved = SettingsCloseResult.Saved(revision = 1L)

    private fun failedCloseResult(reason: SettingsFailureReason = SettingsFailureReason.Save): SettingsCloseResult.Failed =
        SettingsCloseResult.Failed(
            SettingsSaveStatus.Failed(
                revision = 1L,
                savedRevision = 0L,
                reason = reason,
            ),
        )

    private fun timedOutCloseResult(): SettingsCloseResult.TimedOut =
        SettingsCloseResult.TimedOut(
            SettingsSaveStatus.Saving(
                revision = 1L,
                savedRevision = 0L,
            ),
        )

    private fun memoryAdapters(
        settings: AppSettingsRepository,
        sdkman: SdkmanRepository,
        operationStore: OperationStore =
            object : OperationStore {
                override suspend fun load(): List<OperationJournalEntry> = emptyList()

                override suspend fun save(entries: List<OperationJournalEntry>) = Unit
            },
        activityStore: ActivityStore =
            object : ActivityStore {
                override suspend fun load(): List<ActivityEvent> = emptyList()

                override suspend fun save(events: List<ActivityEvent>) = Unit
            },
        notifications: DesktopNotificationService =
            object : DesktopNotificationService {
                override fun show(
                    title: String,
                    message: String,
                ): Boolean = false
            },
    ) = RuntimeAdapters(
        services = unusedServices(),
        settingsRepository = settings,
        sdkmanRepository = sdkman,
        journalExporter =
            object : OperationJournalExporter {
                override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult = unused()
            },
        diagnosticsExporter =
            object : DiagnosticsExporter {
                override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult = unused()
            },
        operationStore = operationStore,
        activityStore = activityStore,
        notifications = notifications,
    )
}

private class MemorySettingsRepository(
    private val stored: AppSettings,
) : AppSettingsRepository {
    override suspend fun load(): AppSettings = stored

    override suspend fun save(settings: AppSettings) = Unit
}

/** Reports SDKMAN as missing; assembly and startup must not issue any other repository call. */
private class MissingSdkmanRepository : SdkmanRepository {
    val detected = CompletableDeferred<Unit>()

    override suspend fun detect(): SdkmanStatus {
        detected.complete(Unit)
        return SdkmanStatus(isInstalled = false, home = null, reason = "Memory-only missing SDKMAN")
    }

    override suspend fun cliVersion(): String? = unused()

    override suspend fun installedCandidates(): List<Candidate> = unused()

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> = unused()

    override suspend fun cachedCatalog(): CandidateMetadataCache? = unused()

    override suspend fun versions(candidate: String): List<CandidateVersion> = unused()

    override suspend fun mergedCandidate(candidate: String): Candidate? = unused()

    override suspend fun checkConnectivity(): ConnectivityStatus = unused()

    override suspend fun integrityChecks(): List<IntegrityCheck> = unused()

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate = unused()

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory = unused()

    override suspend fun protectedVersions(): Set<ProtectedVersion> = unused()

    override suspend fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ): CommandOutcome = unused()

    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction = unused()

    override suspend fun refreshCandidateMetadata(): CommandOutcome = unused()

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = unused()

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome = unused()

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome = unused()

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome = unused()

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome = unused()
}

/** Route ports are only passed through runtime assembly; any call is a wiring defect. */
private fun unusedServices() =
    AppServices(
        browserLauncher =
            object : BrowserLauncher {
                override fun openHttps(url: String): Boolean = unused()
            },
        clipboardService =
            object : ClipboardService {
                override fun copy(text: String): Boolean = unused()
            },
        terminalLauncher =
            object : TerminalLauncher {
                override fun launch(
                    sdkmanHome: String,
                    candidate: String,
                    version: String,
                ): TerminalLaunchResult = unused()

                override fun launchWorkspace(
                    sdkmanHome: String,
                    workingDirectory: String,
                    targets: List<InstallTarget>,
                ): TerminalLaunchResult = unused()
            },
        projectToolchainService =
            object : ProjectToolchainService {
                override suspend fun chooseAndRead(): SdkmanRcDocument? = unused()

                override suspend fun chooseAndWrite(targets: List<InstallTarget>): SdkmanRcExportResult? = unused()

                override suspend fun chooseWorkspace(): ProjectWorkspaceDocument? = unused()

                override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument = unused()
            },
        environmentSnapshotService =
            object : EnvironmentSnapshotService {
                override suspend fun chooseAndRead(): EnvironmentSnapshot? = unused()

                override suspend fun chooseAndWrite(snapshot: EnvironmentSnapshot): EnvironmentSnapshotExportResult? = unused()
            },
        proxyConfigurationService =
            object : ProxyConfigurationService {
                override suspend fun load(): ProxyConfiguration = unused()

                override suspend fun save(
                    configuration: ProxyConfiguration,
                    newPassword: String?,
                ): ProxySaveResult = unused()

                override suspend fun clearPassword(): ProxySaveResult = unused()
            },
        sdkmanHomeConfigurationService =
            object : SdkmanHomeConfigurationService {
                override suspend fun configuredPath(): String? = unused()

                override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? = unused()

                override suspend fun clear(): SdkmanHomeSelectionResult = unused()
            },
        portablePreferencesService =
            object : PortablePreferencesService {
                override suspend fun chooseAndRead(): PortablePreferences? = unused()

                override suspend fun chooseAndWrite(preferences: PortablePreferences): String? = unused()
            },
    )

/**
 * Stack traces of calls to [unused]; each names the port method. The view model turns repository failures into
 * UI state, so a throwing port alone cannot fail a test: the list is cleared before each test, and runtime tests
 * assert it stays empty.
 */
private val unexpectedPortCalls = CopyOnWriteArrayList<String>()

private fun unused(): Nothing {
    val failure = IllegalStateException("Runtime assembly must not use this port")
    unexpectedPortCalls += failure.stackTraceToString()
    throw failure
}
