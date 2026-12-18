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
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.PortablePreferences
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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

    private fun memoryAdapters(
        settings: AppSettingsRepository,
        sdkman: SdkmanRepository,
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
        operationStore =
            object : OperationStore {
                override suspend fun load(): List<OperationJournalEntry> = emptyList()

                override suspend fun save(entries: List<OperationJournalEntry>) = Unit
            },
        activityStore =
            object : ActivityStore {
                override suspend fun load(): List<ActivityEvent> = emptyList()

                override suspend fun save(events: List<ActivityEvent>) = Unit
            },
        notifications =
            object : DesktopNotificationService {
                override fun show(
                    title: String,
                    message: String,
                ): Boolean = false
            },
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
