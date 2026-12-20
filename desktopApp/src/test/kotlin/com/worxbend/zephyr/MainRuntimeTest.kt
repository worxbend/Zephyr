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
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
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
import com.worxbend.zephyr.settings.OperationNotificationPolicy
import com.worxbend.zephyr.settings.PortablePreferences
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
        assertFalse(registerShutdownHook(dummyHook) { throw IllegalStateException("Shutdown in progress") })
        unregisterShutdownHook(dummyHook) { throw IllegalStateException("Shutdown in progress") }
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
    fun shutdownHookReservesFlushWindowForDirtySettingsWhenNotificationAndViewModelStall() =
        runBlocking {
            val savedSettings = AtomicReference(AppSettings(operationNotificationPolicy = OperationNotificationPolicy.AllCompletions))
            val settingsSaveStarted = CompletableDeferred<Unit>()
            val allowSettingsSave = CompletableDeferred<Unit>()
            val settingsRepository =
                object : AppSettingsRepository {
                    override suspend fun load(): AppSettings = savedSettings.get()

                    override suspend fun save(settings: AppSettings) {
                        settingsSaveStarted.complete(Unit)
                        allowSettingsSave.await()
                        savedSettings.set(settings)
                    }
                }
            val notifyStarted = CompletableDeferred<Unit>()
            val notifyGate = CompletableDeferred<Unit>()
            val stalledNotifications =
                object : DesktopNotificationService {
                    override fun show(
                        title: String,
                        message: String,
                    ): Boolean = true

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
            val activitySaveStarted = CompletableDeferred<Unit>()
            val activitySaveGate = CompletableDeferred<Unit>()
            val stalledActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = emptyList()

                    override suspend fun save(events: List<ActivityEvent>) {
                        activitySaveStarted.complete(Unit)
                        activitySaveGate.await()
                    }
                }
            val sdkman = InstalledTestSdkmanRepository()
            val runtime =
                createRuntime(
                    memoryAdapters(
                        settings = settingsRepository,
                        sdkman = sdkman,
                        activityStore = stalledActivityStore,
                        notifications = stalledNotifications,
                    ),
                )
            try {
                withTimeout(10.seconds) {
                    runtime.viewModel.state.first { it is ZephyrUiState.Ready }
                    runtime.settings.saveStatus.first { it is SettingsSaveStatus.Saved }
                }
                // Trigger a completed operation so both a stalled notification and a stalled activity save exist.
                runtime.viewModel.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                withTimeout(10.seconds) {
                    runtime.viewModel.state.first { (it as? ZephyrUiState.Ready)?.pendingTransaction != null }
                }
                runtime.viewModel.confirmTransaction()
                withTimeout(10.seconds) {
                    notifyStarted.await()
                    activitySaveStarted.await()
                }

                // Queue a dirty settings change whose save finishes during the reserved flush slice (after 600ms quiesce).
                runtime.settings.update { it.copy(themePreference = ThemePreference.Dark) }
                withTimeout(10.seconds) { settingsSaveStarted.await() }

                val hookRelease =
                    launch(Dispatchers.Default) {
                        // Release settings save after the 600ms quiesce slice on a 1,000ms hook budget,
                        // inside the 400ms reserved settings flush window.
                        delay(700L)
                        allowSettingsSave.complete(Unit)
                    }
                try {
                    runShutdownHook(runtime, timeoutMillis = 1_000L)
                } finally {
                    hookRelease.cancel()
                }

                assertEquals(
                    ThemePreference.Dark,
                    savedSettings.get().themePreference,
                    "Dirty settings must receive their reserved flush window even when policies and ViewModel stall",
                )
            } finally {
                notifyGate.complete(Unit)
                activitySaveGate.complete(Unit)
                allowSettingsSave.complete(Unit)
                if (!runtime.isClosed) runtime.closeBestEffort()
            }
        }

    @Test
    fun shutdownHookDuringActiveUiDrainWaitsInsteadOfAbortingReceiptPersistence() =
        runBlocking {
            val savedSettings = AtomicReference(AppSettings())
            val settingsRepository =
                object : AppSettingsRepository {
                    override suspend fun load(): AppSettings = savedSettings.get()

                    override suspend fun save(settings: AppSettings) {
                        savedSettings.set(settings)
                    }
                }
            val installStarted = CompletableDeferred<Unit>()
            val interruptReceiptSaveStarted = CompletableDeferred<Unit>()
            val allowInterruptReceiptSave = CompletableDeferred<Unit>()
            val receiptPersisted = AtomicBoolean(false)
            val receiptSaveCancelled = AtomicBoolean(false)
            val operationSaveCount =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            val operationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        val call = operationSaveCount.incrementAndGet()
                        if (call == 3) {
                            interruptReceiptSaveStarted.complete(Unit)
                            try {
                                allowInterruptReceiptSave.await()
                                receiptPersisted.set(true)
                            } catch (cancelled: CancellationException) {
                                receiptSaveCancelled.set(true)
                                throw cancelled
                            }
                        }
                    }
                }
            val activityPersisted = AtomicBoolean(false)
            val activitySaveCancelled = AtomicBoolean(false)
            val activitySaveStarted = CompletableDeferred<Unit>()
            val allowActivitySave = CompletableDeferred<Unit>()
            val activityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = emptyList()

                    override suspend fun save(events: List<ActivityEvent>) {
                        activitySaveStarted.complete(Unit)
                        try {
                            allowActivitySave.await()
                            activityPersisted.set(true)
                        } catch (cancelled: CancellationException) {
                            activitySaveCancelled.set(true)
                            throw cancelled
                        }
                    }
                }
            val sdkman =
                object : InstalledTestSdkmanRepository() {
                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        installStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            val runtime =
                createRuntime(
                    memoryAdapters(
                        settings = settingsRepository,
                        sdkman = sdkman,
                        operationStore = operationStore,
                        activityStore = activityStore,
                    ),
                )
            try {
                withTimeout(10.seconds) {
                    runtime.viewModel.state.first { it is ZephyrUiState.Ready }
                    runtime.settings.saveStatus.first { it is SettingsSaveStatus.Saved }
                }

                // Start an operation so UI close must cancel it and drain both receipt and activity persistence.
                runtime.viewModel.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                withTimeout(10.seconds) {
                    runtime.viewModel.state.first { (it as? ZephyrUiState.Ready)?.pendingTransaction != null }
                }
                runtime.viewModel.confirmTransaction()
                withTimeout(10.seconds) { installStarted.await() }

                runtime.settings.update { it.copy(themePreference = ThemePreference.Dark) }

                // Start UI-driven graceful close and wait until receipt persistence is actively draining.
                val uiClose = async(Dispatchers.Default) { runtime.requestClose() }
                withTimeout(10.seconds) { interruptReceiptSaveStarted.await() }

                // Simulate SIGTERM arriving while UI close is draining receipts and activity.
                val hookStarted = CompletableDeferred<Unit>()
                val hookJob =
                    async(Dispatchers.Default) {
                        hookStarted.complete(Unit)
                        runShutdownHook(runtime, timeoutMillis = 5_000L)
                    }
                withTimeout(10.seconds) { hookStarted.await() }
                delay(100L)

                // The hook must be waiting on the active UI drain rather than calling closeBestEffort()/viewModel.close().
                assertFalse(hookJob.isCompleted, "Shutdown hook must wait for active UI drain within its budget")
                assertFalse(receiptSaveCancelled.get())
                assertFalse(activitySaveCancelled.get())

                allowInterruptReceiptSave.complete(Unit)
                withTimeout(10.seconds) { activitySaveStarted.await() }
                delay(50L)
                assertFalse(
                    activitySaveCancelled.get(),
                    "Shutdown hook must not cancel rootJob/activityPersistScope out from under UI drain",
                )
                allowActivitySave.complete(Unit)

                assertIs<SettingsCloseResult.Saved>(withTimeout(10.seconds) { uiClose.await() })
                withTimeout(10.seconds) { hookJob.await() }
                assertTrue(receiptPersisted.get(), "In-flight receipt persistence must complete cleanly")
                assertTrue(activityPersisted.get(), "In-flight activity persistence must complete cleanly")
                assertEquals(ThemePreference.Dark, savedSettings.get().themePreference)
                assertTrue(runtime.isClosed)
            } finally {
                allowInterruptReceiptSave.complete(Unit)
                allowActivitySave.complete(Unit)
                if (!runtime.isClosed) runtime.closeBestEffort()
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

    private fun failedCloseResult(): SettingsCloseResult.Failed =
        SettingsCloseResult.Failed(
            SettingsSaveStatus.Failed(
                revision = 1L,
                savedRevision = 0L,
                reason = SettingsFailureReason.Save,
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

private open class InstalledTestSdkmanRepository : SdkmanRepository {
    override suspend fun detect(): SdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")

    override suspend fun cliVersion(): String? = "SDKMAN 5"

    override suspend fun installedCandidates(): List<Candidate> = emptyList()

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> = emptyList()

    override suspend fun cachedCatalog(): CandidateMetadataCache? = null

    override suspend fun versions(candidate: String): List<CandidateVersion> = emptyList()

    override suspend fun mergedCandidate(candidate: String): Candidate? = null

    override suspend fun checkConnectivity(): ConnectivityStatus =
        ConnectivityStatus.from(
            ConnectivityDiagnostic(
                route = ConnectivityRouteKind.Direct,
                checkedAtEpochMillis = 0L,
                latencyMillis = 1L,
                outcome = ConnectivityOutcome.Online,
            ),
        )

    override suspend fun integrityChecks(): List<IntegrityCheck> = emptyList()

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
        DiskImpactEstimate(
            kind = DiskImpactKind.Unknown,
            confidence = EstimateConfidence.Unknown,
            explanation = "Test estimate",
        )

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory = unused()

    override suspend fun protectedVersions(): Set<ProtectedVersion> = emptySet()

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
    ): CommandOutcome = CommandOutcome(true, "Installed $candidate $version")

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
