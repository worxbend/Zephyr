package com.worxbend.zephyr

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.MAX_TOOLCHAIN_PROFILE_NAME_LENGTH
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.domain.resumableCommands
import com.worxbend.zephyr.domain.resumeTransaction
import com.worxbend.zephyr.features.tasks.OperationHistoryScreen
import com.worxbend.zephyr.features.toolchains.ProjectToolchainImportScreen
import com.worxbend.zephyr.features.toolchains.ProjectWorkspacesScreen
import com.worxbend.zephyr.features.toolchains.ToolchainProfilesScreen
import com.worxbend.zephyr.features.toolchains.removeProfileAtOrByValue
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.settings.ToolchainProfile
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ToolchainProfilesScreenTest {
    private val repositoryCalls = RepositoryCallLog()

    @Test
    fun rapidDoubleClickOnDeleteNeverDeletesUnrelatedProfile() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val alpha = ToolchainProfile("Alpha", listOf(InstallTarget("gradle", "9.0")))
            val beta = ToolchainProfile("Beta", listOf(InstallTarget("maven", "3.9.9")))
            var persistedSettings = AppSettings(toolchainProfiles = listOf(alpha, beta))
            var renderedSettings by mutableStateOf(persistedSettings)

            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                ToolchainProfilesScreen(
                                    state = memoryReady(),
                                    viewModel = viewModel,
                                    settings = renderedSettings,
                                    onSettingsChange = { transform ->
                                        // Apply immediately to the authoritative settings state without recomposing
                                        // between rapid clicks so the second click fires with stale captured indices.
                                        persistedSettings = transform(persistedSettings)
                                    },
                                )
                            }
                        }
                    }
                }

                onAllNodesWithText("Delete profile")[0].performClick()
                onAllNodesWithText("Delete profile")[0].performClick()

                runOnIdle {
                    assertEquals(listOf(beta), persistedSettings.toolchainProfiles)
                    renderedSettings = persistedSettings
                }

                onNodeWithText("Alpha").assertDoesNotExist()
                onNodeWithText("Beta").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun backToBackDeletionOfTwoProfilesPreservesUnrelatedThirdProfile() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            val viewModel = idleViewModel()
            val alpha = ToolchainProfile("Alpha", listOf(InstallTarget("gradle", "9.0")))
            val beta = ToolchainProfile("Beta", listOf(InstallTarget("maven", "3.9.9")))
            val gamma = ToolchainProfile("Gamma", listOf(InstallTarget("kotlin", "2.1.0")))
            var persistedSettings = AppSettings(toolchainProfiles = listOf(alpha, beta, gamma))
            var renderedSettings by mutableStateOf(persistedSettings)

            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                ToolchainProfilesScreen(
                                    state = memoryReady(),
                                    viewModel = viewModel,
                                    settings = renderedSettings,
                                    onSettingsChange = { transform ->
                                        persistedSettings = transform(persistedSettings)
                                    },
                                )
                            }
                        }
                    }
                }

                onAllNodesWithText("Delete profile")[0].performClick()
                onAllNodesWithText("Delete profile")[1].performClick()

                runOnIdle {
                    assertEquals(listOf(gamma), persistedSettings.toolchainProfiles)
                    renderedSettings = persistedSettings
                }

                onNodeWithText("Alpha").assertDoesNotExist()
                onNodeWithText("Beta").assertDoesNotExist()
                onNodeWithText("Gamma").assertExists()
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun removeProfileAtOrByValueRemovesOnlyOneMatchingElement() {
        val duplicate = ToolchainProfile("Dup", listOf(InstallTarget("gradle", "9.0")))
        val other = ToolchainProfile("Other", listOf(InstallTarget("maven", "3.9.9")))

        val afterSecondRemoved = listOf(duplicate, duplicate, other).removeProfileAtOrByValue(1, duplicate)
        assertEquals(listOf(duplicate, other), afterSecondRemoved)

        val afterStaleRemoval = listOf(other).removeProfileAtOrByValue(0, duplicate)
        assertEquals(listOf(other), afterStaleRemoval)
    }

    @Test
    fun profileValidationRendersNewNameIssuesErrorTargetBadgesAndEnforcesCanonicalLengthBound() =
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
            val paddedNameProfile = ToolchainProfile(" Backend ", listOf(InstallTarget("gradle", "9.0")))
            val oversizedNameProfile =
                ToolchainProfile("p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 5), listOf(InstallTarget("gradle", "9.0")))
            val invalidTargetProfile = ToolchainProfile("Broken", listOf(InstallTarget("../java", "21-tem")))
            var settings by mutableStateOf(
                AppSettings(
                    toolchainProfiles = listOf(paddedNameProfile, oversizedNameProfile, invalidTargetProfile),
                ),
            )

            try {
                setContent {
                    CompositionLocalProvider(LocalAppServices provides ports.services) {
                        ZephyrTheme(darkTheme = false, reducedMotion = true) {
                            Surface(Modifier.fillMaxSize()) {
                                ToolchainProfilesScreen(
                                    state = memoryReady(listOf(gradle)),
                                    viewModel = viewModel,
                                    settings = settings,
                                    onSettingsChange = { transform -> settings = transform(settings) },
                                )
                            }
                        }
                    }
                }

                assertEquals(2, onAllNodesWithText("Invalid name").fetchSemanticsNodes().size)
                onNodeWithText("Profile name cannot have leading or trailing whitespace.").assertExists()
                onNodeWithText("Profile name cannot exceed $MAX_TOOLCHAIN_PROFILE_NAME_LENGTH characters.").assertExists()
                onNodeWithContentDescription("Error: ../java 21-tem").assertExists()

                val longInput = "a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 20)
                onNodeWithText("Profile name").performTextInput(longInput)
                onNodeWithText("Save profile").assertIsEnabled().performClick()

                runOnIdle {
                    val saved = settings.toolchainProfiles.first { it.name.startsWith("aaaa") }
                    assertEquals("a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH), saved.name)
                }
            } finally {
                viewModel.close()
            }
        }

    @Test
    fun projectWorkspacesExcludesInvalidDeduplicatesMissingAndDisablesLaunch() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            ports.project =
                SdkmanRcDocument(
                    fileName = "memory.sdkmanrc",
                    targets =
                        listOf(
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("../java", "21-tem"),
                        ),
                    warnings = emptyList(),
                )
            val reference = ProjectWorkspaceReference("memory.sdkmanrc", "Broken workspace")
            var reviewedTargets by mutableStateOf<List<InstallTarget>>(emptyList())

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            ProjectWorkspacesScreen(
                                state = memoryReady(),
                                onReviewMissing = { reviewedTargets = it },
                                settings = AppSettings(projectWorkspaces = listOf(reference)),
                                onSettingsChange = {},
                            )
                        }
                    }
                }
            }

            onNodeWithContentDescription("Error: Invalid targets").assertExists()
            onNodeWithContentDescription("Error: ../java 21-tem").assertExists()
            onNodeWithText("Open scoped terminal").assertIsNotEnabled()
            onNodeWithText("Review missing (1)").assertIsEnabled().performClick()
            runOnIdle {
                assertEquals(listOf(InstallTarget("gradle", "9.0")), reviewedTargets)
            }
        }

    @Test
    fun projectWorkspacesDisablesLaunchWhenInstalledTargetsIncludeAnInvalidTarget() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            ports.project =
                SdkmanRcDocument(
                    fileName = "memory.sdkmanrc",
                    targets =
                        listOf(
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("java", "9.0;bad"),
                        ),
                    warnings = emptyList(),
                )
            val installedGradle =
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
            val reference = ProjectWorkspaceReference("memory.sdkmanrc", "Installed plus invalid")

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            ProjectWorkspacesScreen(
                                state = memoryReady(listOf(installedGradle)),
                                onReviewMissing = {},
                                settings = AppSettings(projectWorkspaces = listOf(reference)),
                                onSettingsChange = {},
                            )
                        }
                    }
                }
            }

            onNodeWithContentDescription("Error: Invalid targets").assertExists()
            onNodeWithContentDescription("Error: java 9.0;bad").assertExists()
            onNodeWithText("Open scoped terminal").assertIsNotEnabled()
            onNodeWithText("Review missing (1)").assertDoesNotExist()
        }

    @Test
    fun projectToolchainImportHandlesDuplicateAndInvalidTargetsWithoutKeyCollision() =
        runDesktopComposeUiTest(width = 1200, height = 900) {
            val ports = MemoryRouteServices()
            ports.project =
                SdkmanRcDocument(
                    fileName = "duplicate.sdkmanrc",
                    targets =
                        listOf(
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("gradle", "9.0"),
                            InstallTarget("../java", "21-tem"),
                        ),
                    warnings = emptyList(),
                )

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            ProjectToolchainImportScreen(memoryReady())
                        }
                    }
                }
            }

            onAllNodesWithText("Choose .sdkmanrc")[0].performClick()
            assertEquals(2, onAllNodesWithText("gradle 9.0").fetchSemanticsNodes().size)
            onNodeWithContentDescription("Error: Invalid target").assertExists()
        }

    @Test
    fun operationHistoryHidesReviewRemainingWhenResumeTransactionIsNull() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val ports = MemoryRouteServices()
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(
                        UpdateActivationTarget("java", "21-tem", requiresInstall = true),
                        UpdateActivationTarget("gradle", "9.0", requiresInstall = false),
                    ),
                )
            val original = OperationJournalEntry(88, transaction, 0)
            val mixedEntry =
                original.copy(
                    status = OperationStatus.Failed,
                    steps =
                        original.steps.map { step ->
                            when (step.index) {
                                0 -> step.copy(status = OperationStepStatus.Failed)
                                1 -> step.copy(status = OperationStepStatus.Succeeded)
                                else -> step.copy(status = OperationStepStatus.Pending)
                            }
                        },
                )

            assertEquals(2, mixedEntry.resumableCommands().size)
            assertNull(mixedEntry.resumeTransaction())

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, reducedMotion = true) {
                        Surface(Modifier.fillMaxSize()) {
                            OperationHistoryScreen(
                                state = memoryReady().copy(operationJournal = listOf(mixedEntry)),
                                onExport = {},
                                onOpenUpdateCenter = {},
                                onRecovery = { _, _ -> },
                                onResume = {},
                            )
                        }
                    }
                }
            }

            onNodeWithText("Review remaining 2").assertDoesNotExist()
            onNodeWithText("Review remaining 1").assertDoesNotExist()
        }

    private fun idleViewModel(): ZephyrViewModel {
        val repository =
            repositoryCalls.repository { method, _ ->
                if (method == "detect") SdkmanStatus(true, "memory-home") else repositoryCalls.reject(method)
            }
        return ZephyrViewModel(repository, StandardTestDispatcher())
    }
}
