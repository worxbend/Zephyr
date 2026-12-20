package com.worxbend.zephyr

import com.worxbend.zephyr.data.BrowserLauncher
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.SdkmanHomeSelectionResult
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.features.settings.SettingsPresenter
import com.worxbend.zephyr.features.toolchains.EnvironmentSnapshotPresenter
import com.worxbend.zephyr.features.toolchains.ProjectToolchainPresenter
import com.worxbend.zephyr.features.toolchains.ProjectWorkspacesPresenter
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.ThemePreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FeaturePresentersTest {
    @Test
    fun settingsOwnsLoadingAdmissionImportAndFailedHomeClear() =
        runTest {
            val ports = MemoryRouteServices()
            val gate = CompletableDeferred<Unit>()
            ports.proxyLoad = {
                gate.await()
                ports.configuration
            }
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            assertTrue(presenter.state.value.busy)
            presenter.saveProxy(null)
            runCurrent()
            assertEquals(0, ports.proxySaveCount)
            gate.complete(Unit)
            runCurrent()
            assertEquals("memory-proxy", presenter.state.value.proxy.host)
            assertEquals("memory-home", presenter.state.value.customSdkmanHome)
            presenter.clearHome()
            runCurrent()
            assertEquals("memory-home", presenter.state.value.customSdkmanHome)
            assertEquals("Clear failed", presenter.state.value.sdkmanHomeMessage)
            ports.clearHomeResult = SdkmanHomeSelectionResult(true, message = "Cleared")
            presenter.clearHome()
            runCurrent()
            assertEquals(null, presenter.state.value.customSdkmanHome)
            var settings = AppSettings()
            presenter.importPreferences { transform -> settings = transform(settings) }
            runCurrent()
            assertEquals(ThemePreference.Dark, settings.themePreference)
            assertFalse(presenter.state.value.busy)
            presenter.close()
        }

    @Test
    fun settingsCancellationIsNotReportedAsFailure() =
        runTest {
            val ports = MemoryRouteServices()
            var cancelled = false
            ports.proxyLoad = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            presenter.close()
            runCurrent()
            assertTrue(cancelled)
            assertEquals(null, presenter.state.value.proxyMessage)
            assertFalse(presenter.state.value.busy)
        }

    @Test
    fun projectChooserIsSingleFlightAndCanRetryAfterFailure() =
        runTest {
            val ports = MemoryRouteServices()
            val gate = CompletableDeferred<Unit>()
            ports.chooseProject = {
                gate.await()
                error("Unreadable memory document")
            }
            val presenter = ProjectToolchainPresenter(ports.projects, backgroundScope)
            presenter.chooseDocument()
            presenter.chooseDocument()
            runCurrent()
            assertEquals(1, ports.projectChooseCount)
            gate.complete(Unit)
            runCurrent()
            assertFalse(presenter.state.value.busy)
            assertEquals("Unreadable memory document", presenter.state.value.error)
            ports.chooseProject = null
            presenter.chooseDocument()
            runCurrent()
            assertEquals(ports.project, presenter.state.value.document)
            assertEquals(null, presenter.state.value.error)
            presenter.export(ports.project.targets)
            runCurrent()
            assertEquals(ports.project.targets, ports.projectWrites)
            presenter.close()
        }

    @Test
    fun snapshotOwnsCaptureImportAndExportWithInjectedClock() =
        runTest {
            val ports = MemoryRouteServices()
            val presenter = EnvironmentSnapshotPresenter(ports.snapshots, backgroundScope) { 123 }
            presenter.updateCandidates(listOf(memoryLocalOnlyCandidate()))
            presenter.captureBaseline()
            assertEquals(
                123,
                presenter.state.value.baseline
                    ?.capturedAtEpochMillis,
            )
            presenter.importRestore()
            runCurrent()
            assertEquals(ports.snapshot, presenter.state.value.restoreSnapshot)
            presenter.export()
            runCurrent()
            assertEquals(presenter.state.value.current, ports.snapshotWrites.single())
            presenter.close()
        }

    @Test
    fun snapshotPresenterSeedsInitialCandidatesSynchronously() =
        runTest {
            val ports = MemoryRouteServices()
            val candidate = memoryLocalOnlyCandidate()
            val presenter =
                EnvironmentSnapshotPresenter(
                    service = ports.snapshots,
                    parentScope = backgroundScope,
                    initialCandidates = listOf(candidate),
                    clock = { 456L },
                )
            assertEquals(456L, presenter.state.value.current.capturedAtEpochMillis)
            assertEquals(
                listOf("gradle"),
                presenter.state.value.current.candidates
                    .map { it.candidate },
            )
            presenter.close()
        }

    @Test
    fun workspaceRefreshCancelsObsoleteReadAndPublishesOnlyNewestReferenceSet() =
        runTest {
            val ports = MemoryRouteServices()
            val old = ProjectWorkspaceReference("old", "old.sdkmanrc")
            val current = ProjectWorkspaceReference("new", "new.sdkmanrc")
            var oldCancelled = false
            ports.readWorkspace = { reference ->
                if (reference == old) {
                    try {
                        awaitCancellation()
                    } finally {
                        oldCancelled = true
                    }
                } else {
                    com.worxbend.zephyr.data
                        .ProjectWorkspaceDocument(reference, "memory-project", ports.project)
                }
            }
            val presenter = ProjectWorkspacesPresenter(ports.projects, ports.terminal, backgroundScope)
            presenter.refresh(listOf(old))
            runCurrent()
            presenter.refresh(listOf(current))
            runCurrent()
            assertTrue(oldCancelled)
            assertEquals(setOf(current.sdkmanRcPath), presenter.state.value.documents.keys)
            assertTrue(
                presenter.state.value.errors
                    .isEmpty(),
            )
            assertFalse(presenter.state.value.loading)
            presenter.close()
        }

    @Test
    fun workspacePinSurvivesPrePinRefreshAndIsNotReReadWhenItsSettingsChangeLands() =
        runTest {
            val ports = MemoryRouteServices()
            val existing = ProjectWorkspaceReference("existing.sdkmanrc", "Existing")
            val pinned = ProjectWorkspaceReference("pinned.sdkmanrc", "Pinned")
            val pinnedDocument = ProjectWorkspaceDocument(pinned, "pinned-project", ports.project)
            val reads = mutableListOf<String>()
            ports.readWorkspace = { reference ->
                reads += reference.sdkmanRcPath
                ProjectWorkspaceDocument(reference, "memory-project", ports.project)
            }
            val projects =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace() = pinnedDocument
                }
            val presenter = ProjectWorkspacesPresenter(projects, ports.terminal, backgroundScope)
            var settings = AppSettings(projectWorkspaces = listOf(existing))
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()

            // The settings store applies the pin's change asynchronously, after the pin has committed.
            val settingsChanges = mutableListOf<(AppSettings) -> AppSettings>()
            presenter.pin { settingsChanges += it }
            runCurrent()
            assertEquals(pinnedDocument, presenter.state.value.documents[pinned.sdkmanRcPath])

            // A refresh that still uses the pre-pin list (e.g. manual Refresh) must not drop the pinned document.
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()
            assertEquals(pinnedDocument, presenter.state.value.documents[pinned.sdkmanRcPath])

            // The pin's own settings change reuses the chosen document instead of reading it again.
            settings = settingsChanges.single()(settings)
            assertEquals(listOf(existing, pinned), settings.projectWorkspaces)
            reads.clear()
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()
            assertEquals(listOf(existing.sdkmanRcPath), reads)
            assertEquals(pinnedDocument, presenter.state.value.documents[pinned.sdkmanRcPath])
            assertFalse(presenter.state.value.loading)

            // Once observed, an explicit refresh reads every workspace from disk again.
            reads.clear()
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()
            assertEquals(listOf(existing.sdkmanRcPath, pinned.sdkmanRcPath), reads)
            assertEquals(
                "memory-project",
                presenter.state.value.documents[pinned.sdkmanRcPath]
                    ?.projectDirectory,
            )
            presenter.close()
        }

    @Test
    fun workspaceRefreshInFlightWhenPinCommitsDoesNotClobberPinnedDocument() =
        runTest {
            val ports = MemoryRouteServices()
            val existing = ProjectWorkspaceReference("existing.sdkmanrc", "Existing")
            val pinned = ProjectWorkspaceReference("pinned.sdkmanrc", "Pinned")
            val pinnedDocument = ProjectWorkspaceDocument(pinned, "pinned-project", ports.project)
            val chooserGate = CompletableDeferred<Unit>()
            val projects =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument {
                        chooserGate.await()
                        return pinnedDocument
                    }
                }
            val presenter = ProjectWorkspacesPresenter(projects, ports.terminal, backgroundScope)
            presenter.refresh(listOf(existing))
            runCurrent()

            presenter.pin {}
            runCurrent()
            assertTrue(presenter.state.value.pinning)
            // A refresh starts while the chooser is open and is still reading when the pin commits.
            val readGate = CompletableDeferred<Unit>()
            ports.readWorkspace = { reference ->
                readGate.await()
                ProjectWorkspaceDocument(reference, "memory-project", ports.project)
            }
            presenter.refresh(listOf(existing))
            runCurrent()
            chooserGate.complete(Unit)
            runCurrent()
            assertEquals(pinnedDocument, presenter.state.value.documents[pinned.sdkmanRcPath])

            readGate.complete(Unit)
            runCurrent()
            assertEquals(setOf(existing.sdkmanRcPath, pinned.sdkmanRcPath), presenter.state.value.documents.keys)
            assertEquals(pinnedDocument, presenter.state.value.documents[pinned.sdkmanRcPath])
            assertFalse(presenter.state.value.loading)
            assertFalse(presenter.state.value.pinning)
            presenter.close()
        }

    @Test
    fun workspacePinFailureIsReportedAndRepinOfListedWorkspaceIsReReadOnRefresh() =
        runTest {
            val ports = MemoryRouteServices()
            val pinned = ProjectWorkspaceReference("pinned.sdkmanrc", "Pinned")
            var chosen: suspend () -> ProjectWorkspaceDocument? = { error("Chooser unavailable") }
            val projects =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace() = chosen()
                }
            val presenter = ProjectWorkspacesPresenter(projects, ports.terminal, backgroundScope)
            presenter.refresh(listOf(pinned))
            runCurrent()

            presenter.pin {}
            runCurrent()
            assertEquals("Chooser unavailable", presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY])
            assertFalse(presenter.state.value.pinning)

            // Re-pinning an already listed workspace leaves the settings unchanged, so no refresh reuses it.
            chosen = { ProjectWorkspaceDocument(pinned, "stale-pin", ports.project) }
            presenter.pin {}
            runCurrent()
            assertEquals(null, presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY])
            assertEquals(
                "stale-pin",
                presenter.state.value.documents[pinned.sdkmanRcPath]
                    ?.projectDirectory,
            )
            presenter.refresh(listOf(pinned))
            runCurrent()
            assertEquals(
                "memory-project",
                presenter.state.value.documents[pinned.sdkmanRcPath]
                    ?.projectDirectory,
            )
            presenter.close()
        }

    @Test
    fun snapshotPresenterMessageClearsExistingError() =
        runTest {
            val ports = MemoryRouteServices()
            val failingSnapshots =
                object : com.worxbend.zephyr.data.EnvironmentSnapshotService by ports.snapshots {
                    override suspend fun chooseAndRead() = error("Snapshot unreadable")
                }
            val presenter = EnvironmentSnapshotPresenter(failingSnapshots, backgroundScope)
            presenter.importRestore()
            runCurrent()
            assertEquals("Snapshot unreadable", presenter.state.value.error)

            presenter.message("Snapshot ready")
            assertEquals("Snapshot ready", presenter.state.value.message)
            assertEquals(null, presenter.state.value.error)
            presenter.close()
        }

    @Test
    fun preDispatchCancellationClearsBusyFlagsAcrossFeaturePresenters() =
        runTest {
            val ports = MemoryRouteServices()
            var proxyLoads = 0
            ports.proxyLoad = {
                proxyLoads++
                ports.configuration
            }

            val settings = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            assertTrue(settings.state.value.busy)
            settings.close()

            val snapshotImport = EnvironmentSnapshotPresenter(ports.snapshots, backgroundScope)
            snapshotImport.importRestore()
            assertTrue(snapshotImport.state.value.choosing)
            snapshotImport.close()

            val snapshotExport = EnvironmentSnapshotPresenter(ports.snapshots, backgroundScope)
            snapshotExport.export()
            assertTrue(snapshotExport.state.value.exporting)
            snapshotExport.close()

            val toolchain = ProjectToolchainPresenter(ports.projects, backgroundScope)
            toolchain.chooseDocument()
            assertTrue(toolchain.state.value.busy)
            toolchain.close()

            val workspaces = ProjectWorkspacesPresenter(ports.projects, ports.terminal, backgroundScope)
            workspaces.refresh(listOf(ProjectWorkspaceReference("demo", "demo.sdkmanrc")))
            assertTrue(workspaces.state.value.loading)
            workspaces.close()

            runCurrent()

            assertEquals(0, proxyLoads)
            assertEquals(0, ports.projectChooseCount)
            assertTrue(ports.snapshotWrites.isEmpty())
            assertFalse(settings.state.value.busy)
            assertFalse(snapshotImport.state.value.choosing)
            assertFalse(snapshotImport.state.value.exporting)
            assertFalse(snapshotExport.state.value.exporting)
            assertFalse(toolchain.state.value.busy)
            assertFalse(workspaces.state.value.loading)

            snapshotImport.importRestore()
            snapshotExport.export()
            toolchain.export(ports.project.targets)
            workspaces.refresh(listOf(ProjectWorkspaceReference("demo", "demo.sdkmanrc")))
            assertFalse(snapshotImport.state.value.choosing)
            assertFalse(snapshotExport.state.value.exporting)
            assertFalse(toolchain.state.value.busy)
            assertFalse(workspaces.state.value.loading)
        }

    @Test
    fun blankExceptionMessagesUseFallbackErrorsInSnapshotAndToolchainPresenters() =
        runTest {
            val ports = MemoryRouteServices()
            val failingSnapshots =
                object : com.worxbend.zephyr.data.EnvironmentSnapshotService by ports.snapshots {
                    override suspend fun chooseAndRead() = throw IllegalStateException("   ")
                }
            val snapshotPresenter = EnvironmentSnapshotPresenter(failingSnapshots, backgroundScope)
            snapshotPresenter.importRestore()
            runCurrent()
            assertEquals("Environment snapshot operation failed.", snapshotPresenter.state.value.error)
            snapshotPresenter.close()

            ports.chooseProject = { throw IllegalStateException("   ") }
            val toolchainPresenter = ProjectToolchainPresenter(ports.projects, backgroundScope)
            toolchainPresenter.chooseDocument()
            runCurrent()
            assertEquals("Project toolchain operation failed.", toolchainPresenter.state.value.error)
            toolchainPresenter.close()
        }

    @Test
    fun versionTerminalLaunchControllerHandlesPreDispatchCancellationConcurrencyRetryAndClose() =
        runTest {
            val calls = mutableListOf<String>()
            val gates = mutableMapOf<String, CompletableDeferred<TerminalLaunchResult>>()
            val launcher =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult = error("Expected launchAsync")

                    override suspend fun launchAsync(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult {
                        val key = "$candidate:$version"
                        calls += key
                        return gates.getValue(key).await()
                    }

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = TerminalLaunchResult(true, "Workspace")
                }

            val cancelledBeforeDispatch = VersionTerminalLaunchController(launcher, backgroundScope, launchDispatcher = null)
            cancelledBeforeDispatch.launch("/sdkman", "java", "21-tem")
            assertTrue(cancelledBeforeDispatch.isLaunching("java", "21-tem"))
            assertEquals(0, calls.size)
            cancelledBeforeDispatch.close()
            runCurrent()
            assertFalse(cancelledBeforeDispatch.isLaunching("java", "21-tem"))
            assertEquals(0, calls.size)
            assertNull(cancelledBeforeDispatch.resultFor("java", "21-tem"))
            assertTrue(backgroundScope.isActive, "Closing controller child scope must leave parent scope active")

            val controller = VersionTerminalLaunchController(launcher, backgroundScope, launchDispatcher = null)
            val gate21 = CompletableDeferred<TerminalLaunchResult>()
            val gate17 = CompletableDeferred<TerminalLaunchResult>()
            gates["java:21-tem"] = gate21
            gates["java:17-tem"] = gate17

            controller.launch("/sdkman", "java", "21-tem")
            controller.launch("/sdkman", "java", "21-tem")
            controller.launch("/sdkman", "java", "17-tem")
            runCurrent()
            assertEquals(listOf("java:21-tem", "java:17-tem"), calls)
            assertTrue(controller.isLaunching("java", "21-tem"))
            assertTrue(controller.isLaunching("java", "17-tem"))

            gate21.complete(TerminalLaunchResult(false, "Terminal emulator unavailable"))
            gate17.complete(TerminalLaunchResult(true, "Opened Java 17"))
            runCurrent()
            assertFalse(controller.isLaunching("java", "21-tem"))
            assertFalse(controller.isLaunching("java", "17-tem"))
            assertEquals("Terminal emulator unavailable", controller.resultFor("java", "21-tem")?.message)
            assertEquals(true, controller.resultFor("java", "17-tem")?.launched)

            val retryGate = CompletableDeferred<TerminalLaunchResult>()
            gates["java:21-tem"] = retryGate
            controller.launch("/sdkman", "java", "21-tem")
            assertTrue(controller.isLaunching("java", "21-tem"))
            assertNull(controller.resultFor("java", "21-tem"), "Starting a retry must clear stale per-key failure messages")
            runCurrent()

            retryGate.complete(TerminalLaunchResult(true, "Opened Java 21"))
            runCurrent()
            assertEquals(TerminalLaunchResult(true, "Opened Java 21"), controller.resultFor("java", "21-tem"))

            val closeGate = CompletableDeferred<TerminalLaunchResult>()
            gates["gradle:9.0"] = closeGate
            controller.launch("/sdkman", "gradle", "9.0")
            runCurrent()
            assertTrue(controller.isLaunching("gradle", "9.0"))

            controller.close()
            closeGate.complete(TerminalLaunchResult(true, "Late completion"))
            runCurrent()
            assertFalse(controller.isLaunching("gradle", "9.0"))
            assertNull(controller.resultFor("gradle", "9.0"), "Closed controller must suppress late result publication")

            val callsBeforePostClose = calls.size
            controller.launch("/sdkman", "kotlin", "2.1.0")
            controller.launch("", "kotlin", "2.1.0")
            runCurrent()
            assertEquals(callsBeforePostClose, calls.size)
            assertNull(controller.resultFor("kotlin", "2.1.0"))
            assertTrue(backgroundScope.isActive)
        }

    @Test
    fun releaseNotesLaunchControllerHandlesPreDispatchCancellationConcurrencyRetryAndClose() =
        runTest {
            val calls = mutableListOf<String>()
            val gates = mutableMapOf<String, CompletableDeferred<Boolean>>()
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync")

                    override suspend fun openHttpsAsync(url: String): Boolean {
                        calls += url
                        return gates.getValue(url).await()
                    }
                }
            val gradleUpdate =
                CandidateUpdate(
                    candidate = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    currentVersion = "8.14",
                    targetVersion = "9.0",
                    state = StableTargetState.Missing,
                )
            val kotlinUpdate =
                CandidateUpdate(
                    candidate = "kotlin",
                    displayName = "Kotlin",
                    kind = CandidateKind.Sdk,
                    currentVersion = "2.0.0",
                    targetVersion = "2.1.0",
                    state = StableTargetState.Missing,
                )
            val gradleUrl = "https://docs.gradle.org/9.0/release-notes.html"
            val kotlinUrl = "https://kotlinlang.org/docs/whatsnew21.html"

            val cancelledBeforeDispatch = ReleaseNotesLaunchController(launcher, backgroundScope, launchDispatcher = null)
            cancelledBeforeDispatch.open(gradleUpdate, gradleUrl)
            assertTrue(cancelledBeforeDispatch.isOpening("gradle:9.0"))
            assertEquals(0, calls.size)
            cancelledBeforeDispatch.close()
            runCurrent()
            assertFalse(cancelledBeforeDispatch.isOpening("gradle:9.0"))
            assertEquals(0, calls.size)
            assertNull(cancelledBeforeDispatch.statusMessage)
            assertTrue(backgroundScope.isActive)

            val controller = ReleaseNotesLaunchController(launcher, backgroundScope, launchDispatcher = null)
            val gradleGate = CompletableDeferred<Boolean>()
            val kotlinGate = CompletableDeferred<Boolean>()
            gates[gradleUrl] = gradleGate
            gates[kotlinUrl] = kotlinGate

            controller.open(gradleUpdate, gradleUrl)
            controller.open(gradleUpdate, gradleUrl)
            controller.open(kotlinUpdate, kotlinUrl)
            runCurrent()
            assertEquals(listOf(gradleUrl, kotlinUrl), calls)
            assertTrue(controller.isOpening("gradle:9.0"))
            assertTrue(controller.isOpening("kotlin:2.1.0"))

            gradleGate.complete(false)
            runCurrent()
            assertFalse(controller.isOpening("gradle:9.0"))
            assertEquals("A browser could not be opened for the validated release-notes URL.", controller.statusMessage)

            val retryGate = CompletableDeferred<Boolean>()
            gates[gradleUrl] = retryGate
            controller.open(gradleUpdate, gradleUrl)
            assertTrue(controller.isOpening("gradle:9.0"))
            assertNull(controller.statusMessage, "Starting a retry must clear stale failure status")
            runCurrent()

            retryGate.complete(true)
            kotlinGate.complete(true)
            runCurrent()
            assertFalse(controller.isOpening("gradle:9.0"))
            assertFalse(controller.isOpening("kotlin:2.1.0"))
            assertEquals("Opened upstream release notes for Kotlin.", controller.statusMessage)

            val lateGate = CompletableDeferred<Boolean>()
            gates[gradleUrl] = lateGate
            controller.open(gradleUpdate, gradleUrl)
            runCurrent()
            assertTrue(controller.isOpening("gradle:9.0"))

            controller.close()
            lateGate.complete(false)
            runCurrent()
            assertFalse(controller.isOpening("gradle:9.0"))
            assertEquals(
                "Opened upstream release notes for Kotlin.",
                controller.statusMessage,
                "Closed controller must not publish late outcomes",
            )

            val callsBeforePostClose = calls.size
            controller.open(gradleUpdate, gradleUrl)
            runCurrent()
            assertEquals(callsBeforePostClose, calls.size)
            assertTrue(backgroundScope.isActive)
        }

    @Test
    fun cancelledPresenterWorkThrowingNonCancellationExceptionPublishesNoFailureState() =
        runTest {
            var terminalController: VersionTerminalLaunchController? = null
            val failingTerminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = error("Expected launchAsync")

                    override suspend fun launchAsync(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult {
                        terminalController?.close()
                        throw IllegalStateException("Terminal closed mid-flight")
                    }

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = TerminalLaunchResult(true, "Unused")
                }
            terminalController = VersionTerminalLaunchController(failingTerminal, backgroundScope, launchDispatcher = null)
            terminalController.launch("/sdkman", "java", "21-tem")
            runCurrent()
            assertFalse(terminalController.isLaunching("java", "21-tem"))
            assertNull(terminalController.resultFor("java", "21-tem"))
            assertNull(terminalController.lastResult)

            var notesController: ReleaseNotesLaunchController? = null
            val failingBrowser =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync")

                    override suspend fun openHttpsAsync(url: String): Boolean {
                        notesController?.close()
                        throw IllegalStateException("Browser process interrupted")
                    }
                }
            val gradleUpdate =
                CandidateUpdate(
                    candidate = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    currentVersion = "8.14",
                    targetVersion = "9.0",
                    state = StableTargetState.Missing,
                )
            notesController = ReleaseNotesLaunchController(failingBrowser, backgroundScope, launchDispatcher = null)
            notesController.open(gradleUpdate, "https://docs.gradle.org/9.0/release-notes.html")
            runCurrent()
            assertFalse(notesController.isOpening("gradle:9.0"))
            assertNull(notesController.statusMessage)
            assertFalse(notesController.state.value.statusIsError)

            val ports = MemoryRouteServices()
            var toolchainPresenter: ProjectToolchainPresenter? = null
            ports.chooseProject = {
                toolchainPresenter?.close()
                throw IllegalStateException("Chooser aborted after close")
            }
            toolchainPresenter = ProjectToolchainPresenter(ports.projects, backgroundScope)
            toolchainPresenter.chooseDocument()
            runCurrent()
            assertFalse(toolchainPresenter.state.value.busy)
            assertNull(toolchainPresenter.state.value.error)
        }
}
