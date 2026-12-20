package com.worxbend.zephyr

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import com.worxbend.zephyr.data.BrowserLauncher
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.data.EnvironmentSnapshotExportResult
import com.worxbend.zephyr.data.EnvironmentSnapshotService
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.SdkmanHomeSelectionResult
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.data.SnapshotCandidate
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.BatchUninstallProgress
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanProgress
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.MAX_TOOLCHAIN_PROFILE_NAME_LENGTH
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.SnapshotRestoreProgress
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.UninstallTarget
import com.worxbend.zephyr.domain.VersionStorage
import com.worxbend.zephyr.domain.ZEPHYR_VERSION
import com.worxbend.zephyr.domain.recoveryGuidance
import com.worxbend.zephyr.domain.resumableCommands
import com.worxbend.zephyr.features.catalog.BrowseScreen
import com.worxbend.zephyr.features.catalog.CandidateComparisonScreen
import com.worxbend.zephyr.features.catalog.CandidateDetailScreen
import com.worxbend.zephyr.features.catalog.CatalogActions
import com.worxbend.zephyr.features.catalog.InstalledJdkScreen
import com.worxbend.zephyr.features.catalog.InstalledSdksScreen
import com.worxbend.zephyr.features.maintenance.BatchUninstallScreen
import com.worxbend.zephyr.features.maintenance.LocalOnlyScreen
import com.worxbend.zephyr.features.maintenance.StorageCenterScreen
import com.worxbend.zephyr.features.settings.SettingsScreen
import com.worxbend.zephyr.features.tasks.OperationHistoryScreen
import com.worxbend.zephyr.features.toolchains.EnvironmentSnapshotScreen
import com.worxbend.zephyr.features.toolchains.ProjectToolchainExportScreen
import com.worxbend.zephyr.features.toolchains.ProjectToolchainImportScreen
import com.worxbend.zephyr.features.toolchains.ProjectWorkspacesScreen
import com.worxbend.zephyr.features.toolchains.ToolchainProfilesScreen
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.CollectionViewMode
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.SavedJdkFilter
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.settings.ToolchainProfile
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class HermeticFeatureRoutesTest {
    private val repositoryCalls = RepositoryCallLog()

    @AfterTest
    fun repositoryDoublesReceiveOnlyExpectedCalls() {
        assertEquals(emptyList(), repositoryCalls.unexpectedCalls)
    }

    @Test
    fun actualSettingsRouteLoadsMemoryPortsAndImportsPreferences() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            var result = AppSettings()
            var retries = 0
            setContent {
                MemoryRouteHost(ports) {
                    var settings by remember { mutableStateOf(AppSettings()) }
                    SettingsScreen(
                        settings,
                        { transform ->
                            settings = transform(settings)
                            result = settings
                        },
                        SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save),
                        { retries++ },
                    )
                }
            }
            onNodeWithText("Settings").assertExists()
            onNodeWithText("Retry settings save").performScrollTo().performClick()
            runOnIdle { assertEquals(1, retries) }
            onNodeWithText("Choose SDKMAN home…").performScrollTo().performClick()
            onNodeWithText("chosen-memory-home").performScrollTo().assertExists()
            onNodeWithText("Save proxy").performScrollTo().performClick()
            waitUntil { ports.proxySaveCount == 1 }
            onNodeWithText("Proxy saved in memory").performScrollTo().assertExists()
            onNodeWithText("Import preferences…").performScrollTo().performClick()
            waitUntil { result.themePreference == ThemePreference.Dark }
            onNodeWithText("Imported portable preferences.").performScrollTo().assertExists()
            runOnIdle { assertEquals(2, ports.proxyLoadCount) }
        }

    @Test
    fun actualSettingsRouteDistinguishesFailedLoadFromFailedSave() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            var status: SettingsSaveStatus by mutableStateOf(SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Load))
            setContent { MemoryRouteHost(ports) { SettingsScreen(AppSettings(), {}, status, {}) } }
            onNodeWithText("Saved settings could not be loaded. Existing persisted settings have not been replaced.").assertExists()
            onNodeWithText("Settings saved.").assertDoesNotExist()
            runOnIdle { status = SettingsSaveStatus.Saving(1, 0) }
            onNodeWithText("Saving settings…").assertExists()
            runOnIdle { status = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save) }
            onNodeWithText("Settings have unsaved changes. Saving failed; changes are not durably confirmed.").assertExists()
            onNodeWithText("Settings saved.").assertDoesNotExist()
        }

    @Test
    fun actualProjectImportUsesInjectedChooser() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            setContent { MemoryRouteHost(ports) { ProjectToolchainImportScreen(memoryReady()) } }
            onAllNodesWithText("Choose .sdkmanrc")[0].performClick()
            waitUntil { ports.projectChooseCount == 1 }
            onNodeWithText("memory.sdkmanrc").assertExists()
            onNodeWithText("gradle 9.0").assertExists()
        }

    @Test
    fun actualProjectExportWritesOnlyChosenDefaults() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val candidate = memoryLocalOnlyCandidate().copy(defaultVersion = "9.0")
            setContent { MemoryRouteHost(ports) { ProjectToolchainExportScreen(memoryReady(listOf(candidate)), {}) } }
            onNodeWithText("Export selected (1)").performClick()
            waitUntil { ports.projectWrites.isNotEmpty() }
            runOnIdle { assertEquals(listOf(InstallTarget("gradle", "9.0")), ports.projectWrites) }
            onNodeWithText("Exported 1 defaults to memory.sdkmanrc.").assertExists()
        }

    @Test
    fun actualWorkspaceRouteReadsMemoryProjectAndLaunchesInjectedTerminal() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val reference = ProjectWorkspaceReference("memory.sdkmanrc", "Memory workspace")
            val candidate =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                )
            setContent {
                MemoryRouteHost(ports) {
                    ProjectWorkspacesScreen(memoryReady(listOf(candidate)), {}, AppSettings(projectWorkspaces = listOf(reference)), {})
                }
            }
            onNodeWithText("Memory workspace").assertExists()
            onNodeWithText("Open scoped terminal").performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Memory workspace terminal").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Memory workspace terminal").assertExists()
        }

    @Test
    fun actualSnapshotRouteImportsReviewsAndExportsWithoutDialogs() =
        runDesktopComposeUiTest(width = 1400, height = 1000) {
            val ports = MemoryRouteServices()
            var reviewed = emptyList<PlannedSdkmanCommand>()
            setContent {
                MemoryRouteHost(ports) {
                    EnvironmentSnapshotScreen(memoryReady(listOf(memoryLocalOnlyCandidate())), { reviewed = it }, {}, {})
                }
            }
            onNodeWithText("Import restore…").performClick()
            onNodeWithText("Loaded snapshot with 1 candidate(s).").assertExists()
            onNodeWithText("Restore 2 step(s)").performClick()
            runOnIdle { assertEquals(listOf(SdkmanCommandAction.Install, SdkmanCommandAction.SetDefault), reviewed.map { it.action }) }
            onNodeWithText("Export snapshot").performClick()
            waitUntil { ports.snapshotWrites.isNotEmpty() }
            runOnIdle {
                assertEquals(
                    listOf("default", "protected", "removable"),
                    ports.snapshotWrites
                        .single()
                        .candidates
                        .single()
                        .installedVersions,
                )
            }
        }

    @Test
    fun actualSnapshotRouteAttributesLastRunOnlyToTheImportedSnapshotPlan() =
        runDesktopComposeUiTest(width = 1400, height = 1000) {
            val ports = MemoryRouteServices()
            val unrelatedRun =
                listOf(
                    SnapshotRestoreProgress(
                        PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21.0.5-tem"),
                        BatchItemStatus.Failed,
                    ),
                )
            var progress by mutableStateOf(unrelatedRun)
            setContent {
                MemoryRouteHost(ports) {
                    EnvironmentSnapshotScreen(
                        memoryReady(listOf(memoryLocalOnlyCandidate())).copy(snapshotRestoreProgress = progress),
                        {},
                        {},
                        {},
                    )
                }
            }
            onNodeWithText("Import restore…").performClick()
            onNodeWithText("Restore 2 step(s)").assertExists()
            onNodeWithText("Last run", substring = true).assertDoesNotExist()

            progress =
                listOf(
                    SnapshotRestoreProgress(
                        PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.0"),
                        BatchItemStatus.Succeeded,
                    ),
                    SnapshotRestoreProgress(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                        BatchItemStatus.Indeterminate,
                    ),
                )
            onNodeWithText("Resume 2 step(s)").assertExists()
            onNodeWithText("Last run: 1 succeeded, 1 could not verify").assertExists()
        }

    @Test
    fun actualTaskRouteVerifiesIndeterminateOnlyEntryWithoutReplayEligibility() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original = OperationJournalEntry(42, SdkmanTransaction.Install("gradle", "9.0"), 0)
            val entry =
                original.copy(
                    status = OperationStatus.Interrupted,
                    steps = original.steps.map { it.copy(status = OperationStepStatus.Indeterminate) },
                )
            val reviewed = mutableListOf<Long>()
            assertEquals(emptyList(), entry.resumableCommands())
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry)), {
                    }, {}, { _, _ -> error("Verification is not a recovery command") }, {
                        reviewed +=
                            it
                    })
                }
            }
            onNodeWithText("Review remaining 1").assertDoesNotExist()
            onNodeWithText("Verify outcome").performClick()
            runOnIdle { assertEquals(listOf(42L), reviewed) }
        }

    @Test
    fun actualTaskRouteDisablesVerificationWhileTerminalReceiptIsStillLiveOwned() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original =
                OperationJournalEntry(
                    43,
                    SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "9.0"), InstallTarget("maven", "3.9"))),
                    0,
                )
            val entry =
                original.copy(
                    status = OperationStatus.Interrupted,
                    steps = original.steps.map { if (it.index == 0) it.copy(status = OperationStepStatus.Indeterminate) else it },
                )
            val reviewed = mutableListOf<Long>()
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry), liveOperationIds = setOf(entry.id)), {
                    }, {}, { _, _ -> error("No recovery for a live task") }, {
                        reviewed +=
                            it
                    })
                }
            }
            onNodeWithText("Verify outcome").assertIsNotEnabled().performClick()
            onNodeWithText("Review remaining 1").assertIsNotEnabled().performClick()
            runOnIdle { assertEquals(emptyList(), reviewed) }
        }

    @Test
    fun actualTaskRouteDisablesRecoveryForLiveEntries() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original =
                OperationJournalEntry(
                    1,
                    SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "9.0"), InstallTarget("maven", "3.9"))),
                    0,
                )
            val entry =
                original.copy(
                    steps =
                        original.steps.map {
                            if (it.index ==
                                0
                            ) {
                                it.copy(status = OperationStepStatus.Indeterminate)
                            } else {
                                it
                            }
                        },
                )
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry)), {
                    }, {}, { _, _ -> error("No recovery for a live task") }, { error("No resume for a live task") })
                }
            }
            onNodeWithText("Verify outcome").assertIsNotEnabled().performClick()
            onNodeWithText("Review remaining 1").assertDoesNotExist()
        }

    @Test
    fun actualTaskRouteVerifiesEntryLevelUncertaintyEvenWithoutIndeterminateSteps() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original = OperationJournalEntry(44, SdkmanTransaction.Install("gradle", "9.0"), 0)
            var entry by mutableStateOf(
                original.copy(
                    status = OperationStatus.Indeterminate,
                    steps = original.steps.map { it.copy(status = OperationStepStatus.Succeeded) },
                ),
            )
            val reviewed = mutableListOf<Long>()
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry)), {
                    }, {}, { _, _ -> error("Verification is not a recovery command") }, {
                        reviewed +=
                            it
                    })
                }
            }
            onNodeWithText("Review remaining 1").assertDoesNotExist()
            onNodeWithText("Verify outcome").performClick()
            runOnIdle {
                assertEquals(listOf(44L), reviewed)
                entry = entry.copy(status = OperationStatus.Succeeded)
            }
            onNodeWithText("Verify outcome").assertDoesNotExist()
        }

    @Test
    fun actualTaskRoutePreservesReviewRemainingAlongsideVerificationForMixedSteps() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original =
                OperationJournalEntry(
                    45,
                    SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "9.0"), InstallTarget("maven", "3.9"))),
                    0,
                )
            val entry =
                original.copy(
                    status = OperationStatus.Interrupted,
                    steps =
                        original.steps.map {
                            if (it.index ==
                                0
                            ) {
                                it.copy(status = OperationStepStatus.Indeterminate)
                            } else {
                                it.copy(status = OperationStepStatus.Interrupted)
                            }
                        },
                )
            val reviewed = mutableListOf<Long>()
            assertEquals(listOf(original.steps[1].command), entry.resumableCommands())
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry)), {
                    }, {}, { _, _ -> error("Review must not execute recovery commands") }, {
                        reviewed +=
                            it
                    })
                }
            }
            onNodeWithText("Verify outcome").performClick()
            onNodeWithText("Review remaining 1").performClick()
            runOnIdle { assertEquals(listOf(45L, 45L), reviewed) }
        }

    @Test
    fun actualTaskRouteKeepsReviewRemainingForEligibleStepsWithoutUncertainty() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original = OperationJournalEntry(46, SdkmanTransaction.Install("gradle", "9.0"), 0)
            val entry =
                original.copy(
                    status = OperationStatus.Interrupted,
                    steps =
                        original.steps.map {
                            it.copy(status = OperationStepStatus.Interrupted)
                        },
                )
            val reviewed = mutableListOf<Long>()
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry)), {
                    }, {}, { _, _ -> error("Review must not execute recovery commands") }, {
                        reviewed +=
                            it
                    })
                }
            }
            onNodeWithText("Verify outcome").assertDoesNotExist()
            onNodeWithText("Review remaining 1").performClick()
            runOnIdle { assertEquals(listOf(46L), reviewed) }
        }

    @Test
    fun actualTaskRouteDisablesFailedRecoveryActionsWhileEntryIsLiveOwned() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original = OperationJournalEntry(47, SdkmanTransaction.Install("gradle", "9.0"), 0)
            val entry =
                original.copy(
                    status = OperationStatus.Failed,
                    steps = original.steps.map { it.copy(status = OperationStepStatus.Failed) },
                )
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(memoryReady().copy(operationJournal = listOf(entry), liveOperationIds = setOf(entry.id)), {
                    }, {}, { _, _ -> error("No recovery for a live task") }, { error("No review for a live task") })
                }
            }
            entry.transaction.recoveryGuidance().actions.forEach { action ->
                onNodeWithText(action.label).assertIsNotEnabled().performClick()
            }
            onNodeWithText("Review remaining 1").assertIsNotEnabled().performClick()
        }

    @Test
    fun actualLocalOnlyRouteExcludesDefaultAndProtectedTargets() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val candidate = memoryLocalOnlyCandidate()
            var cleaned = emptyList<String>()
            val ready =
                memoryReady(listOf(candidate)).copy(
                    protectedVersions = setOf(ProtectedVersion("gradle", "protected")),
                    localOnlyScanProgress =
                        LocalOnlyScanProgress(
                            listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, candidate)),
                            false,
                        ),
                )
            setContent {
                MemoryRouteHost(ports) {
                    LocalOnlyScreen(ready, CleanupGracePeriod.Off, emptySet(), {}, {}, {}, { _, versions ->
                        cleaned =
                            versions
                    })
                }
            }
            onNodeWithText("Clean unprotected").performClick()
            runOnIdle { assertEquals(listOf("removable"), cleaned) }
        }

    @Test
    fun actualInstalledTableUsesSameCleanupTargetsAsCards() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val candidate = memoryLocalOnlyCandidate()
            var cleaned = emptyList<String>()
            val ready =
                memoryReady(listOf(candidate)).copy(
                    protectedVersions = setOf(ProtectedVersion("gradle", "protected")),
                    localOnlyScanProgress =
                        LocalOnlyScanProgress(
                            listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, candidate)),
                            false,
                        ),
                )
            setContent {
                MemoryRouteHost(ports) {
                    InstalledSdksScreen(ready, AppSettings(installedViewMode = CollectionViewMode.Table), {}, {}, { _, versions ->
                        cleaned =
                            versions
                    })
                }
            }
            onNodeWithText("Clean").performClick()
            runOnIdle { assertEquals(listOf("removable"), cleaned) }
        }

    @Test
    fun actualLocalOnlyRouteOffersNoCleanupForDefaultOnlyOrStaleEvidence() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val original = memoryLocalOnlyCandidate()
            val candidate =
                original.copy(
                    installedVersions = original.installedVersions.take(1),
                    localOnlyVersions = listOf("default"),
                    localOnlyVersionCount = 1,
                )
            var ready by mutableStateOf(
                memoryReady(listOf(candidate)).copy(
                    localOnlyScanProgress =
                        LocalOnlyScanProgress(
                            listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, candidate)),
                            false,
                        ),
                ),
            )
            setContent {
                MemoryRouteHost(ports) {
                    LocalOnlyScreen(ready, CleanupGracePeriod.Off, emptySet(), {}, {}, {}, { _, _ -> error("No eligible targets") })
                }
            }
            onNodeWithText("Clean unprotected").assertDoesNotExist()
            runOnIdle {
                ready =
                    memoryReady(listOf(original)).copy(
                        localOnlyScanProgress =
                            LocalOnlyScanProgress(
                                listOf(
                                    LocalOnlyCandidateScanProgress(
                                        "gradle",
                                        LocalOnlyCandidateScanStatus.Completed,
                                        original.copy(remoteEvidence = RemoteEvidenceState.LivePartial),
                                    ),
                                ),
                                false,
                            ),
                    )
            }
            onNodeWithText("Clean unprotected").assertDoesNotExist()
            onNodeWithText("Cleanup requires a completed trusted read").assertExists()
        }

    @Test
    fun actualDetailWithoutAuditDoesNotOfferCleanupDespiteLiveRemoteMetadata() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val candidate = memoryLocalOnlyCandidate()
            setContent {
                MemoryRouteHost(ports) {
                    CandidateDetailScreen(
                        memoryReady(listOf(candidate)).copy(selectedCandidate = candidate),
                        "gradle",
                        false,
                        CatalogActions({
                        }, { _, _, _ -> }),
                        { _, _ -> error("Unaudited cleanup") },
                        { _, _ -> },
                    )
                }
            }
            onNodeWithText("Clean").assertDoesNotExist()
            onNodeWithText("removable").assertExists()
        }

    @Test
    fun actualDetailRejectsWrongCandidateSelection() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val wrong = memoryLocalOnlyCandidate().copy(name = "maven", displayName = "Wrong Maven")
            setContent {
                MemoryRouteHost(ports) {
                    CandidateDetailScreen(
                        memoryReady(
                            listOf(memoryLocalOnlyCandidate()),
                        ).copy(selectedCandidate = wrong),
                        "gradle",
                        false,
                        CatalogActions({
                        }, { _, _, _ -> }),
                        { _, _ -> },
                        { _, _ -> },
                    )
                }
            }
            onNodeWithText("Wrong Maven").assertDoesNotExist()
            onNodeWithText("Gradle").assertExists()
        }

    @Test
    fun actualBrowseJdksRejectsMismatchedSelectedCandidate() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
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
            val wrongSelected =
                memoryLocalOnlyCandidate().copy(
                    name = "gradle",
                    displayName = "Wrong Gradle",
                    installedVersions = listOf(CandidateVersion("9.0-wrong", true, true, RemoteAvailability.Available)),
                )
            val viewModel = idleViewModel()
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        BrowseScreen(
                            state = memoryReady(listOf(javaCandidate)).copy(selectedCandidate = wrongSelected),
                            viewModel = viewModel,
                            settings = AppSettings(),
                            onSettingsChange = {},
                            onClean = { _, _ -> },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                onNodeWithText("9.0-wrong").assertDoesNotExist()
                onNodeWithText("21.0.5-tem").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualDetailShowsProgressWhileLoadingMismatchedSelectedCandidate() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val wrongSelected = memoryLocalOnlyCandidate().copy(name = "maven", displayName = "Wrong Maven")
            val gradleCandidate = memoryLocalOnlyCandidate()
            setContent {
                MemoryRouteHost(ports) {
                    CandidateDetailScreen(
                        memoryReady(listOf(gradleCandidate)).copy(
                            selectedCandidate = wrongSelected,
                            detailLoadingCandidate = "gradle",
                        ),
                        "gradle",
                        false,
                        CatalogActions({}, { _, _, _ -> }),
                        { _, _ -> },
                        { _, _ -> },
                    )
                }
            }
            onNodeWithText("removable").assertDoesNotExist()
        }

    @Test
    fun actualSettingsRouteRendersLoadErrorErrorStylingAndDisablesProxyControlsUntilLoaded() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            ports.proxyLoad = { error("Vault locked") }
            var expectedErrorColor = Color.Unspecified
            setContent {
                MemoryRouteHost(ports) {
                    expectedErrorColor = MaterialTheme.colorScheme.error
                    SettingsScreen(
                        settings = AppSettings(),
                        onSettingsChange = {},
                        settingsSaveStatus = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save),
                        onRetrySettingsSave = {},
                    )
                }
            }
            onNodeWithText("Vault locked").assertExists().assertTextColor(expectedErrorColor)
            onNodeWithText("Settings have unsaved changes. Saving failed; changes are not durably confirmed.")
                .assertExists()
                .assertTextColor(expectedErrorColor)
            onNodeWithText("Retry loading service settings").assertExists()
            onNodeWithText("Host").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Save proxy").performScrollTo().assertIsNotEnabled()

            ports.proxyLoad = null
            onNodeWithText("Retry loading service settings").performScrollTo().performClick()
            waitUntil { ports.proxyLoadCount >= 2 }
            onNodeWithText("Vault locked").assertDoesNotExist()
            onNodeWithText("Save proxy").performScrollTo().assertIsEnabled()

            onNodeWithText("Use automatic discovery").performScrollTo().performClick()
            onNodeWithText("Clear failed")
                .performScrollTo()
                .assertExists()
                .assertTextColor(expectedErrorColor)
        }

    @Test
    fun actualSettingsRouteKeepsLoadErrorAndRetryWhileChoosingSdkmanHome() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            ports.proxyLoad = { error("Vault locked") }
            val homeGate = CompletableDeferred<SdkmanHomeSelectionResult>()
            ports.chooseHome = { homeGate.await() }
            setContent { MemoryRouteHost(ports) { SettingsScreen(settings = AppSettings(), onSettingsChange = {}) } }
            onNodeWithText("Vault locked").assertExists()

            onNodeWithText("Choose SDKMAN home…").performScrollTo().performClick()
            onNodeWithText("Choose SDKMAN home…").assertIsNotEnabled()
            onNodeWithText("Loading service settings…").assertDoesNotExist()
            onNodeWithText("Loading…").assertDoesNotExist()
            onNodeWithText("Unavailable").assertExists()
            onNodeWithText("Vault locked").assertExists()
            onNodeWithText("Retry loading service settings").performScrollTo().assertIsNotEnabled()

            homeGate.complete(SdkmanHomeSelectionResult(success = true, path = "gated-memory-home", message = "Selected in memory"))
            waitUntil { onAllNodesWithText("gated-memory-home").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Vault locked").assertExists()
            onNodeWithText("Retry loading service settings").performScrollTo().assertIsEnabled()
        }

    @Test
    fun actualStorageCenterOffersLocalOnlyCleanupReviewOnlyAfterTrustedAudit() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val gradle = memoryLocalOnlyCandidate()
            val inventory =
                StorageInventory(
                    versions =
                        listOf("default", "removable").map { version ->
                            VersionStorage(
                                candidate = "gradle",
                                candidateDisplayName = "Gradle",
                                version = version,
                                measurement = StorageMeasurement.Exact(1_024),
                                isDefault = version == "default",
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.LocalOnly,
                            )
                        },
                    scannedAtEpochMillis = 1,
                )
            val unaudited = memoryReady(listOf(gradle)).copy(storageInventory = inventory)
            var state by mutableStateOf(unaudited)
            val viewModel = idleViewModel()
            try {
                setContent { MemoryRouteHost(ports) { StorageCenterScreen(state, viewModel) } }
                onNodeWithText("Gradle removable").assertExists()
                onNodeWithText("Scan local-only first").assertExists()
                onNodeWithText("Review cleanup").assertDoesNotExist()

                runOnIdle {
                    state =
                        unaudited.copy(
                            localOnlyScanProgress =
                                LocalOnlyScanProgress(
                                    candidates =
                                        listOf(
                                            LocalOnlyCandidateScanProgress(
                                                candidate = "gradle",
                                                status = LocalOnlyCandidateScanStatus.Completed,
                                                finding = gradle,
                                            ),
                                        ),
                                    running = false,
                                ),
                        )
                }
                onNodeWithText("Review cleanup").assertExists()
                onNodeWithText("Scan local-only first").assertDoesNotExist()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualWorkspaceRouteRendersFailedTerminalLaunchInErrorColor() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            ports.launchWorkspaceResult = TerminalLaunchResult(false, "No supported terminal emulator found.")
            val reference = ProjectWorkspaceReference("memory.sdkmanrc", "Memory workspace")
            val candidate =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                )
            var expectedErrorColor = Color.Unspecified
            setContent {
                MemoryRouteHost(ports) {
                    expectedErrorColor = MaterialTheme.colorScheme.error
                    ProjectWorkspacesScreen(
                        memoryReady(listOf(candidate)),
                        {},
                        AppSettings(projectWorkspaces = listOf(reference)),
                        {},
                    )
                }
            }
            onNodeWithText("Open scoped terminal").performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("No supported terminal emulator found.").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("No supported terminal emulator found.")
                .assertExists()
                .assertTextColor(expectedErrorColor)
        }

    @Test
    fun actualToolchainProfilesHandlesEmptyProfileWithoutThrowing() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        ToolchainProfilesScreen(
                            state = memoryReady(),
                            viewModel = viewModel,
                            settings = AppSettings(toolchainProfiles = listOf(ToolchainProfile("Empty", emptyList()))),
                            onSettingsChange = {},
                        )
                    }
                }
                onNodeWithText("Empty").assertExists()
                onNodeWithText("Use as desired").assertIsNotEnabled()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualTaskRouteRendersLedgerErrorPanelAndUnavailableStateInsteadOfEmptyHistory() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            var expectedErrorColor = Color.Unspecified
            var journal by mutableStateOf(emptyList<OperationJournalEntry>())
            setContent {
                MemoryRouteHost(ports) {
                    expectedErrorColor = MaterialTheme.colorScheme.error
                    OperationHistoryScreen(
                        state =
                            memoryReady().copy(
                                operationJournal = journal,
                                operationLedgerError = "Corrupt operation ledger",
                            ),
                        onExport = {},
                        onOpenUpdateCenter = {},
                        onRecovery = { _, _ -> },
                        onResume = {},
                    )
                }
            }
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
            onNodeWithText("Operation ledger unavailable").assertExists().assertTextColor(expectedErrorColor)
            onNodeWithText("Corrupt operation ledger").assertExists().assertTextColor(expectedErrorColor)
            onNodeWithText("Operation history unavailable").assertExists()
            onNodeWithText("No operations yet").assertDoesNotExist()

            runOnIdle {
                journal = listOf(OperationJournalEntry(77, SdkmanTransaction.Install("gradle", "9.0"), 0))
            }
            onNodeWithText("Corrupt operation ledger").assertExists()
            onNodeWithText("Operation history unavailable").assertDoesNotExist()
            onNodeWithText("Install 9.0").assertExists()
        }

    @Test
    fun actualTaskRouteOffersRetrySavingOnlyWhenTheLedgerCanBeRetried() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            var retryAvailable by mutableStateOf(false)
            var liveOperationIds by mutableStateOf(emptySet<Long>())
            var retries = 0
            setContent {
                MemoryRouteHost(ports) {
                    OperationHistoryScreen(
                        state =
                            memoryReady().copy(
                                operationLedgerError = "Task ledger could not be saved: disk full.",
                                operationLedgerRetryAvailable = retryAvailable,
                                liveOperationIds = liveOperationIds,
                            ),
                        onExport = {},
                        onOpenUpdateCenter = {},
                        onRecovery = { _, _ -> },
                        onResume = {},
                        onRetryLedgerSave = { retries += 1 },
                    )
                }
            }
            onNodeWithText("Task ledger could not be saved: disk full.").assertExists()
            onNodeWithText("Retry saving").assertDoesNotExist()

            runOnIdle { retryAvailable = true }
            onNodeWithText("Retry saving").assertIsEnabled().performClick()
            runOnIdle { assertEquals(1, retries) }

            runOnIdle { liveOperationIds = setOf(7L) }
            onNodeWithText("Retry saving").assertIsNotEnabled().performClick()
            runOnIdle { assertEquals(1, retries) }
        }

    @Test
    fun actualDetailShowsUnavailableEmptyStateWithRefreshWhenCandidateMissingAndNotLoading() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val reviewed = mutableListOf<SdkmanTransaction>()
            setContent {
                MemoryRouteHost(ports) {
                    CandidateDetailScreen(
                        state = memoryReady(candidates = emptyList()),
                        candidateName = "gradle",
                        jdk = false,
                        actions = CatalogActions({ reviewed += it }, { _, _, _ -> }),
                        onClean = { _, _ -> },
                        onUninstall = { _, _ -> },
                    )
                }
            }
            onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
            onNodeWithText("Versions unavailable").assertExists()
            onNodeWithText("Refresh metadata").performClick()
            runOnIdle { assertEquals(listOf<SdkmanTransaction>(SdkmanTransaction.RefreshMetadata), reviewed) }
        }

    @Test
    fun actualCatalogRoutesHandleNonStandardVersionNamesWithProtectedVersionsWithoutCrashing() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val javaCandidate =
                Candidate(
                    name = "java",
                    displayName = "JDK",
                    kind = CandidateKind.Jdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available),
                            CandidateVersion("21 custom;bad", true, false, RemoteAvailability.LocalOnly),
                        ),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("21 custom;bad"),
                )
            val gradleCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("9.0", true, true, RemoteAvailability.Available),
                            CandidateVersion("9.0;custom", true, false, RemoteAvailability.LocalOnly),
                        ),
                    defaultVersion = "9.0",
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("9.0;custom"),
                )
            val ready =
                memoryReady(listOf(javaCandidate, gradleCandidate)).copy(
                    protectedVersions = setOf(ProtectedVersion("java", "21.0.5-tem"), ProtectedVersion("gradle", "9.0")),
                )
            var routeMode by mutableStateOf("jdkDetail")
            val viewModel = idleViewModel()
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        when (routeMode) {
                            "jdkDetail" -> {
                                CandidateDetailScreen(
                                    state = ready.copy(selectedCandidate = javaCandidate),
                                    candidateName = "java",
                                    jdk = true,
                                    actions = CatalogActions({}, { _, _, _ -> }),
                                    onClean = { _, _ -> },
                                    onUninstall = { _, _ -> },
                                )
                            }

                            "sdkDetail" -> {
                                CandidateDetailScreen(
                                    state = ready.copy(selectedCandidate = gradleCandidate),
                                    candidateName = "gradle",
                                    jdk = false,
                                    actions = CatalogActions({}, { _, _, _ -> }),
                                    onClean = { _, _ -> },
                                    onUninstall = { _, _ -> },
                                )
                            }

                            "browseJdks" -> {
                                BrowseScreen(
                                    state = ready,
                                    viewModel = viewModel,
                                    settings = AppSettings(),
                                    onSettingsChange = {},
                                    onClean = { _, _ -> },
                                    onUninstall = { _, _ -> },
                                )
                            }

                            else -> {
                                InstalledJdkScreen(
                                    state = ready,
                                    onNavigate = {},
                                    onProtectionChange = { _, _, _ -> },
                                    onClean = { _, _ -> },
                                )
                            }
                        }
                    }
                }
                onNodeWithText("21 custom;bad").assertExists()
                onNodeWithText("Protected").assertExists()

                runOnIdle { routeMode = "sdkDetail" }
                onNodeWithText("9.0;custom").assertExists()
                onNodeWithText("Protected").assertExists()

                runOnIdle { routeMode = "browseJdks" }
                onNodeWithText("21 custom;bad").assertExists()
                onNodeWithText("Protected").assertExists()

                runOnIdle { routeMode = "installedJdk" }
                onNodeWithText("21 custom;bad").assertExists()
                onNodeWithText("Protected").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualBrowseJdksSavedFilterDeleteButtonExposesSemanticDescriptionAndHidesGlyph() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val savedFilter = SavedJdkFilter(name = "LTS Temurin", query = "21", status = "All", providerCode = "tem", sort = "Catalog")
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
            var currentSettings by mutableStateOf(AppSettings(savedJdkFilters = listOf(savedFilter)))
            val viewModel = idleViewModel()
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        BrowseScreen(
                            state = memoryReady(listOf(javaCandidate)),
                            viewModel = viewModel,
                            settings = currentSettings,
                            onSettingsChange = { transform -> currentSettings = transform(currentSettings) },
                            onClean = { _, _ -> },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                onNodeWithText("×").assertDoesNotExist()
                onNodeWithContentDescription("Delete saved filter LTS Temurin").assertExists().performClick()
                runOnIdle { assertTrue(currentSettings.savedJdkFilters.isEmpty()) }
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualVersionRowAndInstalledJdkOffloadTerminalLaunchGateOverlapsAndHandleExceptions() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val launchCount = AtomicInteger(0)
            val versionRowStarted = CompletableDeferred<Unit>()
            val versionRowRelease = CompletableDeferred<Unit>()
            val installedStarted = CompletableDeferred<Unit>()
            val installedRelease = CompletableDeferred<Unit>()
            val launcher =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult = error("UI must use suspending launchAsync")

                    override suspend fun launchAsync(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult =
                        when (launchCount.incrementAndGet()) {
                            1 -> {
                                versionRowStarted.complete(Unit)
                                versionRowRelease.await()
                                TerminalLaunchResult(true, "Opened $candidate $version")
                            }

                            2 -> {
                                installedStarted.complete(Unit)
                                installedRelease.await()
                                throw IllegalStateException("Terminal binary crashed")
                            }

                            else -> {
                                TerminalLaunchResult(true, "Unexpected extra launch")
                            }
                        }

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = TerminalLaunchResult(true, "Workspace")
                }
            val javaCandidate =
                Candidate(
                    name = "java",
                    displayName = "JDK",
                    kind = CandidateKind.Jdk,
                    installedVersions = listOf(CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available)),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            var showInstalled by mutableStateOf(false)
            var expectedErrorColor = Color.Unspecified
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(terminalLauncher = launcher)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            expectedErrorColor = MaterialTheme.colorScheme.error
                            Surface(Modifier.fillMaxSize()) {
                                if (showInstalled) {
                                    InstalledJdkScreen(
                                        state = memoryReady(listOf(javaCandidate)),
                                        onNavigate = {},
                                        onProtectionChange = { _, _, _ -> },
                                        onClean = { _, _ -> },
                                    )
                                } else {
                                    CandidateDetailScreen(
                                        state = memoryReady(listOf(javaCandidate)).copy(selectedCandidate = javaCandidate),
                                        candidateName = "java",
                                        jdk = true,
                                        actions = CatalogActions({}, { _, _, _ -> }),
                                        onClean = { _, _ -> },
                                        onUninstall = { _, _ -> },
                                    )
                                }
                            }
                        }
                    }
                }
                onNodeWithText("Terminal").performClick()
                waitUntil(timeoutMillis = 5_000) { versionRowStarted.isCompleted }
                onNodeWithText("Terminal").assertIsNotEnabled().performClick()
                versionRowRelease.complete(Unit)
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Opened java 21.0.5-tem").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(1, launchCount.get())
                onNodeWithText("Terminal").assertIsEnabled()

                runOnIdle { showInstalled = true }
                onNodeWithText("Terminal").performClick()
                waitUntil(timeoutMillis = 5_000) { installedStarted.isCompleted }
                onNodeWithText("Terminal").assertIsNotEnabled().performClick()
                installedRelease.complete(Unit)
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Terminal binary crashed").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(2, launchCount.get())
                onNodeWithText("Terminal").assertIsEnabled()
                onNodeWithText("Terminal binary crashed")
                    .assertExists()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
                    .assertTextColor(expectedErrorColor)
            } finally {
                versionRowRelease.complete(Unit)
                installedRelease.complete(Unit)
            }
        }

    @Test
    fun actualSnapshotRouteGatesBusyActionsAndInvalidDesiredStates() =
        runDesktopComposeUiTest(width = 1400, height = 1000) {
            val ports = MemoryRouteServices()
            val invalidCandidate =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0;bad", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0;bad",
                )
            val validCandidate =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                )
            var currentCandidates by mutableStateOf(listOf(invalidCandidate))
            var settings by mutableStateOf(AppSettings())
            var nextImport = CompletableDeferred<EnvironmentSnapshot?>()
            var nextExport = CompletableDeferred<EnvironmentSnapshotExportResult?>()
            val snapshotService =
                object : EnvironmentSnapshotService {
                    override suspend fun chooseAndRead(): EnvironmentSnapshot? = nextImport.await()

                    override suspend fun chooseAndWrite(snapshot: EnvironmentSnapshot): EnvironmentSnapshotExportResult? =
                        nextExport.await()
                }
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services.copy(environmentSnapshotService = snapshotService)) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            EnvironmentSnapshotScreen(
                                state = memoryReady(currentCandidates),
                                onReviewRestore = {},
                                onBrowse = {},
                                onSettingsChange = { transform -> settings = transform(settings) },
                            )
                        }
                    }
                }
            }

            onNodeWithText("Nothing to capture").assertExists()
            onNodeWithText("Use current as desired").assertDoesNotExist()
            onNodeWithText("Export snapshot").assertIsNotEnabled()

            onNodeWithText("Import restore…").performClick()
            onNodeWithText("Choosing…").assertIsNotEnabled()
            onNodeWithText("Export snapshot").assertIsNotEnabled()
            nextImport.complete(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 10,
                    candidates = listOf(SnapshotCandidate("gradle", "9.0;bad", listOf("9.0;bad"))),
                ),
            )
            onNodeWithText("Loaded snapshot with 1 candidate(s).").assertExists()
            onNodeWithText("Use imported as desired").assertIsNotEnabled()
            onNodeWithText("Import restore…").assertIsEnabled()
            onNodeWithText("Export snapshot").assertIsNotEnabled()

            nextImport = CompletableDeferred()
            onNodeWithText("Import restore…").performClick()
            nextImport.complete(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 20,
                    candidates = listOf(SnapshotCandidate("gradle", "9.0", listOf("9.0"))),
                ),
            )
            onNodeWithText("Use imported as desired").assertIsEnabled().performClick()
            runOnIdle {
                assertEquals("Snapshot 20", settings.desiredToolchainState?.sourceLabel)
            }
            onNodeWithText("Imported snapshot is now the desired state.").assertExists()

            runOnIdle { currentCandidates = listOf(validCandidate) }
            onNodeWithText("Export snapshot").assertIsEnabled()
            onNodeWithText("Use current as desired").assertIsEnabled().performClick()
            runOnIdle {
                assertEquals(
                    listOf("9.0"),
                    settings.desiredToolchainState
                        ?.candidates
                        ?.single()
                        ?.installedVersions,
                )
            }
            onNodeWithText("Current environment is now the desired state.").assertExists()

            nextImport = CompletableDeferred()
            onNodeWithText("Import restore…").performClick()
            onNodeWithText("Choosing…").assertIsNotEnabled()
            onNodeWithText("Export snapshot").assertIsNotEnabled()
            nextImport.complete(null)
            onNodeWithText("Import restore…").assertIsEnabled()
            onNodeWithText("Export snapshot").assertIsEnabled()

            onNodeWithText("Export snapshot").performClick()
            onNodeWithText("Exporting…").assertIsNotEnabled()
            onNodeWithText("Import restore…").assertIsNotEnabled()
            nextExport.complete(EnvironmentSnapshotExportResult("snap.json", 1, 1))
            onNodeWithText("Exported 1 version(s) to snap.json.").assertExists()
            onNodeWithText("Import restore…").assertIsEnabled()
            onNodeWithText("Export snapshot").assertIsEnabled()
        }

    @Test
    fun actualLocalOnlyRouteDisablesScanAndShowsProgressWhileScanning() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            var scanCalls = 0
            var ready by mutableStateOf(memoryReady().copy(localOnlyScanInProgress = true))
            setContent {
                MemoryRouteHost(ports) {
                    LocalOnlyScreen(
                        state = ready,
                        cleanupGracePeriod = CleanupGracePeriod.Off,
                        reviewDueVersions = emptySet(),
                        onNavigate = {},
                        onScan = { scanCalls++ },
                        onRetryFailed = {},
                        onClean = { _, _ -> },
                    )
                }
            }
            onNodeWithText("Scanning…").assertExists().assertIsNotEnabled().performClick()
            onNodeWithText("Scan again").assertDoesNotExist()
            onNodeWithText("No Local-Only Versions").assertDoesNotExist()
            onNodeWithText("Run scan").assertDoesNotExist()
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            runOnIdle { assertEquals(0, scanCalls) }

            runOnIdle { ready = ready.copy(localOnlyScanInProgress = false) }
            onNodeWithText("Scanning…").assertDoesNotExist()
            onNodeWithText("No Local-Only Versions").assertExists()
            onNodeWithText("Run scan").assertExists()
            onNodeWithText("Scan again").assertIsEnabled().performClick()
            runOnIdle { assertEquals(1, scanCalls) }
        }

    @Test
    fun actualProjectExportPreservesUnchecksAcrossCandidateRefreshes() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val gradle = memoryLocalOnlyCandidate().copy(name = "gradle", displayName = "Gradle", defaultVersion = "9.0")
            val maven = memoryLocalOnlyCandidate().copy(name = "maven", displayName = "Maven", defaultVersion = "3.9")
            val kotlin = memoryLocalOnlyCandidate().copy(name = "kotlin", displayName = "Kotlin", defaultVersion = "2.1.0")
            var candidates by mutableStateOf(listOf(gradle, maven))
            setContent {
                MemoryRouteHost(ports) {
                    ProjectToolchainExportScreen(memoryReady(candidates), {})
                }
            }
            onNodeWithText("Export selected (2)").assertExists()
            onAllNodes(isToggleable())[0].performClick()
            onNodeWithText("Export selected (1)").assertExists()

            runOnIdle { candidates = listOf(gradle, maven, kotlin) }
            onNodeWithText("Export selected (2)").assertExists().performClick()
            waitUntil { ports.projectWrites.isNotEmpty() }
            runOnIdle {
                assertEquals(
                    listOf(InstallTarget("maven", "3.9"), InstallTarget("kotlin", "2.1.0")),
                    ports.projectWrites,
                )
            }
        }

    @Test
    fun actualUpdateCenterPrunesSelectionSynchronouslyAndLabelsCheckboxes() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            mainClock.autoAdvance = false
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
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
            val mavenOld =
                Candidate(
                    name = "maven",
                    displayName = "Maven",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("3.8.8", true, true, RemoteAvailability.Available)),
                    defaultVersion = "3.8.8",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val mavenUpdated =
                mavenOld.copy(
                    installedVersions = listOf(CandidateVersion("3.9.9", true, true, RemoteAvailability.Available)),
                    defaultVersion = "3.9.9",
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
                    CandidateCatalogItem(
                        name = "maven",
                        displayName = "Maven",
                        kind = CandidateKind.Sdk,
                        description = "Build tool",
                        stableVersion = "3.9.9",
                        websiteUrl = null,
                        isInstalled = true,
                    ),
                )
            var currentCandidates by mutableStateOf(listOf(gradleOld, mavenOld))
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        UpdateCenterScreen(
                            state = memoryReady(currentCandidates).copy(catalog = catalog),
                            viewModel = viewModel,
                        )
                    }
                }
                mainClock.advanceTimeByFrame()
                onNodeWithContentDescription("Select Gradle 9.0").assertExists()
                onNodeWithContentDescription("Select Maven 3.9.9").assertExists()

                onNodeWithText("Select all").performClick()
                mainClock.advanceTimeByFrame()
                onNodeWithText("Clear selection").assertExists()
                onNodeWithText("Review selected (2)").assertExists().assertIsEnabled()

                currentCandidates = listOf(gradleOld, mavenUpdated)
                mainClock.advanceTimeByFrame()
                onNodeWithContentDescription("Select Maven 3.9.9").assertDoesNotExist()
                onNodeWithText("Review selected (1)").assertExists().assertIsEnabled()
                onNodeWithText("Clear selection").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualUpdateCenterOffloadsReleaseNotesBrowserLaunch() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("UI must use suspending openHttpsAsync")

                    override suspend fun openHttpsAsync(url: String): Boolean {
                        started.complete(Unit)
                        release.await()
                        return true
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
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(browserLauncher = launcher)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                UpdateCenterScreen(
                                    state = memoryReady(listOf(gradleOld)).copy(catalog = catalog),
                                    viewModel = viewModel,
                                )
                            }
                        }
                    }
                }
                onNodeWithText("Release notes").performClick()
                waitUntil(timeoutMillis = 5_000) { started.isCompleted }
                release.complete(Unit)
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Opened upstream release notes for Gradle.").fetchSemanticsNodes().isNotEmpty()
                }
            } finally {
                release.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun actualHistoryRouteReconcilesRetryViaResumeWhileKeepingCleanLocalOnlyOnRetry() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val batchTransaction =
                SdkmanTransaction.BatchInstall(
                    listOf(InstallTarget("gradle", "9.0"), InstallTarget("maven", "3.9.9")),
                )
            val originalBatch = OperationJournalEntry(102L, batchTransaction, 2_000L)
            val partialBatch =
                originalBatch.copy(
                    status = OperationStatus.Failed,
                    steps =
                        originalBatch.steps.mapIndexed { index, step ->
                            step.copy(
                                status = if (index == 0) OperationStepStatus.Succeeded else OperationStepStatus.Failed,
                            )
                        },
                )
            val cleanTransaction = SdkmanTransaction.CleanLocalOnly("gradle", listOf("removable"))
            val originalClean = OperationJournalEntry(101L, cleanTransaction, 1_000L)
            val failedClean =
                originalClean.copy(
                    status = OperationStatus.Failed,
                    steps = originalClean.steps.map { it.copy(status = OperationStepStatus.Failed) },
                )
            var storedEntries = listOf(partialBatch, failedClean)
            val operationStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = storedEntries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        storedEntries = entries
                    }
                }
            val repository =
                repositoryCalls.repository { method, args ->
                    when (method) {
                        "detect" -> {
                            SdkmanStatus(true, "memory-home")
                        }

                        "cliVersion" -> {
                            "5.18.2"
                        }

                        "installedCandidates" -> {
                            emptyList<Candidate>()
                        }

                        "cachedCatalog" -> {
                            null
                        }

                        "catalog" -> {
                            emptyList<CandidateCatalogItem>()
                        }

                        "checkConnectivity" -> {
                            ConnectivityStatus(
                                ConnectivityState.Online,
                                ConnectivityDiagnostic(ConnectivityRouteKind.Direct, 1_000L, 1L, ConnectivityOutcome.Online),
                            )
                        }

                        "integrityChecks" -> {
                            emptyList<Any>()
                        }

                        "protectedVersions" -> {
                            emptySet<ProtectedVersion>()
                        }

                        "estimateDiskImpact" -> {
                            DiskImpactEstimate(DiskImpactKind.None, confidence = EstimateConfidence.Exact, explanation = "Test")
                        }

                        "commandSatisfaction" -> {
                            val command = args[0] as PlannedSdkmanCommand
                            if (command.candidate == "gradle") CommandSatisfaction.Satisfied else CommandSatisfaction.Unsatisfied
                        }

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            val viewModel =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = UnconfinedTestDispatcher(),
                    operationStore = operationStore,
                )
            try {
                viewModel.navigate(ZephyrRoute.History)
                setContent {
                    MemoryRouteHost(ports) {
                        val uiState by viewModel.state.collectAsState()
                        val ready = uiState as? ZephyrUiState.Ready ?: return@MemoryRouteHost
                        Content(
                            state = ready,
                            viewModel = viewModel,
                            settings = AppSettings(),
                            onSettingsChange = {},
                            onClean = { _, _ -> },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                val retryButtons = onAllNodesWithText("Review and retry")
                retryButtons[0].performClick()
                waitUntil(timeoutMillis = 5_000) {
                    (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction != null
                }
                val reconciled = (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction
                assertEquals(
                    SdkmanTransaction.BatchInstall(listOf(InstallTarget("maven", "3.9.9"))),
                    reconciled,
                )
                viewModel.dismissTransaction()

                retryButtons[1].performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    (viewModel.state.value as ZephyrUiState.Ready).lastOutcome ==
                        "Scan local-only versions again before retrying cleanup."
                }
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualBrowseJdksShowsProgressWhenLoadingAndOffersRefreshWhenUnfilteredEmpty() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val cachedJava =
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
            val emptyJava = cachedJava.copy(installedVersions = emptyList(), defaultVersion = null)
            val wrongSelected = memoryLocalOnlyCandidate().copy(name = "gradle", displayName = "Gradle")
            var readyState by mutableStateOf(
                memoryReady(candidates = emptyList()).copy(detailLoadingCandidate = "java"),
            )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        BrowseScreen(
                            state = readyState,
                            viewModel = viewModel,
                            settings = AppSettings(),
                            onSettingsChange = {},
                            onClean = { _, _ -> },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                onNodeWithContentDescription("In progress; reduced motion").assertExists()
                onNodeWithText("JDK versions unavailable").assertDoesNotExist()
                onNodeWithText("Clear filters").assertDoesNotExist()

                runOnIdle {
                    readyState =
                        memoryReady(candidates = listOf(cachedJava)).copy(
                            selectedCandidate = wrongSelected,
                            detailLoadingCandidate = "java",
                        )
                }
                onNodeWithText("Loading JDK versions…").assertExists()
                onNodeWithContentDescription("In progress; reduced motion").assertExists()
                onNodeWithText("21.0.5-tem").assertExists()

                runOnIdle {
                    readyState =
                        memoryReady(candidates = listOf(emptyJava)).copy(
                            selectedCandidate = emptyJava,
                            detailLoadingCandidate = null,
                        )
                }
                onNodeWithText("No JDK versions available").assertExists()
                onNodeWithText("Refresh metadata").assertExists()
                onNodeWithText("Clear filters").assertDoesNotExist()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualBrowseSdksKeepsPopulatedItemsVisibleDuringBackgroundRefresh() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val item =
                CandidateCatalogItem(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    description = "Build tool",
                    stableVersion = "9.0",
                    websiteUrl = null,
                    isInstalled = true,
                )
            var viewMode by mutableStateOf(CollectionViewMode.Cards)
            var items by mutableStateOf(listOf(item))
            var loading by mutableStateOf(true)
            var refreshes = 0
            setContent {
                MemoryRouteHost(ports) {
                    BrowseScreen(
                        title = "Browse SDKs",
                        subtitle = "Install packages.",
                        items = items,
                        loading = loading,
                        favoriteCandidates = emptySet(),
                        viewMode = viewMode,
                        onViewModeChange = { viewMode = it },
                        onFavoriteChange = { _, _ -> },
                        onOpen = {},
                        onRefresh = { refreshes++ },
                    )
                }
            }
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            onNodeWithText("Gradle").assertExists()

            runOnIdle { viewMode = CollectionViewMode.Table }
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            onNodeWithText("Gradle").assertExists()

            runOnIdle {
                items = emptyList()
                loading = false
            }
            onNodeWithText("SDK catalog unavailable").assertExists()
            onNodeWithText("Refresh metadata").performClick()
            runOnIdle { assertEquals(1, refreshes) }
        }

    @Test
    fun actualToolchainProfilesRendersWarningBadgeForStaleUninstalledDefault() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val staleDefaultGradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", true, false, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val nonDefaultKotlin =
                Candidate(
                    name = "kotlin",
                    displayName = "Kotlin",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("2.1.0", true, false, RemoteAvailability.Available)),
                    defaultVersion = "2.0.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val currentMaven =
                Candidate(
                    name = "maven",
                    displayName = "Maven",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("3.9.9", true, true, RemoteAvailability.Available)),
                    defaultVersion = "3.9.9",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val profile =
                ToolchainProfile(
                    name = "Backend",
                    targets =
                        listOf(
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("kotlin", "2.1.0"),
                            InstallTarget("maven", "3.9.9"),
                        ),
                )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        ToolchainProfilesScreen(
                            state = memoryReady(listOf(staleDefaultGradle, nonDefaultKotlin, currentMaven)),
                            viewModel = viewModel,
                            settings = AppSettings(toolchainProfiles = listOf(profile)),
                            onSettingsChange = {},
                        )
                    }
                }
                onNodeWithContentDescription("Attention: gradle 9.0").assertExists()
                onNodeWithContentDescription("Success: gradle 9.0").assertDoesNotExist()
                onNodeWithContentDescription("Highlighted: kotlin 2.1.0").assertExists()
                onNodeWithContentDescription("Success: maven 3.9.9").assertExists()
                onNodeWithText("Review activation (3)").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualVersionRowLaunchSurvivesLazyItemRecyclingAndUsesAsyncPort() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val launchGate = CompletableDeferred<TerminalLaunchResult>()
            var asyncCalls = 0
            val launcher =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult = error("Expected launchAsync to be called")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = TerminalLaunchResult(true, "Workspace")

                    override suspend fun launchAsync(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult {
                        asyncCalls++
                        return launchGate.await()
                    }
                }
            val gradleCandidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("9.0.0", true, true, RemoteAvailability.Available),
                            CandidateVersion("8.14.0", false, false, RemoteAvailability.Available),
                            CandidateVersion("8.13.0", false, false, RemoteAvailability.Available),
                            CandidateVersion("8.12.0", false, false, RemoteAvailability.Available),
                        ),
                    defaultVersion = "9.0.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services.copy(terminalLauncher = launcher)) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            CandidateDetailScreen(
                                state = memoryReady(listOf(gradleCandidate)).copy(selectedCandidate = gradleCandidate),
                                candidateName = "gradle",
                                jdk = false,
                                actions = CatalogActions({}, { _, _, _ -> }),
                                onClean = { _, _ -> },
                                onUninstall = { _, _ -> },
                            )
                        }
                    }
                }
            }
            onNodeWithText("Terminal").performClick()
            waitUntil(timeoutMillis = 5_000) { asyncCalls == 1 }
            onNodeWithText("Terminal").assertIsNotEnabled()
            onNodeWithContentDescription("In progress; reduced motion").assertExists()

            // Filter out 9.0.0 so its LazyColumn VersionRow is disposed while launch is still in flight.
            onNodeWithText("Search versions").performTextInput("8.14")
            onNodeWithText("9.0.0").assertDoesNotExist()

            launchGate.complete(TerminalLaunchResult(true, "Opened async gradle 9.0.0"))
            onNodeWithText("8.14").performTextInput("nomatch")
            onNodeWithText("Clear search").performClick()

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Opened async gradle 9.0.0").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Opened async gradle 9.0.0")
                .assertExists()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            onNodeWithText("Terminal").assertIsEnabled()
        }

    @Test
    fun actualWorkspaceRouteShowsOpeningStateWhileLaunchInFlightAndPoliteLiveRegion() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val launchGate = CompletableDeferred<TerminalLaunchResult>()
            val launcher =
                object : TerminalLauncher {
                    override fun launch(
                        sdkmanHome: String,
                        candidate: String,
                        version: String,
                    ): TerminalLaunchResult = TerminalLaunchResult(true, "Unused")

                    override fun launchWorkspace(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = error("Expected launchWorkspaceAsync to be called")

                    override suspend fun launchWorkspaceAsync(
                        sdkmanHome: String,
                        workingDirectory: String,
                        targets: List<InstallTarget>,
                    ): TerminalLaunchResult = launchGate.await()
                }
            val reference = ProjectWorkspaceReference("memory.sdkmanrc", "Memory workspace")
            val candidate =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                )
            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services.copy(terminalLauncher = launcher)) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            ProjectWorkspacesScreen(
                                state = memoryReady(listOf(candidate)),
                                onReviewMissing = {},
                                settings = AppSettings(projectWorkspaces = listOf(reference)),
                                onSettingsChange = {},
                            )
                        }
                    }
                }
            }
            onNodeWithText("Open scoped terminal").assertIsEnabled().performClick()
            onNodeWithText("Opening…").assertExists().assertIsNotEnabled()
            onNodeWithText("Open scoped terminal").assertDoesNotExist()

            launchGate.complete(TerminalLaunchResult(false, "No workspace terminal available"))
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("No workspace terminal available").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Open scoped terminal").assertExists().assertIsEnabled()
            onNodeWithText("No workspace terminal available")
                .assertExists()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }

    @Test
    fun actualSettingsShowsInitialLoadProgressAndFeedbackRoutesExposePoliteLiveRegion() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val proxyGate = CompletableDeferred<ProxyConfiguration>()
            ports.proxyLoad = { proxyGate.await() }
            ports.chooseProject = { error("Corrupt .sdkmanrc file") }
            val candidate = memoryLocalOnlyCandidate().copy(defaultVersion = "9.0")
            var screen by mutableStateOf("settings")
            setContent {
                MemoryRouteHost(ports) {
                    when (screen) {
                        "settings" -> {
                            SettingsScreen(
                                settings = AppSettings(),
                                onSettingsChange = {},
                                settingsSaveStatus = SettingsSaveStatus.Saved(1),
                                onRetrySettingsSave = {},
                            )
                        }

                        "import" -> {
                            ProjectToolchainImportScreen(memoryReady())
                        }

                        "export" -> {
                            ProjectToolchainExportScreen(memoryReady(listOf(candidate)), {})
                        }

                        else -> {
                            EnvironmentSnapshotScreen(memoryReady(listOf(candidate)), {}, {}, {})
                        }
                    }
                }
            }
            val politeLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            onNodeWithText("Loading service settings…").assertExists().assert(politeLiveRegion)
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            onNodeWithText("Settings saved.").assertExists().assert(politeLiveRegion)

            proxyGate.complete(ProxyConfiguration(host = "loaded-proxy"))
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Loading service settings…").fetchSemanticsNodes().isEmpty()
            }

            runOnIdle { screen = "import" }
            onAllNodesWithText("Choose .sdkmanrc")[0].performClick()
            onNodeWithText("Corrupt .sdkmanrc file").assertExists().assert(politeLiveRegion)

            runOnIdle { screen = "export" }
            onNodeWithText("Export selected (1)").performClick()
            onNodeWithText("Exported 1 defaults to memory.sdkmanrc.").assertExists().assert(politeLiveRegion)

            runOnIdle { screen = "snapshot" }
            onNodeWithText("Import restore…").performClick()
            onNodeWithText("Loaded snapshot with 1 candidate(s).").assertExists().assert(politeLiveRegion)
        }

    @Test
    fun actualToolchainProfilesDistinguishesEmptyInvalidAndValidActiveProfiles() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val activeGradle =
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
            var profiles by mutableStateOf(
                listOf(ToolchainProfile("Empty profile", emptyList())),
            )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        ToolchainProfilesScreen(
                            state = memoryReady(listOf(activeGradle)),
                            viewModel = viewModel,
                            settings = AppSettings(toolchainProfiles = profiles),
                            onSettingsChange = {},
                        )
                    }
                }
                onNodeWithText("No valid targets").assertExists()
                onNodeWithContentDescription("Success: Active").assertDoesNotExist()
                onNodeWithText("Use as desired").assertIsNotEnabled()

                runOnIdle {
                    profiles = listOf(ToolchainProfile("Broken profile", listOf(InstallTarget("gradle", "9.0;bad"))))
                }
                onNodeWithContentDescription("Attention: Invalid targets").assertExists()
                onNodeWithContentDescription("Success: Active").assertDoesNotExist()
                onNodeWithText("Use as desired").assertIsNotEnabled()

                runOnIdle {
                    profiles = listOf(ToolchainProfile("Valid active", listOf(InstallTarget("gradle", "9.0"))))
                }
                onNodeWithContentDescription("Success: Active").assertExists()
                onNodeWithText("1 target(s) active").assertExists()
                onNodeWithText("Use as desired").assertIsEnabled()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualDynamicUpperPanelsRemainBoundedWithoutCollapsingPrimaryLists() =
        runDesktopComposeUiTest(width = 1150, height = 700) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val manyVersions =
                (1..60).map { index ->
                    CandidateVersion(
                        version = "21.0.$index-tem",
                        isInstalled = index <= 2,
                        isDefault = index == 1,
                        remoteAvailability = RemoteAvailability.Available,
                    )
                }
            val manyJavaCandidate =
                Candidate(
                    name = "java",
                    displayName = "Java",
                    kind = CandidateKind.Jdk,
                    installedVersions = manyVersions,
                    defaultVersion = "21.0.1-tem",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            ports.project =
                SdkmanRcDocument(
                    fileName = "noisy.sdkmanrc",
                    targets = listOf(InstallTarget("gradle", "9.0")),
                    warnings = (1..50).map { line -> "Line $line: ignored malformed entry" },
                )
            ports.snapshot =
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 99,
                    candidates =
                        (1..20).map { index ->
                            SnapshotCandidate(
                                candidate = "sdk$index",
                                defaultVersion = "1.0.$index",
                                installedVersions = listOf("1.0.$index", "2.0.$index"),
                            )
                        },
                )
            val batchProgress =
                (1..40).map { index ->
                    BatchUninstallProgress(
                        target = UninstallTarget("gradle", "8.$index.0"),
                        status = if (index == 1) BatchItemStatus.Running else BatchItemStatus.Pending,
                        outcome = "Step $index",
                    )
                }
            val installedGradle = memoryLocalOnlyCandidate()
            var route by mutableStateOf("compare")
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        when (route) {
                            "compare" -> {
                                CandidateComparisonScreen(
                                    state = memoryReady(listOf(manyJavaCandidate)),
                                    viewModel = viewModel,
                                )
                            }

                            "import" -> {
                                ProjectToolchainImportScreen(memoryReady())
                            }

                            "snapshot" -> {
                                EnvironmentSnapshotScreen(
                                    state = memoryReady(listOf(installedGradle)),
                                    onReviewRestore = {},
                                    onBrowse = {},
                                    onSettingsChange = {},
                                )
                            }

                            else -> {
                                BatchUninstallScreen(
                                    state = memoryReady(listOf(installedGradle)).copy(batchUninstallProgress = batchProgress),
                                    viewModel = viewModel,
                                )
                            }
                        }
                    }
                }
                // Comparison table remains visible despite 60 version checkboxes above it.
                onNodeWithText("Vendor").assertIsDisplayed()
                onNodeWithText("Protected").assertIsDisplayed()
                assertTrue(onNodeWithText("Vendor").fetchSemanticsNode().boundsInRoot.height > 0f)

                runOnIdle { route = "import" }
                onAllNodesWithText("Choose .sdkmanrc")[0].performClick()
                waitUntil { ports.projectChooseCount == 1 }
                onNodeWithText("Parser warnings").assertIsDisplayed()
                onNodeWithText("gradle 9.0").assertIsDisplayed()

                runOnIdle { route = "snapshot" }
                onNodeWithText("Import restore…").performClick()
                onNodeWithText("Restore preview").assertIsDisplayed()
                onNodeWithText("Gradle").assertIsDisplayed()

                runOnIdle { route = "batch" }
                onNodeWithText("Batch progress").assertIsDisplayed()
                onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
                onNodeWithText("removable").assertIsDisplayed()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualBrowseJdksUsesSelectedJdkPackageForCleanupEligibility() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val staleSummaryJava =
                Candidate(
                    name = "java",
                    displayName = "Java",
                    kind = CandidateKind.Jdk,
                    installedVersions = listOf(CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available)),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val detailedLocalOnlyJava =
                Candidate(
                    name = "java",
                    displayName = "Java",
                    kind = CandidateKind.Jdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("21.0.5-tem", true, true, RemoteAvailability.Available),
                            CandidateVersion("17.0.1-local", true, false, RemoteAvailability.LocalOnly),
                        ),
                    defaultVersion = "21.0.5-tem",
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("17.0.1-local"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val promotedDefaultJava =
                detailedLocalOnlyJava.copy(
                    installedVersions =
                        listOf(
                            CandidateVersion("21.0.5-tem", true, false, RemoteAvailability.Available),
                            CandidateVersion("17.0.1-local", true, true, RemoteAvailability.LocalOnly),
                        ),
                    defaultVersion = "17.0.1-local",
                )
            val scanProgress =
                LocalOnlyScanProgress(
                    listOf(LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, detailedLocalOnlyJava)),
                    false,
                )
            var readyState by mutableStateOf(
                memoryReady(listOf(staleSummaryJava)).copy(
                    selectedCandidate = detailedLocalOnlyJava,
                    localOnlyScanProgress = scanProgress,
                ),
            )
            var cleaned = emptyList<String>()
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        BrowseScreen(
                            state = readyState,
                            viewModel = viewModel,
                            settings = AppSettings(),
                            onSettingsChange = {},
                            onClean = { _, versions -> cleaned = versions },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                onNodeWithText("Clean").assertExists().performClick()
                runOnIdle { assertEquals(listOf("17.0.1-local"), cleaned) }

                // Even if state.candidates still lists 17.0.1-local as removable, selectedCandidate governs cleanup eligibility.
                runOnIdle {
                    readyState =
                        memoryReady(listOf(detailedLocalOnlyJava)).copy(
                            selectedCandidate = promotedDefaultJava,
                            localOnlyScanProgress = scanProgress,
                        )
                }
                onNodeWithText("Clean").assertDoesNotExist()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualSettingsDoesNotDisplayAutomaticDiscoveryBeforeServiceSettingsLoad() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            ports.home = null
            val loadGate = CompletableDeferred<ProxyConfiguration>()
            ports.proxyLoad = { loadGate.await() }
            setContent {
                MemoryRouteHost(ports) {
                    SettingsScreen(
                        settings = AppSettings(),
                        onSettingsChange = {},
                    )
                }
            }
            onNodeWithText("Loading…").performScrollTo().assertExists()
            onNodeWithText("Automatic discovery").assertDoesNotExist()

            loadGate.completeExceptionally(IllegalStateException("Vault unavailable"))
            onNodeWithText("Unavailable").performScrollTo().assertExists()
            onNodeWithText("Automatic discovery").assertDoesNotExist()

            ports.proxyLoad = null
            onNodeWithText("Retry loading service settings").performScrollTo().performClick()
            waitUntil { ports.proxyLoadCount >= 2 }
            onNodeWithText("Automatic discovery").performScrollTo().assertExists()
        }

    @Test
    fun actualCandidateDetailNavigationToAnotherCandidateStartsWithClearSearch() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()

            fun sdk(name: String) =
                Candidate(
                    name = name,
                    displayName = name.replaceFirstChar(Char::uppercase),
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf("1.0", "1.1", "2.0", "2.1").map { version ->
                            CandidateVersion(version, true, version == "2.1", RemoteAvailability.Available)
                        },
                    defaultVersion = "2.1",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val gradle = sdk("gradle")
            val maven = sdk("maven")
            var candidateName by mutableStateOf("gradle")
            setContent {
                MemoryRouteHost(ports) {
                    val candidate = if (candidateName == maven.name) maven else gradle
                    // Same call site for both candidates, as in the SdkDetail route.
                    CandidateDetailScreen(
                        state = memoryReady(listOf(gradle, maven)).copy(selectedCandidate = candidate),
                        candidateName = candidateName,
                        jdk = false,
                        actions = CatalogActions({}, { _, _, _ -> }),
                        onClean = { _, _ -> },
                        onUninstall = { _, _ -> },
                    )
                }
            }
            onNodeWithText("Search versions").performTextInput("2.1")
            onNodeWithText("1.0").assertDoesNotExist()
            onNodeWithContentDescription("Clear search").assertExists()

            runOnIdle { candidateName = maven.name }
            onNodeWithText("SDKMAN key: maven").assertExists()
            onNodeWithContentDescription("Clear search").assertDoesNotExist()
            onNodeWithText("Search versions").assertExists()
            onNodeWithText("1.0").assertExists()
            onNodeWithText("2.0").assertExists()
        }

    @Test
    fun actualSnapshotRouteRendersCandidatesRemovedSinceBaselineEvenWhenNothingIsInstalled() =
        runDesktopComposeUiTest(width = 1400, height = 1000) {
            val ports = MemoryRouteServices()
            val gradle =
                memoryLocalOnlyCandidate().copy(
                    installedVersions = listOf(CandidateVersion("9.0", true, true, RemoteAvailability.Available)),
                    defaultVersion = "9.0",
                )
            val maven =
                gradle.copy(
                    name = "maven",
                    displayName = "Maven",
                    installedVersions = listOf(CandidateVersion("3.9.9", true, true, RemoteAvailability.Available)),
                    defaultVersion = "3.9.9",
                )
            var candidates by mutableStateOf(listOf(gradle, maven))
            setContent {
                MemoryRouteHost(ports) {
                    EnvironmentSnapshotScreen(memoryReady(candidates), {}, {}, {})
                }
            }
            onNodeWithText("Capture baseline").performClick()
            onNodeWithText("0 changed").assertExists()
            onNodeWithText("Removed since baseline").assertDoesNotExist()

            runOnIdle { candidates = listOf(gradle) }
            onNodeWithText("1 changed").assertExists()
            onNodeWithText("Removed since baseline").assertExists()
            onNodeWithText("default 3.9.9 → none • removed 3.9.9").assertExists()

            runOnIdle { candidates = emptyList() }
            onNodeWithText("2 changed").assertExists()
            onNodeWithText("Nothing to capture").assertExists()
            assertEquals(2, onAllNodesWithText("Removed since baseline").fetchSemanticsNodes().size)
            onNodeWithText("default 9.0 → none • removed 9.0").assertExists()
            onNodeWithText("default 3.9.9 → none • removed 3.9.9").assertExists()
        }

    @Test
    fun nativeCoreCopyAppearsAcrossSettingsOverviewDiagnosticsAndAboutRoutes() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            var route by mutableStateOf("settings")
            var cliVersion by mutableStateOf<String?>("Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)")
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        val ready =
                            memoryReady().copy(
                                sdkmanStatus =
                                    SdkmanStatus(
                                        isInstalled = true,
                                        home = "memory-home",
                                        cliVersion = cliVersion,
                                    ),
                            )
                        when (route) {
                            "settings" -> {
                                SettingsScreen(
                                    settings = AppSettings(),
                                    onSettingsChange = {},
                                )
                            }

                            "overview" -> {
                                OverviewScreen(
                                    state = ready,
                                    viewModel = viewModel,
                                    settings = AppSettings(),
                                    onSettingsChange = {},
                                )
                            }

                            "diagnostics" -> {
                                DiagnosticsScreen(
                                    state = ready,
                                    onRunConnectionDiagnostics = {},
                                    onRefreshIntegrity = {},
                                    onExportDiagnostics = {},
                                )
                            }

                            else -> {
                                AboutScreen(state = ready)
                            }
                        }
                    }
                }

                onNodeWithText(
                    "Any real, non-symlink directory containing candidates/ is accepted; " +
                        "bin/sdkman-init.sh is optional and validated safely when present.",
                ).performScrollTo().assertExists()
                onNodeWithText("Selection is accepted only when bin/sdkman-init.sh and candidates/ are present.")
                    .assertDoesNotExist()
                onNodeWithText("Use proxy for Zephyr's SDKMAN API v2 requests and downloads")
                    .performScrollTo()
                    .assertExists()
                onNodeWithText("Use proxy for SDKMAN network commands").assertDoesNotExist()

                runOnIdle { route = "overview" }
                onNodeWithText("SDKMAN engine ready").performScrollTo().assertExists()
                onNodeWithText("CLI version available").assertDoesNotExist()
                onNodeWithText("Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)").performScrollTo().assertExists()

                runOnIdle { cliVersion = null }
                onNodeWithText("Zephyr Native Core (version unavailable)").performScrollTo().assertExists()
                onNodeWithText("SDKMAN version unknown").assertDoesNotExist()

                runOnIdle {
                    cliVersion = "Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)"
                    route = "diagnostics"
                }
                onNodeWithText("SDKMAN engine").assertExists()
                onNodeWithContentDescription("Copy SDKMAN engine").assertExists()
                onNodeWithText("CLI version").assertDoesNotExist()
                onNodeWithText("Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)").assertExists()
                onNodeWithText("SDKMAN API v2 catalog and verification state").assertExists()
                onNodeWithText("SDKMAN verification & sync").assertExists()
                onNodeWithText("Catalog and updater state").assertDoesNotExist()
                onNodeWithText("SDKMAN update").assertDoesNotExist()

                runOnIdle { route = "about" }
                onNodeWithText("Version $ZEPHYR_VERSION").performScrollTo().assertExists()
                onNodeWithText("native Kotlin SDKMAN API v2 core", substring = true).performScrollTo().assertExists()
                onNodeWithText("\$SDKMAN_DIR interoperability", substring = true).assertExists()
                onNodeWithText("delegates package management to SDKMAN", substring = true).assertDoesNotExist()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualToolchainProfilesAndWorkspacesHandleDuplicateAndBlankKeysSafely() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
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
            val maven =
                Candidate(
                    name = "maven",
                    displayName = "Maven",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("3.9.9", true, true, RemoteAvailability.Available)),
                    defaultVersion = "3.9.9",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            var route by mutableStateOf("profiles")
            var settings by mutableStateOf(
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile("", listOf(InstallTarget("gradle", "9.0"))),
                            ToolchainProfile("", listOf(InstallTarget("maven", "3.9.9"))),
                            ToolchainProfile("Backend", listOf(InstallTarget("gradle", "9.0"))),
                            ToolchainProfile("Backend", listOf(InstallTarget("maven", "3.9.9"))),
                        ),
                    projectWorkspaces =
                        listOf(
                            ProjectWorkspaceReference("memory.sdkmanrc", "Workspace One"),
                            ProjectWorkspaceReference("memory.sdkmanrc", "Workspace Duplicate"),
                        ),
                ),
            )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        if (route == "profiles") {
                            ToolchainProfilesScreen(
                                state = memoryReady(listOf(gradle, maven)),
                                viewModel = viewModel,
                                settings = settings,
                                onSettingsChange = { transform -> settings = transform(settings) },
                            )
                        } else {
                            ProjectWorkspacesScreen(
                                state = memoryReady(listOf(gradle, maven)),
                                onReviewMissing = {},
                                settings = settings,
                                onSettingsChange = { transform -> settings = transform(settings) },
                            )
                        }
                    }
                }

                assertEquals(2, onAllNodesWithText("Backend").fetchSemanticsNodes().size)
                assertEquals(4, onAllNodesWithText("Delete profile").fetchSemanticsNodes().size)

                onAllNodesWithText("Delete profile")[3].performClick()
                runOnIdle {
                    assertEquals(3, settings.toolchainProfiles.size)
                    assertEquals(
                        listOf(
                            ToolchainProfile("", listOf(InstallTarget("gradle", "9.0"))),
                            ToolchainProfile("", listOf(InstallTarget("maven", "3.9.9"))),
                            ToolchainProfile("Backend", listOf(InstallTarget("gradle", "9.0"))),
                        ),
                        settings.toolchainProfiles,
                    )
                }

                runOnIdle { route = "workspaces" }
                assertEquals(2, onAllNodesWithText("Remove").fetchSemanticsNodes().size)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualUpdateCenterKeepsProgressVisibleWithPoliteLiveRegionWhenUpdatesBecomeEmpty() =
        runDesktopComposeUiTest(width = 1100, height = 700) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val gradleCurrent =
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
            val progress =
                listOf(
                    SnapshotRestoreProgress(
                        command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.0"),
                        status = BatchItemStatus.Succeeded,
                        outcome = "Installed gradle 9.0",
                    ),
                    SnapshotRestoreProgress(
                        command = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                        status = BatchItemStatus.Indeterminate,
                        outcome = "Outcome requires verification",
                    ),
                )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        UpdateCenterScreen(
                            state =
                                memoryReady(listOf(gradleCurrent)).copy(
                                    catalog = catalog,
                                    updateActivationProgress = progress,
                                ),
                            viewModel = viewModel,
                        )
                    }
                }
                onNodeWithText("Toolchain is current").assertIsDisplayed()
                onNodeWithText("Update progress").assertIsDisplayed()
                onNodeWithText("Install: gradle 9.0").assertIsDisplayed()
                onNodeWithText("Installed gradle 9.0").assertIsDisplayed()
                onNodeWithText("Outcome requires verification").assertIsDisplayed()
                onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun overviewFavoritedJavaNavigatesToJdkDetailRoute() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val repository =
                repositoryCalls.repository { method, _ ->
                    when (method) {
                        "detect" -> SdkmanStatus(true, "memory-home")
                        "cliVersion" -> "5.19.0"
                        "installedCandidates" -> emptyList<Any>()
                        "cachedCatalog" -> null
                        "catalog" -> emptyList<Any>()
                        "checkConnectivity" -> ConnectivityStatus(ConnectivityState.Online)
                        "mergedCandidate" -> null
                        "integrityChecks" -> emptyList<Any>()
                        "protectedVersions" -> emptySet<Any>()
                        else -> repositoryCalls.reject(method)
                    }
                }
            val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
            try {
                assertEquals(ZephyrRoute.JdkDetail("java"), detailRouteFor("java", null))
                assertEquals(ZephyrRoute.JdkDetail("custom-jdk"), detailRouteFor("custom-jdk", CandidateKind.Jdk))
                assertEquals(ZephyrRoute.SdkDetail("gradle"), detailRouteFor("gradle", CandidateKind.Sdk))

                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    MemoryRouteHost(ports) {
                        OverviewScreen(
                            state = ready,
                            viewModel = viewModel,
                            settings = AppSettings(favoriteCandidates = setOf("java", "gradle")),
                            onSettingsChange = {},
                        )
                    }
                }
                waitForIdle()

                onNodeWithText("JDK").performScrollTo().performClick()
                waitForIdle()
                assertEquals(ZephyrRoute.JdkDetail("java"), (viewModel.state.value as ZephyrUiState.Ready).route)

                onNodeWithText("Gradle").performScrollTo().performClick()
                waitForIdle()
                assertEquals(ZephyrRoute.SdkDetail("gradle"), (viewModel.state.value as ZephyrUiState.Ready).route)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualDiagnosticsScreenDistinguishesIndeterminateAndDefiniteSelfUpdateFailure() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            var selfUpdateStatus: SdkmanSelfUpdateStatus by mutableStateOf(
                SdkmanSelfUpdateStatus.Failed("Verification interrupted", indeterminate = true),
            )
            setContent {
                MemoryRouteHost(ports) {
                    DiagnosticsScreen(
                        state =
                            memoryReady().copy(
                                sdkmanStatus =
                                    SdkmanStatus(
                                        isInstalled = true,
                                        home = "memory-home",
                                        selfUpdateStatus = selfUpdateStatus,
                                    ),
                            ),
                        onRunConnectionDiagnostics = {},
                        onRefreshIntegrity = {},
                        onExportDiagnostics = {},
                    )
                }
            }
            onNodeWithText("could not verify").assertExists()
            onNodeWithText("failed").assertDoesNotExist()

            runOnIdle {
                selfUpdateStatus = SdkmanSelfUpdateStatus.Failed("Definite checksum failure", indeterminate = false)
            }
            onNodeWithText("failed").assertExists()
            onNodeWithText("could not verify").assertDoesNotExist()
        }

    @Test
    fun actualBrowseJdksSanitizesControlCharactersInSavedFilterNames() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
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
            var currentSettings by mutableStateOf(AppSettings())
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        BrowseScreen(
                            state = memoryReady(listOf(javaCandidate)).copy(selectedCandidate = javaCandidate),
                            viewModel = viewModel,
                            settings = currentSettings,
                            onSettingsChange = { transform -> currentSettings = transform(currentSettings) },
                            onClean = { _, _ -> },
                            onUninstall = { _, _ -> },
                        )
                    }
                }
                onNodeWithText("Search JDKs").performTextInput("21")
                onNodeWithText("Filter name").performTextInput("  LTS\u0000\n\t Temurin\u001F  ")
                onNodeWithText("Save filter").performClick()
                runOnIdle {
                    assertEquals(1, currentSettings.savedJdkFilters.size)
                    assertEquals("LTS Temurin", currentSettings.savedJdkFilters.single().name)
                }
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun overviewDesiredStateRepairActivationClampsMaxLengthSourceLabelSafely() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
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

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
            val maxLengthLabel = "P".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
            val desired =
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Profile,
                    sourceLabel = maxLengthLabel,
                    candidates = listOf(DesiredCandidateState("gradle", "9.0", listOf("9.0"))),
                )
            try {
                setContent {
                    val uiState by viewModel.state.collectAsState()
                    val ready = uiState as? ZephyrUiState.Ready ?: return@setContent
                    MemoryRouteHost(ports) {
                        OverviewScreen(
                            state = ready,
                            viewModel = viewModel,
                            settings = AppSettings(desiredToolchainState = desired),
                            onSettingsChange = {},
                        )
                    }
                }
                waitForIdle()
                onNodeWithText("Review repair (2)").performScrollTo().performClick()
                waitForIdle()
                val pending = (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction
                assertTrue(pending is SdkmanTransaction.ToolchainActivation)
                assertTrue(pending.profileName.length <= MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
                assertEquals(2, pending.commands.size)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun actualSettingsRouteDisablesWritesAndUsesAccurateRetryLabelsDuringFailedLoadAndLoading() =
        runDesktopComposeUiTest(width = 1000, height = 900) {
            val ports = MemoryRouteServices()
            var status: SettingsSaveStatus by mutableStateOf(SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Load))
            var retries = 0
            var settingsMutations = 0
            setContent {
                MemoryRouteHost(ports) {
                    SettingsScreen(
                        settings = AppSettings(navigationWidthDp = 280),
                        onSettingsChange = { settingsMutations++ },
                        settingsSaveStatus = status,
                        onRetrySettingsSave = { retries++ },
                    )
                }
            }

            onNodeWithText("Retry loading settings").assertExists().performClick()
            onNodeWithText("Retry settings save").assertDoesNotExist()
            runOnIdle { assertEquals(1, retries) }

            onNodeWithText("Dark").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Reset width").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Every 6 hours").performScrollTo().assertIsNotEnabled()
            onNodeWithContentDescription("Show SDKMAN home path").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Import preferences…").performScrollTo().assertIsNotEnabled().performClick()
            onNodeWithText("Imported portable preferences.").assertDoesNotExist()
            runOnIdle { assertEquals(0, settingsMutations) }

            runOnIdle { status = SettingsSaveStatus.Loading }
            onNodeWithText("Loading saved settings…").performScrollTo().assertExists()
            onNodeWithText("Dark").performScrollTo().assertIsNotEnabled()
            onNodeWithText("Import preferences…").performScrollTo().assertIsNotEnabled()

            runOnIdle { status = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Transform) }
            onNodeWithText("Retry").performScrollTo().assertExists().performClick()
            onNodeWithText("Retry loading settings").assertDoesNotExist()
            onNodeWithText("Retry settings save").assertDoesNotExist()
            runOnIdle { assertEquals(2, retries) }
            onNodeWithText("Import preferences…").performScrollTo().assertIsEnabled()

            runOnIdle { status = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save) }
            onNodeWithText("Retry settings save").performScrollTo().assertExists().performClick()
            runOnIdle { assertEquals(3, retries) }
            onNodeWithText("Dark").performScrollTo().assertIsEnabled()
            onNodeWithText("Import preferences…").performScrollTo().assertIsEnabled()
        }

    @Test
    fun overviewScreenClassifiesSdkmanIntegrityHonestlyAcrossEmptyWarningFailedAndPassedStates() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            var checks by mutableStateOf<List<IntegrityCheck>>(emptyList())
            val passedCheck =
                IntegrityCheck(
                    id = IntegrityCheckId.RequiredScripts,
                    title = "SDKMAN home",
                    status = IntegrityStatus.Passed,
                    detail = "Verified",
                )
            val warningCheck =
                IntegrityCheck(
                    id = IntegrityCheckId.DefaultLinks,
                    title = "SDKMAN defaults",
                    status = IntegrityStatus.Warning,
                    detail = "Optional link missing",
                )
            val failedCheck =
                IntegrityCheck(
                    id = IntegrityCheckId.CandidatesDirectory,
                    title = "Candidates directory",
                    status = IntegrityStatus.Failed,
                    detail = "Broken symlink",
                )
            try {
                setContent {
                    MemoryRouteHost(ports) {
                        OverviewScreen(
                            state = memoryReady().copy(integrityChecks = checks),
                            viewModel = viewModel,
                            settings = AppSettings(),
                            onSettingsChange = {},
                        )
                    }
                }

                onNode(hasText("SDKMAN integrity unavailable") and hasContentDescription("Unknown status"))
                    .performScrollTo()
                    .assertExists()

                runOnIdle { checks = listOf(passedCheck, warningCheck) }
                onNode(hasText("SDKMAN integrity") and hasContentDescription("Attention status"))
                    .performScrollTo()
                    .assertExists()

                runOnIdle { checks = listOf(passedCheck, warningCheck, failedCheck) }
                onNode(hasText("SDKMAN integrity") and hasContentDescription("Error status"))
                    .performScrollTo()
                    .assertExists()

                runOnIdle { checks = listOf(passedCheck) }
                onNode(hasText("SDKMAN integrity") and hasContentDescription("Healthy status"))
                    .performScrollTo()
                    .assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun updateCenterScreenUsesErrorStylingWhenReleaseNotesBrowserLaunchFails() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            var browserSucceeds = false
            val launcher =
                object : BrowserLauncher {
                    override fun openHttps(url: String): Boolean = error("Expected openHttpsAsync")

                    override suspend fun openHttpsAsync(url: String): Boolean = browserSucceeds
                }
            val gradleInstalled =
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
            var expectedErrorColor = Color.Unspecified
            var expectedNeutralColor = Color.Unspecified
            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(browserLauncher = launcher)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            expectedErrorColor = MaterialTheme.colorScheme.error
                            expectedNeutralColor = MaterialTheme.colorScheme.onSurfaceVariant
                            Surface(Modifier.fillMaxSize()) {
                                UpdateCenterScreen(
                                    state = memoryReady(listOf(gradleInstalled)).copy(catalog = catalog),
                                    viewModel = viewModel,
                                )
                            }
                        }
                    }
                }
                onNodeWithText("Release notes").performClick()
                val failureMessage = "A browser could not be opened for the validated release-notes URL."
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText(failureMessage).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(failureMessage)
                    .assertExists()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
                    .assertTextColor(expectedErrorColor)

                browserSucceeds = true
                onNodeWithText("Release notes").performClick()
                val successMessage = "Opened upstream release notes for Gradle."
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText(successMessage).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(successMessage)
                    .assertExists()
                    .assertTextColor(expectedNeutralColor)
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun contentRouteWiringSanitizesProjectWorkspaceBatchInstallTargets() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val ref = ProjectWorkspaceReference("memory.sdkmanrc", "Mixed Workspace")
            val mixedDoc =
                ProjectWorkspaceDocument(
                    reference = ref,
                    projectDirectory = "memory-project",
                    sdkmanRc =
                        SdkmanRcDocument(
                            fileName = "memory.sdkmanrc",
                            targets =
                                listOf(
                                    InstallTarget("gradle", "9.0"),
                                    InstallTarget("gradle", "9.0"),
                                    InstallTarget("maven", "3.9.9"),
                                    InstallTarget("bad/candidate", "1.0"),
                                ),
                            warnings = emptyList(),
                        ),
                )
            val projects =
                object : ProjectToolchainService by ports.projects {
                    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument = mixedDoc
                }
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

                        else -> {
                            repositoryCalls.reject(method)
                        }
                    }
                }
            val viewModel = ZephyrViewModel(repository, UnconfinedTestDispatcher())
            try {
                viewModel.navigate(ZephyrRoute.ProjectWorkspaces)
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services.copy(projectToolchainService = projects)) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                val uiState by viewModel.state.collectAsState()
                                val ready = uiState as? ZephyrUiState.Ready ?: return@Surface
                                Content(
                                    state = ready,
                                    viewModel = viewModel,
                                    settings = AppSettings(projectWorkspaces = listOf(ref)),
                                    onSettingsChange = {},
                                    onClean = { _, _ -> },
                                    onUninstall = { _, _ -> },
                                )
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Review missing (2)").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Review missing (2)").performClick()
                waitUntil(timeoutMillis = 5_000) {
                    (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction != null
                }
                assertEquals(
                    SdkmanTransaction.BatchInstall(
                        listOf(InstallTarget("gradle", "9.0"), InstallTarget("maven", "3.9.9")),
                    ),
                    (viewModel.state.value as ZephyrUiState.Ready).pendingTransaction,
                )
            } finally {
                viewModel.close()
            }
        }

    private fun idleViewModel(): ZephyrViewModel {
        val repository =
            repositoryCalls.repository { method, _ ->
                if (method == "detect") SdkmanStatus(true, "memory-home") else repositoryCalls.reject(method)
            }
        return ZephyrViewModel(repository, StandardTestDispatcher())
    }

    private fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
            assertTrue(action(layouts))
        }
        assertTrue(layouts.isNotEmpty(), "Expected text layout result")
        val layout = layouts.first()
        assertEquals(expected, layout.layoutInput.style.color)
    }
}

@Composable
private fun MemoryRouteHost(
    ports: MemoryRouteServices,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalAppServices provides ports.services) {
        ZephyrTheme(darkTheme = false, reducedMotion = true) { Surface(Modifier.fillMaxSize(), content = content) }
    }
}
