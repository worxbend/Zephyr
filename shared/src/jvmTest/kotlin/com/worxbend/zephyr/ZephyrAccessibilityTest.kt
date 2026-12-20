package com.worxbend.zephyr

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.worxbend.zephyr.data.ClipboardService
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.features.catalog.BrowseScreen
import com.worxbend.zephyr.features.maintenance.BatchUninstallScreen
import com.worxbend.zephyr.features.maintenance.LocalOnlyScreen
import com.worxbend.zephyr.features.tasks.OperationHistoryScreen
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.MetadataRefreshSchedule
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ZephyrAccessibilityTest {
    @Test
    fun pageAndSectionTitlesExposeHeadingSemantics() =
        runDesktopComposeUiTest {
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    Column {
                        PageTitle("Catalog", "Available SDKs")
                        ZephyrSectionHeading("Installed versions", "Local inventory")
                    }
                }
            }
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            onNodeWithText("Catalog").assert(heading)
            onNodeWithText("Installed versions").assert(heading)
            onNodeWithText("Available SDKs").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Heading))
        }

    @Test
    fun collectionViewSelectionIsKeyboardOperableAndAnnouncesRadioState() =
        runDesktopComposeUiTest {
            var selected by mutableStateOf("Grid")
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    ZephyrSegmentedControl(listOf("Grid", "Table"), selected, { it }, { selected = it })
                }
            }
            val table = onNodeWithText("Table")
            table.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            table.requestFocus().performKeyInput { pressKey(Key.Enter) }
            table.assertIsSelected()
            runOnIdle { assertEquals("Table", selected) }
            val grid = onNodeWithText("Grid")
            grid.requestFocus().performKeyInput { pressKey(Key.Spacebar) }
            grid.assertIsSelected()
            runOnIdle { assertEquals("Grid", selected) }
        }

    @Test
    fun persistentErrorAnnouncesPolitelyAndCanBeDismissedFromKeyboard() =
        runDesktopComposeUiTest {
            var dismissed: Long? = null
            val state = memoryReady().copy(activityEvents = listOf(ActivityEvent(42, 42, ActivitySeverity.Error, "Fixture error")))
            setContent { ZephyrTheme(darkTheme = false, reducedMotion = true) { MessageOverlay(state, { dismissed = it }, {}) } }
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
            onNodeWithText("Dismiss").requestFocus().performKeyInput { pressKey(Key.Enter) }
            runOnIdle { assertEquals(42L, dismissed) }
        }

    @Test
    fun vendorFavoriteActionExposesVendorScopedDescriptionWithoutGlyphAndMeetsControlHeight() =
        runDesktopComposeUiTest(width = 1200, height = 800) {
            val repositoryCalls = RepositoryCallLog()
            val repository =
                repositoryCalls.repository { method, _ ->
                    if (method == "detect") SdkmanStatus(true, "memory-home") else repositoryCalls.reject(method)
                }
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher())
            val ports = MemoryRouteServices()
            val javaCandidate =
                Candidate(
                    name = "java",
                    displayName = "Java",
                    kind = CandidateKind.Jdk,
                    installedVersions = listOf(CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available)),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            var settings by mutableStateOf(AppSettings())
            var minControlHeightPx = 0f
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            minControlHeightPx = with(LocalDensity.current) { LocalZephyrMetrics.current.controlHeight.toPx() }
                            BrowseScreen(
                                state = memoryReady(listOf(javaCandidate)).copy(selectedCandidate = javaCandidate),
                                viewModel = viewModel,
                                settings = settings,
                                onSettingsChange = { transform -> settings = transform(settings) },
                                onClean = { _, _ -> },
                                onUninstall = { _, _ -> },
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithText("Favorite vendors").performClick()
                waitForIdle()

                onNodeWithText("☆").assertDoesNotExist()
                onNodeWithText("★").assertDoesNotExist()
                val addFavorite = onNodeWithContentDescription("Add Eclipse Temurin to favorite vendors")
                addFavorite.assertExists()
                val bounds = addFavorite.fetchSemanticsNode().boundsInRoot
                assertTrue(
                    bounds.height >= minControlHeightPx - 0.5f,
                    "Expected vendor favorite control height (${bounds.height}px) >= controlHeight (${minControlHeightPx}px)",
                )

                addFavorite.performClick()
                waitForIdle()
                onNodeWithText("★").assertDoesNotExist()
                onNodeWithContentDescription("Remove Eclipse Temurin from favorite vendors").assertExists()
                assertEquals(setOf("tem"), settings.favoriteJdkVendors)
            } finally {
                viewModel.close()
            }
            assertEquals(emptyList(), repositoryCalls.unexpectedCalls)
        }

    @Test
    fun copyTextButtonUpdatesResultSemanticsAndBatchUninstallCandidateHeadersExposeHeadings() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val repositoryCalls = RepositoryCallLog()
            val repository =
                repositoryCalls.repository { method, _ ->
                    if (method == "detect") SdkmanStatus(true, "memory-home") else repositoryCalls.reject(method)
                }
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher())
            val ports = MemoryRouteServices()
            var copySucceeds by mutableStateOf(true)
            val clipboard =
                object : ClipboardService {
                    override fun copy(text: String): Boolean = copySucceeds
                }
            val gradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("8.14", true, false, RemoteAvailability.Available),
                            CandidateVersion("9.0", true, true, RemoteAvailability.Available),
                        ),
                    defaultVersion = "9.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val java =
                Candidate(
                    name = "java",
                    displayName = "Java",
                    kind = CandidateKind.Jdk,
                    installedVersions = listOf(CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available)),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(clipboardService = clipboard)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Column {
                                CopyTextButton(text = "/sdkman", contentDescription = "Copy SDKMAN home")
                                BatchUninstallScreen(
                                    state = memoryReady(listOf(gradle, java)),
                                    viewModel = viewModel,
                                )
                            }
                        }
                    }
                }
                waitForIdle()

                val copyNode = onNodeWithContentDescription("Copy SDKMAN home")
                copyNode.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
                copyNode.performClick()
                waitForIdle()
                copyNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Copied"))

                runOnIdle { copySucceeds = false }
                copyNode.performClick()
                waitForIdle()
                copyNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Copy failed"))

                val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
                onNodeWithText("Gradle").assert(heading)
                onNodeWithText("Java").assert(heading)
            } finally {
                viewModel.close()
            }
            assertEquals(emptyList(), repositoryCalls.unexpectedCalls)
        }

    @Test
    fun decorativeStatusDotsEmitNoSpuriousStatusDescriptions() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            var screen by mutableStateOf("metrics-and-bar")
            val runningEntry = OperationJournalEntry(10L, SdkmanTransaction.Install("gradle", "9.0"), 1_000L)
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        when (screen) {
                            "metrics-and-bar" -> {
                                Column {
                                    ZephyrMetricTile(
                                        label = "Installed SDKs",
                                        value = "3",
                                        detail = "5 total versions",
                                        tone = StatusTone.Accent,
                                    )
                                    WorkbenchStatusBar(
                                        model =
                                            WorkbenchStatusBarModel(
                                                busyLabel = null,
                                                localOnlyAudit = null,
                                                connectivityState = ConnectivityState.Checking,
                                                candidateCount = 3,
                                                jdkSubtitle = "Default JDK: 21.0.5-tem",
                                                catalogCachedAtEpochMillis = null,
                                                retryLabel = null,
                                                sdkmanHome = "/sdkman",
                                                sdkmanVersionLabel = "Zephyr Native Core",
                                            ),
                                        compact = false,
                                        showSdkmanHome = false,
                                        metadataRefreshSchedule = MetadataRefreshSchedule.Off,
                                        onRetryFailedLocalOnlyReads = {},
                                    )
                                    WorkbenchStatusBar(
                                        model =
                                            WorkbenchStatusBarModel(
                                                busyLabel = null,
                                                localOnlyAudit = null,
                                                connectivityState = ConnectivityState.Online,
                                                candidateCount = 3,
                                                jdkSubtitle = "Default JDK: 21.0.5-tem",
                                                catalogCachedAtEpochMillis = null,
                                                retryLabel = null,
                                                sdkmanHome = "/sdkman",
                                                sdkmanVersionLabel = "Zephyr Native Core",
                                            ),
                                        compact = false,
                                        showSdkmanHome = false,
                                        metadataRefreshSchedule = MetadataRefreshSchedule.Off,
                                        onRetryFailedLocalOnlyReads = {},
                                    )
                                }
                            }

                            "history" -> {
                                OperationHistoryScreen(
                                    state =
                                        memoryReady().copy(
                                            operationLedgerError = "Ledger write failed",
                                            operationJournal = listOf(runningEntry),
                                        ),
                                    onExport = {},
                                    onOpenUpdateCenter = {},
                                    onRecovery = { _, _ -> },
                                    onResume = {},
                                )
                            }

                            else -> {
                                LocalOnlyScreen(
                                    state = memoryReady(),
                                    cleanupGracePeriod = CleanupGracePeriod.Off,
                                    reviewDueVersions = emptySet(),
                                    onNavigate = {},
                                    onScan = {},
                                    onRetryFailed = {},
                                    onClean = { _, _ -> },
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithText("Installed SDKs").assertExists()
            onNodeWithText("Checking").assertExists()
            onNodeWithText("Online").assertExists()
            onAllNodesWithContentDescription("In progress status", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithContentDescription("Healthy status", useUnmergedTree = true).assertCountEquals(0)

            runOnIdle { screen = "history" }
            waitForIdle()
            onNodeWithText("Operation ledger unavailable").assertExists()
            onAllNodesWithContentDescription("Error status", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithContentDescription("In progress status", useUnmergedTree = true).assertCountEquals(0)

            runOnIdle { screen = "local-only" }
            waitForIdle()
            onNodeWithText("Environment is clean").assertExists()
            onAllNodesWithContentDescription("Healthy status", useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithContentDescription("Attention status", useUnmergedTree = true).assertCountEquals(0)
        }
}
