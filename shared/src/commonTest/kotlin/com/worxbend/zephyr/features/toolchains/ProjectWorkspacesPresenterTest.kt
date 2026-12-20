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

    @Test
    fun launchUsesAsyncPortAndTracksLaunchingKeysAcrossInFlightAndCompletion() =
        runTest {
            val ports = MemoryRouteServices()
            val firstRef = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val secondRef = ProjectWorkspaceReference("/tmp/b/.sdkmanrc", "Project B")
            val firstDoc = ProjectWorkspaceDocument(firstRef, "/tmp/a", ports.project)
            val secondDoc = ProjectWorkspaceDocument(secondRef, "/tmp/b", ports.project)
            val firstGate = CompletableDeferred<TerminalLaunchResult>()
            val secondGate = CompletableDeferred<TerminalLaunchResult>()
            var syncCalls = 0
            var asyncCalls = 0
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult {
                        syncCalls++
                        return TerminalLaunchResult(true, "sync")
                    }

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult {
                        syncCalls++
                        return TerminalLaunchResult(true, "sync")
                    }

                    override suspend fun launchWorkspaceAsync(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult {
                        asyncCalls++
                        return if (workingDirectory == "/tmp/a") firstGate.await() else secondGate.await()
                    }
                }
            val presenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher = null)

            presenter.launch("/tmp/sdkman", firstDoc)
            assertEquals(setOf(firstRef.sdkmanRcPath), presenter.state.value.launchingKeys)
            presenter.launch("/tmp/sdkman", firstDoc)
            presenter.launch("/tmp/sdkman", secondDoc)
            assertEquals(setOf(firstRef.sdkmanRcPath, secondRef.sdkmanRcPath), presenter.state.value.launchingKeys)
            runCurrent()
            assertEquals(0, syncCalls)
            assertEquals(2, asyncCalls)
            assertEquals(setOf(firstRef.sdkmanRcPath, secondRef.sdkmanRcPath), presenter.state.value.launchingKeys)

            firstGate.complete(TerminalLaunchResult(launched = true, message = "Opened A"))
            runCurrent()
            assertEquals(setOf(secondRef.sdkmanRcPath), presenter.state.value.launchingKeys)
            assertEquals("Opened A", presenter.state.value.launchMessages[firstRef.sdkmanRcPath])

            secondGate.complete(TerminalLaunchResult(launched = false, message = "Failed B"))
            runCurrent()
            assertTrue(
                presenter.state.value.launchingKeys
                    .isEmpty(),
            )
            assertEquals("Failed B", presenter.state.value.launchMessages[secondRef.sdkmanRcPath])
            assertEquals(setOf(secondRef.sdkmanRcPath), presenter.state.value.failedLaunchKeys)
            presenter.close()
        }

    @Test
    fun preDispatchCancellationClearsLoadingPinningAndLaunchingKeys() =
        runTest {
            val ports = MemoryRouteServices()
            var reads = 0
            var launches = 0
            ports.readWorkspace = { reference ->
                reads++
                ProjectWorkspaceDocument(reference, "/tmp/a", ports.project)
            }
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
                        launches++
                        return TerminalLaunchResult(true, "Opened")
                    }
                }
            val ref = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val doc = ProjectWorkspaceDocument(ref, "/tmp/a", ports.project)

            val refreshPresenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher = null)
            refreshPresenter.refresh(listOf(ref))
            assertTrue(refreshPresenter.state.value.loading)
            refreshPresenter.close()
            runCurrent()
            assertEquals(0, reads)
            assertFalse(refreshPresenter.state.value.loading)
            refreshPresenter.refresh(listOf(ref))
            assertFalse(refreshPresenter.state.value.loading)

            val pinPresenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher = null)
            pinPresenter.pin {}
            assertTrue(pinPresenter.state.value.pinning)
            pinPresenter.close()
            runCurrent()
            assertFalse(pinPresenter.state.value.pinning)
            pinPresenter.pin {}
            assertFalse(pinPresenter.state.value.pinning)

            val launchPresenter = ProjectWorkspacesPresenter(ports.projects, terminal, backgroundScope, launchDispatcher = null)
            launchPresenter.launch("/tmp/sdkman", doc)
            assertEquals(setOf(ref.sdkmanRcPath), launchPresenter.state.value.launchingKeys)
            launchPresenter.close()
            runCurrent()
            assertEquals(0, launches)
            assertTrue(
                launchPresenter.state.value.launchingKeys
                    .isEmpty(),
            )
            launchPresenter.launch("/tmp/sdkman", doc)
            assertTrue(
                launchPresenter.state.value.launchingKeys
                    .isEmpty(),
            )
        }

    @Test
    fun blankExceptionMessagesUseFallbackErrorsAcrossRefreshPinAndLaunch() =
        runTest {
            val ports = MemoryRouteServices()
            val ref = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val doc = ProjectWorkspaceDocument(ref, "/tmp/a", ports.project)
            val service =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument =
                        throw IllegalStateException("   ")

                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument = throw IllegalStateException("   ")
                }
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = throw IllegalStateException("   ")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = throw IllegalStateException("   ")

                    override suspend fun launchWorkspaceAsync(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = throw IllegalStateException("   ")
                }
            val presenter = ProjectWorkspacesPresenter(service, terminal, backgroundScope, launchDispatcher = null)

            presenter.refresh(listOf(ref))
            runCurrent()
            assertEquals("The project .sdkmanrc could not be read safely.", presenter.state.value.errors[ref.sdkmanRcPath])

            presenter.pin {}
            runCurrent()
            assertEquals(
                "Unable to pin the selected .sdkmanrc.",
                presenter.state.value.launchMessages[ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY],
            )

            presenter.launch("/tmp/sdkman", doc)
            runCurrent()
            assertEquals("Unable to open scoped terminal.", presenter.state.value.launchMessages[ref.sdkmanRcPath])
            presenter.close()
        }

    @Test
    fun removingNewlyPinnedWorkspaceDuringCancelledPostPinRefreshDoesNotResurrectIt() =
        runTest {
            val ports = MemoryRouteServices()
            val existingRef = ProjectWorkspaceReference("/tmp/existing/.sdkmanrc", "Existing")
            val pinnedRef = ProjectWorkspaceReference("/tmp/pinned/.sdkmanrc", "Pinned")
            val existingDoc = ProjectWorkspaceDocument(existingRef, "/tmp/existing", ports.project)
            val pinnedDoc = ProjectWorkspaceDocument(pinnedRef, "/tmp/pinned", ports.project)
            var postPinReadGate: CompletableDeferred<Unit>? = null
            var readCount = 0
            val service =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument = pinnedDoc

                    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument {
                        readCount++
                        if (reference == existingRef) {
                            postPinReadGate?.await()
                            return existingDoc
                        }
                        return ProjectWorkspaceDocument(reference, "/tmp/other", ports.project)
                    }
                }
            val presenter =
                ProjectWorkspacesPresenter(
                    service = service,
                    terminal = ports.terminal,
                    parentScope = backgroundScope,
                    launchDispatcher = StandardTestDispatcher(testScheduler),
                )
            var settings = AppSettings(projectWorkspaces = listOf(existingRef))

            presenter.refresh(settings.projectWorkspaces)
            runCurrent()
            assertEquals(setOf(existingRef.sdkmanRcPath), presenter.state.value.documents.keys)

            presenter.pin { transform -> settings = transform(settings) }
            runCurrent()
            assertEquals(setOf(existingRef.sdkmanRcPath, pinnedRef.sdkmanRcPath), presenter.state.value.documents.keys)
            assertEquals(listOf(existingRef, pinnedRef), settings.projectWorkspaces)

            val gate = CompletableDeferred<Unit>()
            postPinReadGate = gate
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()
            assertTrue(presenter.state.value.loading)

            // Delete the newly pinned workspace while its post-pin refresh is still suspended.
            postPinReadGate = null
            presenter.remove(pinnedRef.sdkmanRcPath) { transform -> settings = transform(settings) }
            assertEquals(listOf(existingRef), settings.projectWorkspaces)

            presenter.refresh(settings.projectWorkspaces)
            gate.complete(Unit)
            runCurrent()

            assertEquals(setOf(existingRef.sdkmanRcPath), presenter.state.value.documents.keys)
            assertFalse(pinnedRef.sdkmanRcPath in presenter.state.value.documents)

            // Even if settings removes the pin without calling remove(), reusedPin clearance prevents resurrection.
            presenter.pin { transform -> settings = transform(settings) }
            runCurrent()
            assertTrue(pinnedRef.sdkmanRcPath in presenter.state.value.documents)

            val secondGate = CompletableDeferred<Unit>()
            postPinReadGate = secondGate
            presenter.refresh(settings.projectWorkspaces)
            runCurrent()

            postPinReadGate = null
            presenter.refresh(listOf(existingRef))
            secondGate.complete(Unit)
            runCurrent()

            assertEquals(setOf(existingRef.sdkmanRcPath), presenter.state.value.documents.keys)
            assertFalse(pinnedRef.sdkmanRcPath in presenter.state.value.documents)
            assertTrue(readCount >= 3)
            presenter.close()
        }

    @Test
    fun prePinRefreshPreservesLaunchFeedbackAndActiveKeyForCarriedPin() =
        runTest {
            val ports = MemoryRouteServices()
            val existingRef = ProjectWorkspaceReference("/tmp/existing/.sdkmanrc", "Existing")
            val pinnedRef = ProjectWorkspaceReference("/tmp/pinned/.sdkmanrc", "Pinned")
            val existingDoc = ProjectWorkspaceDocument(existingRef, "/tmp/existing", ports.project)
            val pinnedDoc = ProjectWorkspaceDocument(pinnedRef, "/tmp/pinned", ports.project)
            var launchAttempt = 0
            val secondLaunchGate = CompletableDeferred<TerminalLaunchResult>()
            val service =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument = pinnedDoc

                    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument =
                        if (reference == existingRef) existingDoc else pinnedDoc
                }
            val terminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = TerminalLaunchResult(false, "Unused")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = error("Expected launchWorkspaceAsync")

                    override suspend fun launchWorkspaceAsync(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult =
                        when (++launchAttempt) {
                            1 -> TerminalLaunchResult(launched = false, message = "First launch failed")
                            else -> secondLaunchGate.await()
                        }
                }
            val presenter =
                ProjectWorkspacesPresenter(
                    service = service,
                    terminal = terminal,
                    parentScope = backgroundScope,
                    launchDispatcher = StandardTestDispatcher(testScheduler),
                )

            presenter.refresh(listOf(existingRef))
            runCurrent()

            var settings = AppSettings(projectWorkspaces = listOf(existingRef))
            presenter.pin { transform -> settings = transform(settings) }
            runCurrent()
            assertTrue(pinnedRef.sdkmanRcPath in presenter.state.value.documents)

            // Launch fails before stale pre-pin refresh completes.
            presenter.launch("/tmp/sdkman", pinnedDoc)
            runCurrent()
            assertEquals("First launch failed", presenter.state.value.launchMessages[pinnedRef.sdkmanRcPath])
            assertEquals(setOf(pinnedRef.sdkmanRcPath), presenter.state.value.failedLaunchKeys)

            // Stale pre-pin refresh completes with only [existingRef]: carriedPin must preserve document and launch feedback.
            presenter.refresh(listOf(existingRef))
            runCurrent()
            assertEquals(setOf(existingRef.sdkmanRcPath, pinnedRef.sdkmanRcPath), presenter.state.value.documents.keys)
            assertEquals("First launch failed", presenter.state.value.launchMessages[pinnedRef.sdkmanRcPath])
            assertEquals(setOf(pinnedRef.sdkmanRcPath), presenter.state.value.failedLaunchKeys)

            // A second launch completing after the pre-pin refresh must still be accepted by activeWorkspaces.
            presenter.launch("/tmp/sdkman", pinnedDoc)
            runCurrent()
            presenter.refresh(listOf(existingRef))
            runCurrent()
            secondLaunchGate.complete(TerminalLaunchResult(launched = true, message = "Opened pinned terminal"))
            runCurrent()

            assertEquals("Opened pinned terminal", presenter.state.value.launchMessages[pinnedRef.sdkmanRcPath])
            assertTrue(
                presenter.state.value.failedLaunchKeys
                    .isEmpty(),
            )
            presenter.close()
        }

    @Test
    fun cancelledRefreshPinAndLaunchThrowingNonCancellationExceptionPublishNoFailureState() =
        runTest {
            val ports = MemoryRouteServices()
            val ref = ProjectWorkspaceReference("/tmp/a/.sdkmanrc", "Project A")
            val doc = ProjectWorkspaceDocument(ref, "/tmp/a", ports.project)

            var refreshPresenter: ProjectWorkspacesPresenter? = null
            val refreshService =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument {
                        refreshPresenter?.close()
                        throw IllegalStateException("Workspace stream closed")
                    }
                }
            refreshPresenter = ProjectWorkspacesPresenter(refreshService, ports.terminal, backgroundScope, launchDispatcher = null)
            refreshPresenter.refresh(listOf(ref))
            runCurrent()
            assertFalse(refreshPresenter.state.value.loading)
            assertTrue(
                refreshPresenter.state.value.errors
                    .isEmpty(),
            )

            var pinPresenter: ProjectWorkspacesPresenter? = null
            val pinService =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument {
                        pinPresenter?.close()
                        throw IllegalStateException("Dialog closed")
                    }
                }
            pinPresenter = ProjectWorkspacesPresenter(pinService, ports.terminal, backgroundScope, launchDispatcher = null)
            pinPresenter.pin {}
            runCurrent()
            assertFalse(pinPresenter.state.value.pinning)
            assertTrue(
                pinPresenter.state.value.launchMessages
                    .isEmpty(),
            )
            assertTrue(
                pinPresenter.state.value.failedLaunchKeys
                    .isEmpty(),
            )

            var launchPresenter: ProjectWorkspacesPresenter? = null
            val failingTerminal =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ) = error("Unused")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ) = error("Expected launchWorkspaceAsync")

                    override suspend fun launchWorkspaceAsync(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult {
                        launchPresenter?.close()
                        throw IllegalStateException("Terminal closed")
                    }
                }
            launchPresenter = ProjectWorkspacesPresenter(ports.projects, failingTerminal, backgroundScope, launchDispatcher = null)
            launchPresenter.launch("/tmp/sdkman", doc)
            runCurrent()
            assertTrue(
                launchPresenter.state.value.launchingKeys
                    .isEmpty(),
            )
            assertTrue(
                launchPresenter.state.value.launchMessages
                    .isEmpty(),
            )
            assertTrue(
                launchPresenter.state.value.failedLaunchKeys
                    .isEmpty(),
            )
        }
}
