package com.worxbend.zephyr

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.dragAndDrop
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.actions.ZephyrActionIds
import com.worxbend.zephyr.actions.ZephyrActionRequest
import com.worxbend.zephyr.data.BrowserLauncher
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.SnapshotRestoreProgress
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.MAX_NAVIGATION_WIDTH_DP
import com.worxbend.zephyr.settings.MIN_NAVIGATION_WIDTH_DP
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.TextScale
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ZephyrShellUiTest {
    private val repositoryCalls = RepositoryCallLog()

    @AfterTest
    fun repositoryDoublesReceiveOnlyExpectedCalls() {
        assertEquals(emptyList(), repositoryCalls.unexpectedCalls)
    }

    @Test
    fun sidebarResizeHandleSupportsConsecutiveDragsWithoutStaleState() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            var latestSettings = AppSettings()
            try {
                setContent {
                    var settings by remember { mutableStateOf(AppSettings()) }
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = memoryReady().copy(route = ZephyrRoute.About),
                                viewModel = viewModel,
                                settings = settings,
                                onSettingsChange = { transform ->
                                    settings = transform(settings)
                                    latestSettings = settings
                                },
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                val handle = onNodeWithContentDescription("Resize navigation sidebar")
                handle.assertExists()
                onNodeWithText("Installed").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
                onNodeWithText("Installed").performClick()
                onNodeWithText("Installed").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
                handle.performMouseInput {
                    dragAndDrop(center, center + Offset(40f, 0f))
                }
                waitForIdle()
                val afterFirstDrag = latestSettings.navigationWidthDp
                assertTrue(afterFirstDrag > 240, "Expected first drag to widen sidebar beyond default, got $afterFirstDrag")

                handle.performMouseInput {
                    dragAndDrop(center, center + Offset(35f, 0f))
                }
                waitForIdle()
                val afterSecondDrag = latestSettings.navigationWidthDp
                assertTrue(
                    afterSecondDrag > afterFirstDrag + 10,
                    "Expected second drag to accumulate on updated width ($afterFirstDrag -> $afterSecondDrag)",
                )
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun globalSearchDialogSwitchesModesWithShortcutsAndActivatesOnNumPadEnter() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            var selected: GlobalSearchTarget? = null
            var mode by mutableStateOf(SearchOverlayMode.GlobalSearch)
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    GlobalSearchDialog(
                        state = memoryReady(),
                        mode = mode,
                        onDismiss = {},
                        onSelect = { selected = it },
                        onSwitchMode = { mode = it },
                    )
                }
            }
            onNodeWithText("Search Zephyr").assertExists()

            onNode(hasSetTextAction()).performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    withKeyDown(Key.AltLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.P)
                        }
                    }
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.GlobalSearch, mode, "AltGr / Ctrl+Alt chord must not switch search mode")
            onNodeWithText("Search Zephyr").assertExists()

            onNode(hasSetTextAction()).performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    withKeyDown(Key.ShiftLeft) {
                        pressKey(Key.P)
                    }
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.CommandPalette, mode)
            onNodeWithText("Command palette").assertExists()

            onNode(hasSetTextAction()).performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    pressKey(Key.K)
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.GlobalSearch, mode)
            onNodeWithText("Search Zephyr").assertExists()

            onNode(hasSetTextAction()).performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    withKeyDown(Key.AltLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.P)
                        }
                    }
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.GlobalSearch, mode, "AltGr / Ctrl+Alt chord must not switch search mode")
            onNodeWithText("Search Zephyr").assertExists()

            onNode(hasSetTextAction()).performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    withKeyDown(Key.ShiftLeft) {
                        pressKey(Key.P)
                    }
                }
            }
            waitForIdle()
            onNode(hasSetTextAction()).performKeyInput {
                pressKey(Key.NumPadEnter)
            }
            waitForIdle()
            assertNotNull(selected, "Expected NumPadEnter to activate the selected search target")
        }

    @Test
    fun activityCenterPanelDismissesOnEscapeAndOutsideScrimClick() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            var closeCount = 0
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    ActivityCenterPanel(
                        state =
                            memoryReady().copy(
                                activityCenterOpen = true,
                                activityEvents = listOf(ActivityEvent(1L, 1_000L, ActivitySeverity.Info, "Synced state")),
                            ),
                        onDismissEvent = {},
                        onAction = {},
                        onClose = { closeCount++ },
                    )
                }
            }
            onNodeWithText("Synced state").assertExists()
            onRoot().performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(1, closeCount)

            onNodeWithContentDescription("Close activity panel").performClick()
            waitForIdle()
            assertEquals(2, closeCount)
        }

    @Test
    fun activityCenterKeepsFocusInPanelAfterKeyboardDismissSoEscapeStillCloses() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            var closeCount = 0
            var events by mutableStateOf(listOf(ActivityEvent(1L, 1_000L, ActivitySeverity.Info, "Synced state")))
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    ActivityCenterPanel(
                        state = memoryReady().copy(activityCenterOpen = true, activityEvents = events),
                        onDismissEvent = { id ->
                            events = events.map { if (it.id == id) it.copy(acknowledged = true) else it }
                        },
                        onAction = {},
                        onClose = { closeCount++ },
                    )
                }
            }
            waitForIdle()
            val dismiss = onNodeWithText("Dismiss")
            dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            dismiss.assertIsFocused()

            onRoot().performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithText("Dismiss").assertDoesNotExist()
            onNodeWithText("Close").assertIsFocused()

            onRoot().performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(1, closeCount, "Escape must still close the panel after the focused Dismiss button disappears")
        }

    @Test
    fun focusedMessageOverlayIsNotAutoDismissedAndReportsKeyboardDismissal() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            mainClock.autoAdvance = false
            val dismissed = mutableListOf<Long>()
            var dismissedWhileFocused = 0
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    Column {
                        Box(Modifier.testTag("elsewhere").size(10.dp).focusable())
                        MessageOverlay(
                            model = MessageOverlayModel(eventId = 5L, severity = ActivitySeverity.Info, message = "Settings saved"),
                            onDismiss = { dismissed += it },
                            onAction = {},
                            onDismissedWhileFocused = { dismissedWhileFocused++ },
                        )
                    }
                }
            }
            mainClock.advanceTimeByFrame()
            val dismiss = onNodeWithText("Dismiss")
            dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
            mainClock.advanceTimeByFrame()
            dismiss.assertIsFocused()

            mainClock.advanceTimeBy(15_000)
            assertTrue(dismissed.isEmpty(), "A focused toast must stay until the user acts on it")

            onNodeWithTag("elsewhere").performSemanticsAction(SemanticsActions.RequestFocus)
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(9_000)
            assertTrue(dismissed.isEmpty(), "Moving focus away must restart the full 10-second timer")
            mainClock.advanceTimeBy(2_000)
            assertEquals(listOf(5L), dismissed)
            assertEquals(0, dismissedWhileFocused, "An unfocused auto-dismiss must not move focus")

            dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
            mainClock.advanceTimeByFrame()
            onRoot().performKeyInput { pressKey(Key.Enter) }
            mainClock.advanceTimeByFrame()
            assertEquals(listOf(5L, 5L), dismissed)
            assertEquals(1, dismissedWhileFocused)
        }

    @Test
    fun dismissingFocusedToastReturnsFocusToShellSoShortcutsKeepWorking() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()
                runOnIdle { viewModel.refreshIntegrity() }
                waitForIdle()

                val dismiss = onNodeWithText("Dismiss")
                dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                dismiss.assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Enter) }
                waitForIdle()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun toolbarButtonDetailDotIsDecorative() =
        runDesktopComposeUiTest(width = 600, height = 200) {
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    ZephyrToolbarButton(label = "Vendor", onClick = {}, detail = "all")
                }
            }
            waitForIdle()
            onNode(hasText("Vendor") and hasText("all")).assertHasClickAction()
            onAllNodesWithContentDescription("In progress status", useUnmergedTree = true).assertCountEquals(0)
        }

    @Test
    fun settingsToggleExposesItsLabelAsTheSwitchName() =
        runDesktopComposeUiTest(width = 600, height = 200) {
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    ZephyrToggle(checked = false, onCheckedChange = {}, label = "Show SDKMAN home path")
                }
            }
            waitForIdle()
            onNodeWithContentDescription("Show SDKMAN home path")
                .assertExists()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        }

    @Test
    fun messageOverlayRestartsAutoDismissTimerForConsecutiveLegacyMessages() =
        runDesktopComposeUiTest {
            mainClock.autoAdvance = false
            var state by mutableStateOf(memoryReady().copy(lastOutcome = "First legacy message"))
            val dismissed = mutableListOf<Pair<String, Long>>()
            var callbackVersion by mutableStateOf("v1")
            setContent {
                val version = callbackVersion
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    MessageOverlay(
                        state = state,
                        onDismiss = { id -> dismissed += version to id },
                        onAction = {},
                    )
                }
            }
            mainClock.advanceTimeByFrame()
            onNodeWithText("First legacy message").assertExists()

            mainClock.advanceTimeBy(8_000)
            assertTrue(dismissed.isEmpty(), "First message should not dismiss after 8 seconds")

            state = state.copy(lastOutcome = "Second legacy message")
            callbackVersion = "v2"
            mainClock.advanceTimeByFrame()
            onNodeWithText("Second legacy message").assertExists()

            mainClock.advanceTimeBy(3_000)
            assertTrue(
                dismissed.isEmpty(),
                "Second legacy message must restart the 10-second timer instead of dismissing at 11s total",
            )

            mainClock.advanceTimeBy(7_500)
            assertEquals(listOf("v2" to LEGACY_MESSAGE_EVENT_ID), dismissed)
        }

    @Test
    fun compactToolbarOverflowPreservesUnreadActivityCount() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state =
                                    memoryReady().copy(
                                        route = ZephyrRoute.About,
                                        activityEvents =
                                            listOf(
                                                ActivityEvent(1L, 1_000L, ActivitySeverity.Info, "First unread"),
                                                ActivityEvent(2L, 2_000L, ActivitySeverity.Warning, "Second unread"),
                                            ),
                                    ),
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                val overflow = onNodeWithContentDescription("More actions, 2 unread")
                overflow.assertExists().performClick()
                onNodeWithText("Activity (2 unread)").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun busyLabelAndBusyOverlayCoverAllLongRunningOperationsWithPoliteLiveRegion() =
        runDesktopComposeUiTest {
            val journalState = memoryReady().copy(journalExportInProgress = true)
            assertEquals("Exporting operation journal", journalState.busyLabel())

            val snapshotState =
                memoryReady().copy(
                    snapshotRestoreProgress =
                        listOf(
                            SnapshotRestoreProgress(
                                command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.0"),
                                status = BatchItemStatus.Running,
                            ),
                        ),
                )
            assertEquals("Restoring snapshot step 1 of 1", snapshotState.busyLabel())

            val skippedStepState =
                memoryReady().copy(
                    snapshotRestoreProgress =
                        listOf(
                            BatchItemStatus.Succeeded,
                            BatchItemStatus.Skipped,
                            BatchItemStatus.Running,
                            BatchItemStatus.Pending,
                        ).mapIndexed { index, status ->
                            SnapshotRestoreProgress(
                                command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "sdk-$index", "1.$index"),
                                status = status,
                            )
                        },
                )
            assertEquals("Restoring snapshot step 3 of 4", skippedStepState.busyLabel())

            val updateState =
                memoryReady().copy(
                    updateActivationProgress =
                        listOf(
                            SnapshotRestoreProgress(
                                command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "kotlin", "2.1.0"),
                                status = BatchItemStatus.Succeeded,
                            ),
                            SnapshotRestoreProgress(
                                command = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.1.0"),
                                status = BatchItemStatus.Running,
                            ),
                        ),
                )
            assertEquals("Activating update step 2 of 2", updateState.busyLabel())

            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    BusyOverlay(updateState)
                }
            }
            onNodeWithText("Activating update step 2 of 2").assertExists()
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
        }

    @Test
    fun accessibilitySemanticsCoverAccordionNavigationGroupAndPackageTableStar() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val ports = MemoryRouteServices()
            var collapsed by mutableStateOf(true)
            var favorite by mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Column {
                            AccordionHeader(
                                title = "Vendors",
                                count = 2,
                                collapsed = collapsed,
                                onClick = { collapsed = !collapsed },
                            )
                            Badge("Healthy", BadgeTone.Success)
                            PackageTable(
                                packages =
                                    listOf(
                                        CandidateCatalogItem(
                                            name = "gradle",
                                            displayName = "Gradle",
                                            kind = CandidateKind.Sdk,
                                            description = "Build tool",
                                            stableVersion = "9.0",
                                            websiteUrl = null,
                                            isInstalled = false,
                                        ),
                                    ),
                                favoriteCandidates = if (favorite) setOf("gradle") else emptySet(),
                                onFavoriteChange = { _, next -> favorite = next },
                                onOpen = {},
                            )
                        }
                    }
                }
            }
            onNodeWithText("Vendors").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            onNodeWithText("Vendors").performClick()
            onNodeWithText("Vendors").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
            onNodeWithText("Healthy").assertExists()

            onNodeWithContentDescription("Add Gradle to favorites").assertExists().performClick()
            onNodeWithContentDescription("Remove Gradle from favorites").assertExists()
        }

    @Test
    fun shellRootShortcutsWorkWithoutPriorChildFocusExcludeAltGrAndRestoreFocusAfterOverlays() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.AltLeft) {
                            pressKey(Key.K)
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNode(hasText("Search Zephyr") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()

                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.H)
                        }
                    }
                }
                waitForIdle()
                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)

                runOnIdle { viewModel.toggleActivityCenter() }
                waitForIdle()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                assertFalse((viewModel.state.value as ZephyrUiState.Ready).activityCenterOpen)

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun narrowDrawerDismissesWhenOpeningSearchOrExecutingShortcutNavigation() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onNodeWithContentDescription("Search / commands (Ctrl/⌘ K)").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                onNodeWithText("Search Zephyr").assertExists()

                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onAllNodes(isRoot())[0].performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.H)
                        }
                    }
                }
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun accessibilitySemanticsHideDecorativeGlyphsAndMarkDialogHeadings() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val ports = MemoryRouteServices()
            var query by mutableStateOf("gradle")
            var favorite by mutableStateOf(false)
            var showDialog by mutableStateOf(false)
            val gradleItem =
                CandidateCatalogItem(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    description = "Build tool",
                    stableVersion = "9.0",
                    websiteUrl = null,
                    isInstalled = false,
                )
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Column {
                            SearchField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = "Search",
                            )
                            AccordionHeader(
                                title = "Vendors",
                                count = 2,
                                collapsed = true,
                                onClick = {},
                            )
                            PackageCard(
                                item = gradleItem,
                                isFavorite = favorite,
                                onToggleFavorite = { favorite = !favorite },
                                onClick = {},
                            )
                            EmptyState("Nothing here", "Empty detail")
                            if (showDialog) {
                                TransactionPreviewDialog(
                                    transaction = SdkmanTransaction.RefreshMetadata,
                                    onConfirm = {},
                                    onDismiss = { showDialog = false },
                                )
                            }
                        }
                    }
                }
            }
            onNodeWithText("×").assertDoesNotExist()
            onNodeWithText("›").assertDoesNotExist()
            onNodeWithText("○").assertDoesNotExist()
            onNodeWithText("☆").assertDoesNotExist()
            onNodeWithContentDescription("Clear search").assertExists().performClick()
            runOnIdle { assertEquals("", query) }
            onNodeWithContentDescription("Add Gradle to favorites").assertExists().performClick()
            onNodeWithContentDescription("Remove Gradle from favorites").assertExists()
            onNodeWithText("★").assertDoesNotExist()
            runOnIdle { showDialog = true }
            onNode(
                hasText(SdkmanTransaction.RefreshMetadata.title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
            ).assertExists()
        }

    @Test
    fun narrowDrawerAndActivityOverlayIsolateBackgroundFocusAndRestoreShellFocus() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                repeat(8) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onNodeWithContentDescription("Open navigation").assertIsNotFocused()
                    onNodeWithContentDescription("Search / commands (Ctrl/⌘ K)").assertIsNotFocused()
                }

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").performMouseInput {
                    click(Offset(right - 16f, centerY))
                }
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.H)
                        }
                    }
                }
                waitForIdle()
                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)

                runOnIdle { viewModel.toggleActivityCenter() }
                waitForIdle()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()

                repeat(6) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onNodeWithContentDescription("Open navigation").assertIsNotFocused()
                    onNodeWithContentDescription("Search / commands (Ctrl/⌘ K)").assertIsNotFocused()
                }

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                assertFalse((viewModel.state.value as ZephyrUiState.Ready).activityCenterOpen)

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun updateCenterScrollsMultiStepProgressAndGuardsConcurrentReleaseNotesLaunches() =
        runDesktopComposeUiTest(width = 1100, height = 460) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val launchCount = AtomicInteger(0)
            val gate = CompletableDeferred<Boolean>()
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync to be invoked")

                    override suspend fun openHttpsAsync(url: String): Boolean {
                        launchCount.incrementAndGet()
                        return gate.await()
                    }
                }
            val gradleOld =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", true, true, RemoteAvailability.Available)),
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
                        kind = CandidateKind.Sdk,
                        description = "Build tool",
                        stableVersion = "9.0",
                        websiteUrl = null,
                        isInstalled = true,
                    ),
                )
            val progressSteps =
                (1..12).map { step ->
                    SnapshotRestoreProgress(
                        command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "sdk-$step", "$step.0.0"),
                        status = if (step < 12) BatchItemStatus.Succeeded else BatchItemStatus.Running,
                        outcome = "Completed step $step",
                    )
                }
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(browserLauncher = launcher)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                UpdateCenterScreen(
                                    state =
                                        memoryReady(listOf(gradleOld)).copy(
                                            catalog = catalog,
                                            updateActivationProgress = progressSteps,
                                        ),
                                    viewModel = viewModel,
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Update progress").assertExists()
                onNodeWithText("Completed step 12").performScrollTo().assertExists()

                onNode(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                        hasAnyDescendant(hasText("SDK updates")),
                ).performScrollToNode(hasText("Release notes"))
                waitForIdle()
                onNodeWithText("Gradle").assertExists()

                onNodeWithText("Release notes").performClick()
                onNodeWithText("Release notes").performClick()
                waitUntil(timeoutMillis = 5_000) { launchCount.get() == 1 }
                assertEquals(1, launchCount.get(), "Rapid double-clicks must not trigger concurrent browser launches")

                gate.complete(true)
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Opened upstream release notes for Gradle.").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(1, launchCount.get())
            } finally {
                gate.complete(false)
                viewModel.close()
            }
        }

    @Test
    fun contextActionAreaIgnoresSecondaryPressWhenActionsAreEmpty() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    Box {
                        ContextActionArea(
                            actions = emptyList(),
                            modifier = Modifier.testTag("empty-context-target").height(240.dp),
                        ) {
                            Text("Static card", Modifier.padding(24.dp))
                        }
                    }
                }
            }
            val initialRootCount = onAllNodes(isRoot()).fetchSemanticsNodes().size
            onNodeWithTag("empty-context-target").performMouseInput { rightClick() }
            waitForIdle()
            assertEquals(
                initialRootCount,
                onAllNodes(isRoot()).fetchSemanticsNodes().size,
                "Secondary click with empty actions must not open a context menu popup",
            )
            onNodeWithText("Static card").assertExists()
        }

    @Test
    fun globalSearchClearButtonActivatesOnEnterInsteadOfSelectingResultAndShowsCommandPaletteHint() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            var selected: GlobalSearchTarget? = null
            var mode by mutableStateOf(SearchOverlayMode.GlobalSearch)
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    GlobalSearchDialog(
                        state = memoryReady(),
                        mode = mode,
                        onDismiss = {},
                        onSelect = { selected = it },
                        onSwitchMode = { mode = it },
                    )
                }
            }

            onNode(hasSetTextAction()).performTextInput("overview")
            waitForIdle()
            onNodeWithContentDescription("Clear search").assertExists()

            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            onNodeWithContentDescription("Clear search").assertIsFocused()

            onNodeWithContentDescription("Clear search").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertNull(selected, "Pressing Enter on Clear search must not activate a search result")
            onNodeWithContentDescription("Clear search").assertDoesNotExist()
            onNode(hasSetTextAction()).assertIsFocused()
            onNodeWithText("Quick access").assertExists()

            runOnIdle { mode = SearchOverlayMode.CommandPalette }
            waitForIdle()
            onNodeWithText("↑↓ Move  •  Enter Run  •  Ctrl/⌘ K Search  •  Esc Close").assertExists()
        }

    @Test
    fun badgeMergesSemanticsIntoSingleAccessibleNodeAndOverviewFavoritesHideDecorativeStars() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Column {
                                Badge("Healthy", BadgeTone.Success)
                                OverviewScreen(
                                    state = memoryReady(),
                                    viewModel = viewModel,
                                    settings =
                                        AppSettings(
                                            favoriteCandidates = setOf("gradle"),
                                            favoriteJdkVendors = setOf("tem"),
                                        ),
                                    onSettingsChange = {},
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onAllNodesWithText("Healthy").assertCountEquals(1)
                onAllNodesWithContentDescription("Success: Healthy").assertCountEquals(1)
                onNode(hasText("Healthy") and hasContentDescription("Success: Healthy")).assertExists()
                onNodeWithText("★").assertDoesNotExist()
                onNodeWithText("Gradle").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun zephyrActionHandlerDispatchesKnownActionsAndRejectsUnknownRequests() {
        val viewModel = idleViewModel()
        try {
            val handler = zephyrActionHandler(viewModel)
            assertFalse(handler.handle(ZephyrActionRequest("zephyr.unknown.action")))
            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED)))
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun linkTextFiltersToValidHttpsUrlsExcludesTrailingPunctuationAndDelegatesToBrowserLauncher() =
        runDesktopComposeUiTest(width = 1000, height = 600) {
            val ports = MemoryRouteServices()
            val openedUrls = CopyOnWriteArrayList<String>()
            val uriHandlerCalls = CopyOnWriteArrayList<String>()
            val failingUriHandler =
                object : UriHandler {
                    override fun openUri(uri: String) {
                        uriHandlerCalls += uri
                    }
                }
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync to be invoked")

                    override suspend fun openHttpsAsync(url: String): Boolean {
                        openedUrls += url
                        if (url.contains("boom")) {
                            throw IllegalStateException("Simulated browser launch failure")
                        }
                        return true
                    }
                }
            val mixedText =
                "Docs: https://sdkman.io/usage., guide https://example.com/docs, " +
                    "insecure http://insecure.example.com/path and https://user@example.com/secret"
            setContent {
                CompositionLocalProvider(
                    LocalAppServices provides ports.services.copy(browserLauncher = launcher),
                    LocalUriHandler provides failingUriHandler,
                ) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Column {
                            LinkText(mixedText, modifier = Modifier.testTag("mixed-links"))
                            LinkText("https://sdkman.io/.", modifier = Modifier.testTag("valid-https-link"))
                            LinkText("http://insecure.example.com", modifier = Modifier.testTag("http-link"))
                            LinkText("https://boom.example.com/", modifier = Modifier.testTag("failing-https-link"))
                        }
                    }
                }
            }

            val mixedAnnotated =
                onNodeWithTag("mixed-links")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .single()
            val links = mixedAnnotated.getLinkAnnotations(0, mixedAnnotated.length)
            assertEquals(2, links.size, "Only valid HTTPS URLs should become LinkAnnotations")
            val firstLink = links[0].item as LinkAnnotation.Url
            val secondLink = links[1].item as LinkAnnotation.Url
            assertEquals("https://sdkman.io/usage", firstLink.url)
            assertEquals("https://sdkman.io/usage", mixedAnnotated.text.substring(links[0].start, links[0].end))
            assertEquals("https://example.com/docs", secondLink.url)
            assertEquals("https://example.com/docs", mixedAnnotated.text.substring(links[1].start, links[1].end))

            onNodeWithTag("http-link").performClick()
            waitForIdle()
            assertTrue(openedUrls.isEmpty(), "HTTP links must not dispatch to BrowserLauncher")
            assertTrue(uriHandlerCalls.isEmpty(), "LinkText must never invoke LocalUriHandler")

            onNodeWithTag("valid-https-link").performClick()
            waitUntil(timeoutMillis = 5_000) { "https://sdkman.io/" in openedUrls }
            assertEquals(listOf("https://sdkman.io/"), openedUrls.toList())
            assertTrue(uriHandlerCalls.isEmpty(), "Valid HTTPS links must not invoke LocalUriHandler")

            onNodeWithTag("failing-https-link").performClick()
            waitUntil(timeoutMillis = 5_000) { "https://boom.example.com/" in openedUrls }
            assertTrue(uriHandlerCalls.isEmpty())
        }

    @Test
    fun transactionPreviewDialogIsolatesBackgroundFocusAndRestoresShellFocusOnDismiss() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                runOnIdle { viewModel.requestTransaction(SdkmanTransaction.SetDefault("gradle", "8.14")) }
                waitForIdle()
                onNodeWithText("Typed command plan").assertExists()

                repeat(6) {
                    onAllNodes(isRoot())[0].performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onNodeWithContentDescription("Search / commands (Ctrl/⌘ K)").assertIsNotFocused()
                }

                onNodeWithText("Cancel").performClick()
                waitForIdle()
                onNodeWithText("Typed command plan").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun messageOverlayIsSuppressedWhenActivityCenterIsOpenAndFocusIsolatedBehindOtherOverlays() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            val event = ActivityEvent(7L, 1_000L, ActivitySeverity.Warning, "Pending toast notice")
            var activityOpen by mutableStateOf(false)
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state =
                                    memoryReady().copy(
                                        route = ZephyrRoute.About,
                                        activityCenterOpen = activityOpen,
                                        activityEvents = listOf(event),
                                    ),
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithText("Pending toast notice").assertExists()
                onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()
                repeat(8) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onNodeWithText("Dismiss").assertIsNotFocused()
                }
                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()

                runOnIdle { activityOpen = true }
                waitForIdle()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
                onAllNodesWithText("Pending toast notice").assertCountEquals(1)
                onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertCountEquals(0)

                runOnIdle { activityOpen = false }
                waitForIdle()
                onNodeWithText("Pending toast notice").assertExists()
                onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun accessibilitySemanticsCoverSearchFieldPlaceholderReducedMotionProgressAndShutdownFailure() =
        runDesktopComposeUiTest(width = 1000, height = 700) {
            var query by mutableStateOf("kotlin")
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    Column {
                        SearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = "Filter candidates",
                        )
                        ZephyrProgressIndicator()
                        AppShutdownScreen(
                            failure = "Settings flush failed",
                            onRetry = {},
                            onExitWithoutAcknowledgement = {},
                            reducedMotion = true,
                        )
                    }
                }
            }
            waitForIdle()

            onNodeWithContentDescription("Filter candidates").assertExists()
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            onAllNodesWithContentDescription("In progress status").assertCountEquals(0)
            onNode(
                hasText("Settings flush failed") and
                    SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            ).assertExists()
        }

    @Test
    fun overlayScrimsAreNotKeyboardFocusableWhileClickAndActivityCloseFocusStillWork() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                val navScrim = onNodeWithContentDescription("Close navigation")
                navScrim
                    .assertExists()
                    .assertHasClickAction()
                    .assertIsNotFocused()
                navScrim.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                navScrim.assertIsNotFocused()

                repeat(8) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    navScrim.assertIsNotFocused()
                }

                navScrim.performMouseInput {
                    click(Offset(right - 16f, centerY))
                }
                waitForIdle()
                navScrim.assertDoesNotExist()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                navScrim.performSemanticsAction(SemanticsActions.OnClick)
                waitForIdle()
                navScrim.assertDoesNotExist()

                runOnIdle { viewModel.toggleActivityCenter() }
                waitForIdle()
                onNodeWithText("Close").assertIsFocused()
                val activityScrim = onNodeWithContentDescription("Close activity panel")
                activityScrim
                    .assertExists()
                    .assertHasClickAction()
                    .assertIsNotFocused()
                activityScrim.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                activityScrim.assertIsNotFocused()

                repeat(6) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    activityScrim.assertIsNotFocused()
                }

                activityScrim.performSemanticsAction(SemanticsActions.OnClick)
                waitForIdle()
                assertFalse((viewModel.state.value as ZephyrUiState.Ready).activityCenterOpen)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun globalSearchLiveRegionShutdownScrollingAndDiagnosticsAccessibilityWork() =
        runDesktopComposeUiTest(width = 640, height = 360) {
            var retries = 0
            var exits = 0
            setContent {
                AppShutdownScreen(
                    failure = "Settings flush timed out after waiting for disk acknowledgement.",
                    onRetry = { retries++ },
                    onExitWithoutAcknowledgement = { exits++ },
                    textScale = TextScale.Percent200,
                    reducedMotion = true,
                )
            }
            waitForIdle()

            onNodeWithText("Retry shutdown").performScrollTo().assertIsDisplayed().performClick()
            onNodeWithText("Exit without confirmation").performScrollTo().assertIsDisplayed().performClick()
            runOnIdle {
                assertEquals(1, retries)
                assertEquals(1, exits)
            }
        }

    @Test
    fun globalSearchAnnouncesNonBlankResultCountPolitelyAndDiagnosticsMergesStatusSemantics() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            val ports = MemoryRouteServices()
            var showDiagnostics by mutableStateOf(false)
            val readyWithIntegrity =
                memoryReady().copy(
                    integrityChecks =
                        listOf(
                            IntegrityCheck(
                                id = IntegrityCheckId.RequiredScripts,
                                title = "Required scripts",
                                status = IntegrityStatus.Passed,
                                detail = "SDKMAN init scripts are present.",
                            ),
                        ),
                )
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        if (!showDiagnostics) {
                            GlobalSearchDialog(
                                state = readyWithIntegrity,
                                onDismiss = {},
                                onSelect = {},
                            )
                        } else {
                            DiagnosticsScreen(
                                state = readyWithIntegrity,
                                onRunConnectionDiagnostics = {},
                                onRefreshIntegrity = {},
                                onExportDiagnostics = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertCountEquals(0)
            onNode(hasSetTextAction()).performTextInput("overview")
            waitForIdle()
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()

            runOnIdle { showDiagnostics = true }
            waitForIdle()
            onNodeWithContentDescription("Copy SDKMAN home").assertExists()
            onNode(hasText("SDKMAN home") and hasContentDescription("Healthy status")).assertExists()
            onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToNode(hasText("Required scripts"))
            waitForIdle()
            onNodeWithText("Required scripts").assertExists()
            onNode(hasText("Passed") and hasContentDescription("Success: Passed")).assertExists()
        }

    @Test
    fun sdkmanMissingScreenScrollsAt200PercentTextScaleWithAccessibleNativeCoreCopy() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            var retries = 0
            setContent {
                ZephyrTheme(darkTheme = false, textScale = TextScale.Percent200, reducedMotion = true) {
                    Surface(Modifier.fillMaxSize()) {
                        SdkmanMissingScreen(
                            message = "SDKMAN home candidates/ directory was not found.",
                            onRetry = { retries++ },
                        )
                    }
                }
            }
            waitForIdle()

            onNode(
                hasText("SDKMAN Directory Required") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
            ).assertExists()
            onNode(
                hasText("SDKMAN home candidates/ directory was not found.") and
                    SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            ).assertExists()
            onNodeWithText("pure-Kotlin SDKMAN core", substring = true).assertExists()
            onNodeWithText("curl", substring = true).assertDoesNotExist()
            onNodeWithText("get.sdkman.io", substring = true).assertDoesNotExist()
            onNodeWithText("GUI wrapper", substring = true).assertDoesNotExist()

            onNodeWithText("Retry").performScrollTo().assertIsDisplayed().performClick()
            runOnIdle { assertEquals(1, retries) }
        }

    @Test
    fun focusedMessageOverlaySupportsCtrlKAndEscapeDismissalRestoresShellShortcuts() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()
                runOnIdle { viewModel.refreshIntegrity() }
                waitForIdle()

                val dismiss = onNodeWithText("Dismiss")
                dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                dismiss.assertIsFocused()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()

                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                dismiss.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                dismiss.assertIsFocused()

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Dismiss").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun keyboardSearchFieldClearKeepsFocusOnInput() =
        runDesktopComposeUiTest(width = 800, height = 300) {
            var query by mutableStateOf("kotlin")
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    SearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = "Filter candidates",
                    )
                }
            }
            waitForIdle()

            val clearButton = onNodeWithContentDescription("Clear search")
            clearButton.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            clearButton.assertIsFocused()

            clearButton.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            runOnIdle { assertEquals("", query) }
            onNodeWithContentDescription("Clear search").assertDoesNotExist()
            onNode(hasSetTextAction()).assertIsFocused()
        }

    @Test
    fun keyboardToolbarBackAndInPageNavigationPreserveGlobalCtrlKShortcut() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = readyViewModel()
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                val openDiagnostics = onNodeWithText("Open diagnostics")
                openDiagnostics.performScrollTo()
                openDiagnostics.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                openDiagnostics.assertIsFocused()
                openDiagnostics.performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                assertEquals(ZephyrRoute.Diagnostics, (viewModel.state.value as ZephyrUiState.Ready).route)

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                runOnIdle { viewModel.navigate(ZephyrRoute.SdkDetail("gradle")) }
                waitForIdle()
                val backButton = onNodeWithContentDescription("Back")
                backButton.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                backButton.assertIsFocused()
                backButton.performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                assertEquals(ZephyrRoute.Diagnostics, (viewModel.state.value as ZephyrUiState.Ready).route)
                onNodeWithContentDescription("Back").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun narrowDrawerDismissesOnModalToolbarActionsRouteChangeAndActivityRefocusesAfterDialog() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel =
                readyViewModel(
                    connectivityStatus =
                        ConnectivityStatus.from(
                            ConnectivityDiagnostic(
                                route = ConnectivityRouteKind.Direct,
                                checkedAtEpochMillis = 1_000L,
                                latencyMillis = 12L,
                                outcome = ConnectivityOutcome.Online,
                            ),
                        ),
                )
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                runOnIdle { viewModel.navigate(ZephyrRoute.SdkDetail("gradle")) }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNode(
                    hasText("Activity") and !SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription),
                ).performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
                onNodeWithText("Close").assertIsFocused()

                runOnIdle { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) }
                waitForIdle()
                onNodeWithText("Typed command plan").assertExists()

                onNodeWithText("Cancel").performClick()
                waitForIdle()
                onNodeWithText("Typed command plan").assertDoesNotExist()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
                onNodeWithText("Close").assertIsFocused()

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                assertFalse((viewModel.state.value as ZephyrUiState.Ready).activityCenterOpen)

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNodeWithText("Refresh metadata · ", substring = true).performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                onNodeWithText("Typed command plan").assertExists()
                onNodeWithText("Cancel").performClick()
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNodeWithText("Verify SDKMAN & sync", substring = true).performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                onNodeWithText("Typed command plan").assertExists()
                onNodeWithText("Cancel").performClick()
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                onNodeWithContentDescription("Back").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                assertEquals(ZephyrRoute.Overview, (viewModel.state.value as ZephyrUiState.Ready).route)

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
                onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
                waitForIdle()

                onNodeWithContentDescription("Open navigation").performClick()
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertExists()

                runOnIdle { viewModel.navigate(ZephyrRoute.History) }
                waitForIdle()
                onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun globalSearchModeSwitchFromFocusedResultRowRestoresFocusToSearchField() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            var mode by mutableStateOf(SearchOverlayMode.GlobalSearch)
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    GlobalSearchDialog(
                        state = memoryReady(),
                        mode = mode,
                        onDismiss = {},
                        onSelect = {},
                        onSwitchMode = { mode = it },
                    )
                }
            }
            waitForIdle()

            val overviewRow = onNodeWithText("Overview")
            overviewRow.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            overviewRow.assertIsFocused()

            overviewRow.performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    withKeyDown(Key.ShiftLeft) {
                        pressKey(Key.P)
                    }
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.CommandPalette, mode)
            onNode(hasSetTextAction()).assertIsFocused()

            val commandRow = onNodeWithText("Overview")
            commandRow.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            commandRow.assertIsFocused()

            commandRow.performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    pressKey(Key.K)
                }
            }
            waitForIdle()
            assertEquals(SearchOverlayMode.GlobalSearch, mode)
            onNode(hasSetTextAction()).assertIsFocused()
        }

    @Test
    fun zephyrActionHandlerEnforcesActionContractV1EndToEnd() {
        val recordedCalls = CopyOnWriteArrayList<String>()
        val gradle =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                defaultVersion = "9.0",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val repository =
            repositoryCalls.repository { method, args ->
                recordedCalls += method
                when (method) {
                    "detect" -> {
                        SdkmanStatus(true, "memory-home")
                    }

                    "cliVersion" -> {
                        "5.18.2"
                    }

                    "installedCandidates" -> {
                        listOf(gradle)
                    }

                    "cachedCatalog" -> {
                        null
                    }

                    "catalog" -> {
                        if (args.firstOrNull() == true) {
                            repositoryCalls.reject("catalog(refreshMetadata=true)")
                        }
                        emptyList<Any>()
                    }

                    "checkConnectivity" -> {
                        ConnectivityStatus.from(
                            ConnectivityDiagnostic(
                                route = ConnectivityRouteKind.Direct,
                                checkedAtEpochMillis = 1_000L,
                                latencyMillis = 12L,
                                outcome = ConnectivityOutcome.Online,
                            ),
                        )
                    }

                    "mergedCandidate" -> {
                        gradle
                    }

                    "integrityChecks" -> {
                        emptyList<Any>()
                    }

                    "protectedVersions" -> {
                        emptySet<Any>()
                    }

                    "estimateDiskImpact" -> {
                        DiskImpactEstimate(DiskImpactKind.None, null, null, EstimateConfidence.Exact, "No disk change")
                    }

                    else -> {
                        repositoryCalls.reject(method)
                    }
                }
            }
        val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
        try {
            val handler = zephyrActionHandler(viewModel)
            recordedCalls.clear()

            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED)))
            assertTrue("installedCandidates" in recordedCalls)
            assertNull((viewModel.state.value as ZephyrUiState.Ready).pendingTransaction)
            recordedCalls.clear()

            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.SCAN_LOCAL_ONLY)))
            assertTrue("mergedCandidate" in recordedCalls)
            assertNotNull((viewModel.state.value as ZephyrUiState.Ready).localOnlyScanProgress)
            assertNull((viewModel.state.value as ZephyrUiState.Ready).pendingTransaction)
            recordedCalls.clear()

            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.REFRESH_CONNECTIVITY)))
            assertTrue("checkConnectivity" in recordedCalls)
            assertNull((viewModel.state.value as ZephyrUiState.Ready).pendingTransaction)
            recordedCalls.clear()

            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.RUN_DIAGNOSTICS)))
            assertTrue("checkConnectivity" in recordedCalls)
            assertNull((viewModel.state.value as ZephyrUiState.Ready).pendingTransaction)
            recordedCalls.clear()

            val allowedPreviewReads = setOf("checkConnectivity", "estimateDiskImpact")
            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.REFRESH_METADATA)))
            assertEquals(
                SdkmanTransaction.RefreshMetadata,
                (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction,
            )
            assertTrue(recordedCalls.all { it in allowedPreviewReads }, "Review action must not mutate repository: $recordedCalls")
            viewModel.dismissTransaction()
            recordedCalls.clear()

            assertTrue(handler.handle(ZephyrActionRequest(ZephyrActionIds.CHECK_SDKMAN_UPDATES)))
            assertEquals(
                SdkmanTransaction.SelfUpdate,
                (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction,
            )
            assertTrue(recordedCalls.all { it in allowedPreviewReads }, "Review action must not mutate repository: $recordedCalls")
            viewModel.dismissTransaction()
            recordedCalls.clear()

            val malformedRequests =
                listOf(
                    ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, contractVersion = 0),
                    ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, contractVersion = 2),
                    ZephyrActionRequest(ZephyrActionIds.REFRESH_METADATA, parameters = mapOf("force" to "true")),
                    ZephyrActionRequest("${ZephyrActionIds.REFRESH_INSTALLED}\n"),
                    ZephyrActionRequest(ZephyrActionIds.SCAN_LOCAL_ONLY, parameters = mapOf("k" to "bad\u0000value")),
                    ZephyrActionRequest("a".repeat(129)),
                    ZephyrActionRequest("zephyr.unknown.action"),
                )
            malformedRequests.forEach { request ->
                assertFalse(handler.handle(request), "Expected malformed request to be rejected: $request")
            }
            assertEquals(emptyList(), recordedCalls.toList(), "Rejected requests must trigger zero repository calls")
            assertNull((viewModel.state.value as ZephyrUiState.Ready).pendingTransaction)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun pendingTransactionDismissesGlobalSearchBlocksReopeningAndRestoresShellFocus() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel =
                readyViewModel(
                    connectivityStatus =
                        ConnectivityStatus.from(
                            ConnectivityDiagnostic(
                                route = ConnectivityRouteKind.Direct,
                                checkedAtEpochMillis = 1_000L,
                                latencyMillis = 12L,
                                outcome = ConnectivityOutcome.Online,
                            ),
                        ),
                )
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()

                runOnIdle { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()
                onNodeWithText("Typed command plan").assertExists()

                onAllNodes(isRoot())[0].performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertDoesNotExist()
                onNodeWithText("Typed command plan").assertExists()

                onNodeWithText("Cancel").performClick()
                waitForIdle()
                onNodeWithText("Typed command plan").assertDoesNotExist()
                onNodeWithText("Search Zephyr").assertDoesNotExist()

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun selfUpdateTransactionPreviewOmitsCopyCommandButton() =
        runDesktopComposeUiTest(width = 900, height = 700) {
            val ports = MemoryRouteServices()
            var transaction by mutableStateOf<SdkmanTransaction>(SdkmanTransaction.SelfUpdate)
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        TransactionPreviewDialog(
                            transaction = transaction,
                            onConfirm = {},
                            onDismiss = {},
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Copy command").assertDoesNotExist()

            runOnIdle { transaction = SdkmanTransaction.SetDefault("gradle", "8.14") }
            waitForIdle()
            onNodeWithText("Copy command").assertExists()
        }

    @Test
    fun navigationWidthIsClampedFromSettingsOnInitialRender() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            var settings by mutableStateOf(AppSettings(navigationWidthDp = 9_999))
            var density = 1f
            try {
                setContent {
                    density = LocalDensity.current.density
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = memoryReady().copy(route = ZephyrRoute.About),
                                viewModel = viewModel,
                                settings = settings,
                                onSettingsChange = { transform -> settings = transform(settings) },
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()
                val clampedMaxDp =
                    onNodeWithContentDescription("Resize navigation sidebar")
                        .fetchSemanticsNode()
                        .boundsInRoot
                        .left / density
                assertEquals(MAX_NAVIGATION_WIDTH_DP.toFloat(), clampedMaxDp, 1.5f)

                runOnIdle { settings = AppSettings(navigationWidthDp = 40) }
                waitForIdle()
                val clampedMinDp =
                    onNodeWithContentDescription("Resize navigation sidebar")
                        .fetchSemanticsNode()
                        .boundsInRoot
                        .left / density
                assertEquals(MIN_NAVIGATION_WIDTH_DP.toFloat(), clampedMinDp, 1.5f)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun narrowDrawerDismissesOnNonModalOverflowActions() =
        runDesktopComposeUiTest(width = 500, height = 800) {
            val viewModel =
                readyViewModel(
                    connectivityStatus =
                        ConnectivityStatus.from(
                            ConnectivityDiagnostic(
                                route = ConnectivityRouteKind.Direct,
                                checkedAtEpochMillis = 1_000L,
                                latencyMillis = 12L,
                                outcome = ConnectivityOutcome.Online,
                            ),
                        ),
                )
            val ports = MemoryRouteServices()
            var themeToggles = 0
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = { themeToggles++ },
                            )
                        }
                    }
                }
                waitForIdle()

                val overflowActions =
                    listOf(
                        "Use dark theme",
                        "Refresh installed",
                        "Network · ",
                        "Scan local-only versions",
                    )
                overflowActions.forEach { label ->
                    onNodeWithContentDescription("Open navigation").performClick()
                    waitForIdle()
                    onNodeWithContentDescription("Close navigation").assertExists()

                    onNodeWithContentDescription("More actions").performClick()
                    waitForIdle()
                    onNodeWithText(label, substring = true).performClick()
                    waitForIdle()
                    onNodeWithContentDescription("Close navigation").assertDoesNotExist()
                }
                assertEquals(1, themeToggles)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun modalOverlaysBlockShellShortcutsAndActionExecutionBehindDialogs() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val recordedCalls = CopyOnWriteArrayList<String>()
            val gradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val repository =
                repositoryCalls.repository { method, _ ->
                    recordedCalls += method
                    when (method) {
                        "detect" -> {
                            SdkmanStatus(true, "memory-home")
                        }

                        "cliVersion" -> {
                            "5.18.2"
                        }

                        "installedCandidates" -> {
                            listOf(gradle)
                        }

                        "cachedCatalog" -> {
                            null
                        }

                        "catalog" -> {
                            emptyList<Any>()
                        }

                        "checkConnectivity" -> {
                            ConnectivityStatus.from(
                                ConnectivityDiagnostic(
                                    route = ConnectivityRouteKind.Direct,
                                    checkedAtEpochMillis = 1_000L,
                                    latencyMillis = 12L,
                                    outcome = ConnectivityOutcome.Online,
                                ),
                            )
                        }

                        "mergedCandidate" -> {
                            gradle
                        }

                        "integrityChecks" -> {
                            emptyList<Any>()
                        }

                        "protectedVersions" -> {
                            emptySet<Any>()
                        }

                        "estimateDiskImpact" -> {
                            DiskImpactEstimate(DiskImpactKind.None, null, null, EstimateConfidence.Exact, "No disk change")
                        }

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
            val ports = MemoryRouteServices()
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                fun dispatchBlockedShellShortcuts() {
                    val root = onAllNodes(isRoot())[0]
                    root.performKeyInput {
                        withKeyDown(Key.CtrlLeft) {
                            withKeyDown(Key.ShiftLeft) {
                                pressKey(Key.H)
                                pressKey(Key.R)
                                pressKey(Key.L)
                                pressKey(Key.P)
                            }
                            pressKey(Key.K)
                        }
                    }
                    waitForIdle()
                }

                // 1. Behind TransactionPreviewDialog
                runOnIdle { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) }
                waitForIdle()
                onNodeWithText("Typed command plan").assertExists()
                recordedCalls.clear()

                dispatchBlockedShellShortcuts()

                val duringTransaction = viewModel.state.value as ZephyrUiState.Ready
                assertEquals(ZephyrRoute.Overview, duringTransaction.route)
                assertFalse("installedCandidates" in recordedCalls, "Ctrl+Shift+R must not fire behind TransactionPreviewDialog")
                assertFalse("mergedCandidate" in recordedCalls, "Ctrl+Shift+L must not fire behind TransactionPreviewDialog")
                assertNull(duringTransaction.localOnlyScanProgress)
                onNodeWithText("Search Zephyr").assertDoesNotExist()
                onNodeWithText("Command palette").assertDoesNotExist()
                onNodeWithText("Typed command plan").assertExists()

                onNodeWithText("Cancel").performClick()
                waitForIdle()
                onNodeWithText("Typed command plan").assertDoesNotExist()

                // 2. Behind ActivityCenterPanel
                runOnIdle { viewModel.toggleActivityCenter() }
                waitForIdle()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
                recordedCalls.clear()

                dispatchBlockedShellShortcuts()

                val duringActivity = viewModel.state.value as ZephyrUiState.Ready
                assertEquals(ZephyrRoute.Overview, duringActivity.route)
                assertFalse("installedCandidates" in recordedCalls, "Ctrl+Shift+R must not fire behind ActivityCenterPanel")
                assertFalse("mergedCandidate" in recordedCalls, "Ctrl+Shift+L must not fire behind ActivityCenterPanel")
                assertNull(duringActivity.localOnlyScanProgress)
                onNodeWithText("Search Zephyr").assertDoesNotExist()
                onNodeWithText("Command palette").assertDoesNotExist()
                onNode(hasText("Activity") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()

                // Close ActivityCenterPanel and confirm shortcuts work again.
                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                assertFalse((viewModel.state.value as ZephyrUiState.Ready).activityCenterOpen)

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.ShiftLeft) {
                            pressKey(Key.H)
                        }
                    }
                }
                waitForIdle()
                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun toolbarOverflowDisplaysHonestIndeterminateSelfUpdateStatus() =
        runDesktopComposeUiTest(width = 1200, height = 800) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            var selfUpdateStatus: SdkmanSelfUpdateStatus by mutableStateOf(
                SdkmanSelfUpdateStatus.Failed("Verification timed out", indeterminate = true),
            )
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state =
                                    memoryReady().copy(
                                        route = ZephyrRoute.About,
                                        sdkmanStatus =
                                            SdkmanStatus(
                                                isInstalled = true,
                                                home = "memory-home",
                                                selfUpdateStatus = selfUpdateStatus,
                                            ),
                                    ),
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNodeWithText("Verify SDKMAN & sync · could not verify").assertExists()
                onNodeWithText("Verify SDKMAN & sync · failed").assertDoesNotExist()

                runOnIdle {
                    selfUpdateStatus = SdkmanSelfUpdateStatus.Failed("Definite failure", indeterminate = false)
                }
                waitForIdle()
                onNodeWithText("Verify SDKMAN & sync · failed").assertExists()
                onNodeWithText("Verify SDKMAN & sync · could not verify").assertDoesNotExist()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun linkTextDeduplicatesRapidConcurrentClicksAndRedactsFailureMessage() =
        runDesktopComposeUiTest(width = 900, height = 400) {
            val ports = MemoryRouteServices()
            val launchCount = AtomicInteger(0)
            val firstGate = CompletableDeferred<Boolean>()
            val secondGate = CompletableDeferred<Boolean>()
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync to be invoked")

                    override suspend fun openHttpsAsync(url: String): Boolean =
                        when (launchCount.incrementAndGet()) {
                            1 -> firstGate.await()
                            else -> secondGate.await()
                        }
                }
            val redactedMessage =
                redactedLinkLaunchFailureMessage("https://sdkman.io/private/path?token=super-secret#frag")
            assertTrue("sdkman.io" in redactedMessage)
            assertFalse("private" in redactedMessage)
            assertFalse("token" in redactedMessage)
            assertFalse("super-secret" in redactedMessage)
            assertFalse("frag" in redactedMessage)

            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(browserLauncher = launcher)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            LinkText(
                                "https://sdkman.io/docs?token=super-secret",
                                modifier = Modifier.testTag("dedup-link"),
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithTag("dedup-link").performClick()
                onNodeWithTag("dedup-link").performClick()
                waitUntil(timeoutMillis = 5_000) { launchCount.get() == 1 }
                waitForIdle()
                assertEquals(1, launchCount.get(), "Rapid duplicate clicks must not spawn concurrent launches")

                firstGate.complete(false)
                waitForIdle()

                onNodeWithTag("dedup-link").performClick()
                waitUntil(timeoutMillis = 5_000) { launchCount.get() == 2 }
                secondGate.complete(true)
                waitForIdle()
                assertEquals(2, launchCount.get())
            } finally {
                firstGate.complete(false)
                secondGate.complete(true)
            }
        }

    @Test
    fun keyboardActivatedMessageOverlayActionInvokesActionDismissesAndNotifiesFocusCallback() =
        runDesktopComposeUiTest(width = 1000, height = 600) {
            val dismissedIds = mutableListOf<Long>()
            val triggeredActions = mutableListOf<ActivityAction>()
            var focusedDismissals = 0
            var overlayModel by mutableStateOf<MessageOverlayModel?>(
                MessageOverlayModel(
                    eventId = 88L,
                    severity = ActivitySeverity.Error,
                    message = "Install failed",
                    action = ActivityAction.OpenTaskCenter,
                ),
            )
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    MessageOverlay(
                        model = overlayModel,
                        onDismiss = { id ->
                            dismissedIds += id
                            overlayModel = null
                        },
                        onAction = { action -> triggeredActions += action },
                        onDismissedWhileFocused = { focusedDismissals++ },
                    )
                }
            }
            waitForIdle()
            val directAction = onNodeWithText("Open Task Center")
            directAction.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            directAction.assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(listOf(ActivityAction.OpenTaskCenter), triggeredActions)
            assertEquals(listOf(88L), dismissedIds)
            assertEquals(1, focusedDismissals)
            onNodeWithText("Install failed").assertDoesNotExist()
        }

    @Test
    fun keyboardActivatedMessageOverlayActionInZephyrScreenKeepsCtrlKWorking() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val ports = MemoryRouteServices()
            val repository =
                repositoryCalls.repository { method, _ ->
                    when (method) {
                        "detect" -> {
                            SdkmanStatus(true, "memory-home")
                        }

                        "cliVersion" -> {
                            "5.19.0"
                        }

                        "installedCandidates" -> {
                            emptyList<Any>()
                        }

                        "cachedCatalog" -> {
                            null
                        }

                        "catalog" -> {
                            emptyList<Any>()
                        }

                        "checkConnectivity" -> {
                            ConnectivityStatus.from(
                                ConnectivityDiagnostic(
                                    route = ConnectivityRouteKind.Direct,
                                    checkedAtEpochMillis = 1_000L,
                                    latencyMillis = 12L,
                                    outcome = ConnectivityOutcome.Online,
                                ),
                            )
                        }

                        "mergedCandidate" -> {
                            null
                        }

                        "integrityChecks" -> {
                            emptyList<Any>()
                        }

                        "protectedVersions" -> {
                            emptySet<Any>()
                        }

                        "estimateDiskImpact" -> {
                            DiskImpactEstimate(DiskImpactKind.None, null, null, EstimateConfidence.Exact, "No disk change")
                        }

                        "install" -> {
                            error("Simulated install failure")
                        }

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = ready,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                            )
                        }
                    }
                }
                waitForIdle()

                // Trigger a real failed transaction so ViewModel emits an ActivityEvent with ActivityAction.OpenTaskCenter.
                runOnIdle {
                    viewModel.requestTransaction(SdkmanTransaction.Install("gradle", "9.0"))
                    viewModel.confirmTransaction()
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Open Task Center").fetchSemanticsNodes().isNotEmpty()
                }

                val actionButton = onNodeWithText("Open Task Center")
                actionButton.performSemanticsAction(SemanticsActions.RequestFocus)
                waitForIdle()
                actionButton.assertIsFocused()

                onRoot().performKeyInput { pressKey(Key.Enter) }
                waitForIdle()

                assertEquals(ZephyrRoute.History, (viewModel.state.value as ZephyrUiState.Ready).route)
                onNodeWithText("Open Task Center").assertDoesNotExist()
                assertTrue((viewModel.state.value as ZephyrUiState.Ready).activityEvents.all { it.acknowledged })

                onRoot().performKeyInput {
                    withKeyDown(Key.CtrlLeft) {
                        pressKey(Key.K)
                    }
                }
                waitForIdle()
                onNodeWithText("Search Zephyr").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun workbenchSidebarSkipsRecompositionOnUnrelatedSettingsSaveStatusAndBusyLabelChanges() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val viewModel = idleViewModel()
            val ports = MemoryRouteServices()
            val saveStatusFlow = MutableStateFlow<SettingsSaveStatus>(SettingsSaveStatus.Saved(0))
            var state by mutableStateOf(memoryReady().copy(route = ZephyrRoute.Settings))
            var sidebarCompositions = 0
            try {
                setContent {
                    CompositionLocalProvider(
                        LocalAppServices provides ports.services,
                        LocalSidebarRecompositionObserver provides { sidebarCompositions++ },
                    ) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            ZephyrScreen(
                                state = state,
                                viewModel = viewModel,
                                settings = AppSettings(),
                                onSettingsChange = {},
                                darkTheme = false,
                                onToggleTheme = {},
                                settingsSaveStatusFlow = saveStatusFlow,
                            )
                        }
                    }
                }
                waitForIdle()
                val baseline = sidebarCompositions
                assertTrue(baseline >= 1)

                // Emitting saveStatus transitions while on Settings must not recompose WorkbenchSidebar.
                runOnIdle { saveStatusFlow.value = SettingsSaveStatus.Dirty(1, 0) }
                waitForIdle()
                runOnIdle { saveStatusFlow.value = SettingsSaveStatus.Saving(1, 0) }
                waitForIdle()
                runOnIdle { saveStatusFlow.value = SettingsSaveStatus.Saved(1) }
                waitForIdle()
                assertEquals(baseline, sidebarCompositions, "settingsSaveStatus transitions must not recompose WorkbenchSidebar")

                // Changing busyLabel-only flags must not recompose WorkbenchSidebar.
                runOnIdle { state = state.copy(isRefreshing = true) }
                waitForIdle()
                runOnIdle { state = state.copy(isRefreshing = false, journalExportInProgress = true) }
                waitForIdle()
                runOnIdle { state = state.copy(journalExportInProgress = false) }
                waitForIdle()
                assertEquals(baseline, sidebarCompositions, "busyLabel transitions must not recompose WorkbenchSidebar")

                // Sanity check: changing a sidebar-relevant field DOES recompose WorkbenchSidebar.
                runOnIdle { state = state.copy(route = ZephyrRoute.About) }
                waitForIdle()
                assertTrue(sidebarCompositions > baseline, "Route change must recompose WorkbenchSidebar")
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun rootAppTransitionsLoadingSdkmanMissingReadyAndTogglesTheme() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val ports = MemoryRouteServices()
            var sdkmanPresent = false
            val viewModelDispatcher = StandardTestDispatcher()
            val settingsDispatcher = StandardTestDispatcher()
            val repository =
                repositoryCalls.repository { method, _ ->
                    when (method) {
                        "detect" -> {
                            if (sdkmanPresent) {
                                SdkmanStatus(isInstalled = true, home = "memory-home")
                            } else {
                                SdkmanStatus(isInstalled = false, home = null, reason = "Simulated missing SDKMAN dir")
                            }
                        }

                        "cliVersion" -> {
                            "5.19.0"
                        }

                        "installedCandidates" -> {
                            emptyList<Any>()
                        }

                        "cachedCatalog" -> {
                            null
                        }

                        "catalog" -> {
                            emptyList<Any>()
                        }

                        "checkConnectivity" -> {
                            ConnectivityStatus.from(
                                ConnectivityDiagnostic(
                                    route = ConnectivityRouteKind.Direct,
                                    checkedAtEpochMillis = 1_000L,
                                    latencyMillis = 12L,
                                    outcome = ConnectivityOutcome.Online,
                                ),
                            )
                        }

                        "mergedCandidate" -> {
                            null
                        }

                        "integrityChecks" -> {
                            emptyList<Any>()
                        }

                        "protectedVersions" -> {
                            emptySet<Any>()
                        }

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            var persistedSettings = AppSettings(themePreference = ThemePreference.Light)
            val settingsStore =
                AppSettingsStore(
                    repository =
                        object : AppSettingsRepository {
                            override suspend fun load(): AppSettings = persistedSettings

                            override suspend fun save(settings: AppSettings) {
                                persistedSettings = settings
                            }
                        },
                    dispatcher = settingsDispatcher,
                )
            val viewModel = ZephyrViewModel(repository, viewModelDispatcher)
            try {
                settingsDispatcher.scheduler.advanceUntilIdle()
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        App(
                            viewModel = viewModel,
                            settingsStore = settingsStore,
                            systemDarkMode = false,
                            systemReducedMotion = true,
                        )
                    }
                }
                waitForIdle()
                onNodeWithText("Loading SDKMAN state").assertExists()

                // First detect fails -> SdkmanMissing screen.
                viewModelDispatcher.scheduler.advanceUntilIdle()
                waitForIdle()
                onNodeWithText("SDKMAN Directory Required").assertExists()
                onNodeWithText("Simulated missing SDKMAN dir").assertExists()

                // Fix detection and click Retry -> Ready screen.
                sdkmanPresent = true
                onNodeWithText("Retry").performClick()
                viewModelDispatcher.scheduler.advanceUntilIdle()
                waitForIdle()
                onNodeWithText("Your SDKMAN toolchain at a glance.").assertExists()

                // Toggle theme from Light -> Dark -> Light via toolbar overflow.
                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNodeWithText("Use dark theme").performClick()
                settingsDispatcher.scheduler.advanceUntilIdle()
                waitForIdle()
                assertEquals(ThemePreference.Dark, settingsStore.state.value.themePreference)
                assertEquals(ThemePreference.Dark, persistedSettings.themePreference)

                onNodeWithContentDescription("More actions").performClick()
                waitForIdle()
                onNodeWithText("Use light theme").performClick()
                settingsDispatcher.scheduler.advanceUntilIdle()
                waitForIdle()
                assertEquals(ThemePreference.Light, settingsStore.state.value.themePreference)
                assertEquals(ThemePreference.Light, persistedSettings.themePreference)
            } finally {
                viewModel.close()
                settingsStore.close()
                settingsDispatcher.scheduler.advanceUntilIdle()
            }
        }

    private fun readyViewModel(connectivityStatus: ConnectivityStatus = ConnectivityStatus(ConnectivityState.Unknown)): ZephyrViewModel {
        val repository =
            repositoryCalls.repository { method, _ ->
                when (method) {
                    "detect" -> SdkmanStatus(true, "memory-home")
                    "cliVersion" -> "5.18.2"
                    "installedCandidates" -> emptyList<Any>()
                    "cachedCatalog" -> null
                    "catalog" -> emptyList<Any>()
                    "checkConnectivity" -> connectivityStatus
                    "mergedCandidate" -> null
                    "integrityChecks" -> emptyList<Any>()
                    "protectedVersions" -> emptySet<Any>()
                    "estimateDiskImpact" -> DiskImpactEstimate(DiskImpactKind.None, null, null, EstimateConfidence.Exact, "No disk change")
                    else -> repositoryCalls.reject(method)
                }
            }
        return ZephyrViewModel(repository, UnconfinedTestDispatcher())
    }

    private fun idleViewModel(): ZephyrViewModel {
        val repository =
            repositoryCalls.repository { method, _ ->
                if (method == "detect") SdkmanStatus(true, "memory-home") else repositoryCalls.reject(method)
            }
        return ZephyrViewModel(repository, StandardTestDispatcher())
    }
}
