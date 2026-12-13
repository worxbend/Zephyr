package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.MemoryRouteServices
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectWorkspacesPresenterTest {
    @Test
    fun launchUsesInjectedDispatcherAndTracksFailedLaunchKeys() =
        runTest {
            val ports = MemoryRouteServices()
            val launchDispatcher = StandardTestDispatcher(testScheduler)
            var launchResult = TerminalLaunchResult(launched = false, message = "Terminal unavailable")
            var launchCalls = 0
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = launchResult

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult {
                        launchCalls++
                        return launchResult
                    }
                }
            val reference = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val document = ProjectWorkspaceDocument(reference, "/tmp/a", ports.project)
            val presenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher)

            presenter.launch("/tmp/sdkman", document)
            assertEquals(0, launchCalls)
            runCurrent()

            assertEquals(1, launchCalls)
            assertEquals("Terminal unavailable", presenter.state.value.launchMessages[reference.sdkmanRcPath])
            assertEquals(setOf(reference.sdkmanRcPath), presenter.state.value.failedLaunchKeys)

            launchResult = TerminalLaunchResult(launched = true, message = "Opened terminal")
            presenter.launch("/tmp/sdkman", document)
            runCurrent()

            assertEquals("Opened terminal", presenter.state.value.launchMessages[reference.sdkmanRcPath])
            assertTrue(
                presenter.state.value.failedLaunchKeys
                    .isEmpty(),
            )
            presenter.close()
        }

    @Test
    fun pinClearsPreviousPinErrorAndEnforcesAtomicSingleFlight() =
        runTest {
            val ports = MemoryRouteServices()
            val gate = CompletableDeferred<Unit>()
            var chooseCalls = 0
            var failChoose = true
            val selectedRef = ProjectWorkspaceReference("/tmp/new/.sdkmanrc", "New Project")
            val selectedDoc = ProjectWorkspaceDocument(selectedRef, "/tmp/new", ports.project)
            val service =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument? {
                        chooseCalls++
                        gate.await()
                        if (failChoose) error("Chooser failed")
                        return selectedDoc
                    }
                }
            val presenter =
                ProjectWorkspacesPresenter(
                    service = service,
                    terminal = ports.terminal,
                    parentScope = backgroundScope,
                    launchDispatcher = StandardTestDispatcher(testScheduler),
                )

            var settings = AppSettings()
            presenter.pin { transform -> settings = transform(settings) }
            presenter.pin { transform -> settings = transform(settings) }
            runCurrent()
            assertEquals(1, chooseCalls)
            assertTrue(presenter.state.value.pinning)

            gate.complete(Unit)
            runCurrent()
            assertFalse(presenter.state.value.pinning)
            assertEquals(
                "Chooser failed",
                presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY],
            )
            assertTrue(ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY in presenter.state.value.failedLaunchKeys)

            failChoose = false
            presenter.pin { transform -> settings = transform(settings) }
            assertEquals(null, presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY])
            assertFalse(ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY in presenter.state.value.failedLaunchKeys)
            runCurrent()

            assertEquals(listOf(selectedRef), settings.projectWorkspaces)
            assertEquals(selectedDoc, presenter.state.value.documents[selectedRef.sdkmanRcPath])
            assertEquals(null, presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY])
            presenter.close()
        }

    @Test
    fun refreshPrunesStaleLaunchMessagesAndFailuresForRemovedWorkspaces() =
        runTest {
            val ports = MemoryRouteServices()
            val retainedRef = ProjectWorkspaceReference("/tmp/keep/.sdkmanrc", "Keep")
            val removedRef = ProjectWorkspaceReference("/tmp/drop/.sdkmanrc", "Drop")
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = TerminalLaunchResult(false, "Failed")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = TerminalLaunchResult(false, "Failed in $workingDirectory")
                }
            val presenter =
                ProjectWorkspacesPresenter(
                    service = ports.projects,
                    terminal = terminal,
                    parentScope = backgroundScope,
                    launchDispatcher = StandardTestDispatcher(testScheduler),
                )
            val doc = SdkmanRcDocument(".sdkmanrc", listOf(InstallTarget("gradle", "9.0")), emptyList())
            presenter.launch("/tmp/sdkman", ProjectWorkspaceDocument(retainedRef, "/tmp/keep", doc))
            presenter.launch("/tmp/sdkman", ProjectWorkspaceDocument(removedRef, "/tmp/drop", doc))
            runCurrent()
            assertEquals(setOf(retainedRef.sdkmanRcPath, removedRef.sdkmanRcPath), presenter.state.value.launchMessages.keys)
            assertEquals(setOf(retainedRef.sdkmanRcPath, removedRef.sdkmanRcPath), presenter.state.value.failedLaunchKeys)

            presenter.refresh(listOf(retainedRef))
            runCurrent()

            assertEquals(setOf(retainedRef.sdkmanRcPath), presenter.state.value.launchMessages.keys)
            assertEquals(setOf(retainedRef.sdkmanRcPath), presenter.state.value.failedLaunchKeys)
            presenter.close()
        }

    @Test
    fun launchGatesConcurrentSpawnsPerWorkspaceKeyAndAllowsDistinctWorkspaces() =
        runTest {
            val ports = MemoryRouteServices()
            val launchDispatcher = StandardTestDispatcher(testScheduler)
            val firstRef = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val secondRef = ProjectWorkspaceReference("/tmp/b/.sdkmanrc", "Project B")
            val firstDoc = ProjectWorkspaceDocument(firstRef, "/tmp/a", ports.project)
            val secondDoc = ProjectWorkspaceDocument(secondRef, "/tmp/b", ports.project)
            val launchedDirs = mutableListOf<String>()
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = TerminalLaunchResult(true, "Opened")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult {
                        launchedDirs += workingDirectory
                        return TerminalLaunchResult(true, "Opened $workingDirectory")
                    }
                }
            val presenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher)

            presenter.launch("/tmp/sdkman", firstDoc)
            presenter.launch("/tmp/sdkman", firstDoc)
            presenter.launch("/tmp/sdkman", secondDoc)
            runCurrent()

            assertEquals(listOf("/tmp/a", "/tmp/b"), launchedDirs)

            presenter.launch("/tmp/sdkman", firstDoc)
            runCurrent()
            assertEquals(listOf("/tmp/a", "/tmp/b", "/tmp/a"), launchedDirs)
            presenter.close()
        }

    @Test
    fun inFlightLaunchIgnoresWriteAfterWorkspaceIsRemovedByRefresh() =
        runTest {
            val ports = MemoryRouteServices()
            val launchDispatcher = StandardTestDispatcher(testScheduler)
            val retainedRef = ProjectWorkspaceReference("/tmp/keep/.sdkmanrc", "Keep")
            val removedRef = ProjectWorkspaceReference("/tmp/drop/.sdkmanrc", "Drop")
            val removedDoc = ProjectWorkspaceDocument(removedRef, "/tmp/drop", ports.project)
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = TerminalLaunchResult(false, "Failed")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = TerminalLaunchResult(false, "Failed in $workingDirectory")
                }
            val presenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher)

            presenter.launch("/tmp/sdkman", removedDoc)
            presenter.refresh(listOf(retainedRef))
            runCurrent()

            assertFalse(removedRef.sdkmanRcPath in presenter.state.value.launchMessages)
            assertFalse(removedRef.sdkmanRcPath in presenter.state.value.failedLaunchKeys)
            presenter.close()
        }

    @Test
    fun pinDoesNotMutateSettingsWhenClosedBeforeChooseWorkspaceReturns() =
        runTest {
            val ports = MemoryRouteServices()
            val selectedRef = ProjectWorkspaceReference("/tmp/new/.sdkmanrc", "New Project")
            val selectedDoc = ProjectWorkspaceDocument(selectedRef, "/tmp/new", ports.project)
            var presenter: ProjectWorkspacesPresenter? = null
            val service =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument? {
                        presenter?.close()
                        return selectedDoc
                    }
                }
            presenter =
                ProjectWorkspacesPresenter(
                    service = service,
                    terminal = ports.terminal,
                    parentScope = backgroundScope,
                    launchDispatcher = StandardTestDispatcher(testScheduler),
                )

            var settingsMutated = false
            presenter.pin { _ ->
                settingsMutated = true
            }
            runCurrent()

            assertFalse(settingsMutated)
            assertFalse(presenter.state.value.pinning)
        }
}
