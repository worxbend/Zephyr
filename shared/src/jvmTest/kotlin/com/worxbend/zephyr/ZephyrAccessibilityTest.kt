package com.worxbend.zephyr

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.ClipboardService
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.features.catalog.BrowseScreen
import com.worxbend.zephyr.features.catalog.CatalogActions
import com.worxbend.zephyr.features.catalog.MAX_QUICK_UPDATE_TARGETS
import com.worxbend.zephyr.features.catalog.VersionRow
import com.worxbend.zephyr.features.catalog.curatedQuickUpdateTargets
import com.worxbend.zephyr.features.maintenance.BatchUninstallScreen
import com.worxbend.zephyr.features.maintenance.LocalOnlyScreen
import com.worxbend.zephyr.features.tasks.OperationHistoryScreen
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.MetadataRefreshSchedule
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.math.abs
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

    @Test
    fun checkboxRowEnforcesMinControlHeightKeyboardToggleAndFocusBorder() =
        runDesktopComposeUiTest(width = 600, height = 240) {
            var checked by mutableStateOf(false)
            var minControlHeightPx = 0f
            var primaryColor = Color.Unspecified
            setContent {
                ZephyrTheme(darkTheme = false, reducedMotion = true) {
                    minControlHeightPx = with(LocalDensity.current) { LocalZephyrMetrics.current.controlHeight.toPx() }
                    primaryColor = MaterialTheme.colorScheme.primary
                    Surface {
                        Column(Modifier.padding(16.dp)) {
                            ZephyrCheckboxRow(
                                checked = checked,
                                onCheckedChange = { checked = it },
                                modifier = Modifier.fillMaxWidth().testTag("checkbox-row"),
                            ) {
                                Text("Enable enterprise proxy")
                            }
                        }
                    }
                }
            }
            waitForIdle()

            val row = onNodeWithTag("checkbox-row")
            row.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            val bounds = row.fetchSemanticsNode().boundsInRoot
            assertTrue(
                bounds.height >= minControlHeightPx - 0.5f,
                "Expected ZephyrCheckboxRow height (${bounds.height}px) >= controlHeight (${minControlHeightPx}px)",
            )

            val unfocusedPrimaryBorderPixels = countPrimaryPixelsOnRowEdges(row.captureToImage().toPixelMap(), primaryColor)

            row.requestFocus()
            waitForIdle()
            row.assertIsFocused()

            val focusedPrimaryBorderPixels = countPrimaryPixelsOnRowEdges(row.captureToImage().toPixelMap(), primaryColor)
            assertTrue(
                focusedPrimaryBorderPixels > unfocusedPrimaryBorderPixels + 20,
                "Expected visible primary focus border pixels on ZephyrCheckboxRow " +
                    "(unfocused=$unfocusedPrimaryBorderPixels, focused=$focusedPrimaryBorderPixels)",
            )

            row.performKeyInput { pressKey(Key.Spacebar) }
            waitForIdle()
            assertTrue(checked)
        }

    @Test
    fun plannedCommandRowDisambiguatesCopyContentDescriptionByStepWhileKeepingVisibleLabel() =
        runDesktopComposeUiTest(width = 900, height = 700) {
            val ports = MemoryRouteServices()
            val copied = mutableListOf<String>()
            val clipboard =
                object : ClipboardService {
                    override fun copy(text: String): Boolean {
                        copied += text
                        return true
                    }
                }
            val transaction =
                SdkmanTransaction.BatchInstall(
                    listOf(
                        InstallTarget("gradle", "9.0"),
                        InstallTarget("maven", "3.9.9"),
                    ),
                )
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services.copy(clipboardService = clipboard)) {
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

            onAllNodesWithText("Copy command").assertCountEquals(2)
            onNodeWithContentDescription("Copy step 1 command: sdk install gradle 9.0").assertExists()
            val step2 = onNodeWithContentDescription("Copy step 2 command: sdk install maven 3.9.9")
            step2.assertExists().performClick()
            waitForIdle()
            assertEquals(listOf("sdk install maven 3.9.9"), copied)
            step2.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Copied"))
        }

    @Test
    fun versionRowBoundsLocalOnlyUpdateMenusAndResetsOpenStateWhenTargetsEmpty() =
        runDesktopComposeUiTest(width = 1100, height = 700) {
            val ports = MemoryRouteServices()
            val localOnlyTem =
                CandidateVersion("17.0.9-tem", isInstalled = true, isDefault = false, remoteAvailability = RemoteAvailability.LocalOnly)
            val remoteTargets =
                (1..6).map { minor ->
                    CandidateVersion(
                        "21.0.$minor-tem",
                        isInstalled = false,
                        isDefault = false,
                        remoteAvailability = RemoteAvailability.Available,
                    )
                } +
                    (1..9).map { minor ->
                        CandidateVersion(
                            "23.0.$minor-amzn",
                            isInstalled = false,
                            isDefault = false,
                            remoteAvailability = RemoteAvailability.Available,
                        )
                    }

            val curated = curatedQuickUpdateTargets("java", localOnlyTem, remoteTargets)
            assertEquals(MAX_QUICK_UPDATE_TARGETS, curated.size)
            assertEquals(
                listOf(
                    "21.0.6-tem",
                    "21.0.5-tem",
                    "21.0.4-tem",
                    "21.0.3-tem",
                    "21.0.2-tem",
                    "21.0.1-tem",
                    "23.0.9-amzn",
                    "23.0.8-amzn",
                    "23.0.7-amzn",
                    "23.0.6-amzn",
                ),
                curated.map { it.version },
            )

            var activeTargets by mutableStateOf(remoteTargets)
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface {
                            VersionRow(
                                candidateName = "java",
                                version = localOnlyTem,
                                updateTargets = activeTargets,
                                actions = CatalogActions({}, { _, _, _ -> }),
                                sdkmanHome = "/sdkman",
                                isProtected = false,
                                onClean = { _, _ -> },
                                onUninstall = { _, _ -> },
                                cleanupEligible = false,
                                terminalLaunching = false,
                                terminalResult = null,
                                onOpenTerminal = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Dropdown menu shows only the bounded top-10 curated slice.
            onNodeWithText("Update").performClick()
            waitForIdle()
            onNodeWithText("21.0.6-tem").assertExists()
            onNodeWithText("23.0.6-amzn").assertExists()
            onNodeWithText("23.0.5-amzn").assertDoesNotExist()
            onNodeWithText("23.0.1-amzn").assertDoesNotExist()

            // Emptying update targets while the menu is open must reset updateMenuOpen = false.
            runOnIdle { activeTargets = emptyList() }
            waitForIdle()
            onNodeWithText("Update").assertDoesNotExist()
            onNodeWithText("21.0.6-tem").assertDoesNotExist()

            // Restoring update targets must NOT auto-reopen the dropdown menu.
            runOnIdle { activeTargets = remoteTargets }
            waitForIdle()
            onNodeWithText("Update").assertExists()
            onNodeWithText("21.0.6-tem").assertDoesNotExist()

            // Right-click context menu also enforces the exact bounded slice.
            onNodeWithText("17.0.9-tem").performMouseInput { rightClick() }
            waitForIdle()
            onNodeWithText("Install update 21.0.6-tem").assertExists()
            onNodeWithText("Install update 23.0.6-amzn").assertExists()
            onNodeWithText("Install update 23.0.5-amzn").assertDoesNotExist()
        }

    private fun countPrimaryPixelsOnRowEdges(
        pixels: androidx.compose.ui.graphics.PixelMap,
        primary: Color,
    ): Int {
        var count = 0
        for (x in 0 until pixels.width) {
            for (y in listOf(0, 1, pixels.height - 2, pixels.height - 1)) {
                if (y in 0 until pixels.height && isCloseColor(pixels[x, y], primary)) {
                    count++
                }
            }
        }
        return count
    }

    private fun isCloseColor(
        actual: Color,
        expected: Color,
    ): Boolean =
        abs(actual.red - expected.red) < 0.08f &&
            abs(actual.green - expected.green) < 0.08f &&
            abs(actual.blue - expected.blue) < 0.08f &&
            actual.alpha > 0.8f
}
