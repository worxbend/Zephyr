package com.worxbend.zephyr.features.toolchains

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.ProjectTargetStatus
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.compareProjectToolchainByState
import com.worxbend.zephyr.desiredStateFromProfileOrNull
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.MAX_TOOLCHAIN_PROFILE_NAME_LENGTH
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.domain.isControlCharacter
import com.worxbend.zephyr.planToolchainActivation
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ToolchainProfile
import com.worxbend.zephyr.settings.ToolchainProfileValidationIssue
import com.worxbend.zephyr.settings.captureActiveDefaultTargets
import com.worxbend.zephyr.settings.isValid
import com.worxbend.zephyr.settings.sanitizeToolchainProfileName
import com.worxbend.zephyr.settings.validationError
import com.worxbend.zephyr.settings.validationIssue
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel

@Composable
internal fun ToolchainProfilesScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val currentDefaults = remember(state.candidates) { captureActiveDefaultTargets(state.candidates) }
    val installedByName = remember(state.candidates) { state.candidates.installedStateByName() }
    val saveProfile: (String) -> Unit = { name ->
        val profile = ToolchainProfile(sanitizeToolchainProfileName(name), currentDefaults)
        if (profile.isValid) {
            onSettingsChange {
                it.copy(
                    toolchainProfiles =
                        (
                            it.toolchainProfiles.filterNot { existing ->
                                existing.name.equals(profile.name, ignoreCase = true)
                            } + profile
                        ).sortedBy { saved -> saved.name.lowercase() },
                )
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
    ) {
        PageTitle(
            "Toolchain Profiles",
            "Save named default-version sets, compare them with this machine, and activate the complete environment.",
        )
        ToolchainProfileCreationPanel(
            currentDefaultCount = currentDefaults.size,
            onSaveProfile = saveProfile,
        )
        if (settings.toolchainProfiles.isEmpty()) {
            EmptyState(
                "No profiles saved",
                if (currentDefaults.isEmpty()) {
                    "Set at least one SDKMAN default before capturing a reusable toolchain profile."
                } else {
                    "Capture the ${currentDefaults.size} current default(s) as a reusable starting point."
                },
                if (currentDefaults.isEmpty()) "Browse SDKs" else "Save Current toolchain",
            ) {
                if (currentDefaults.isEmpty()) {
                    viewModel.navigate(ZephyrRoute.BrowseSdks)
                } else {
                    saveProfile("Current toolchain")
                }
            }
            return@Column
        }
        ZephyrLazyScrollPane(
            modifier = Modifier.fillMaxSize(),
            spacing = metrics.spacing,
        ) {
            itemsIndexed(
                settings.toolchainProfiles,
                key = { index, profile -> "$index:${profile.name}" },
            ) { index, profile ->
                val presentation =
                    remember(profile, state.candidates, installedByName) {
                        val validationIssue = profile.validationIssue()
                        val activationPlan =
                            if (validationIssue == null) {
                                planToolchainActivation(profile.targets, state.candidates)
                            } else {
                                emptyList()
                            }
                        val desiredState =
                            if (validationIssue == null) {
                                desiredStateFromProfileOrNull(profile)
                            } else {
                                null
                            }
                        val status =
                            when (validationIssue) {
                                ToolchainProfileValidationIssue.BlankName,
                                ToolchainProfileValidationIssue.ControlCharactersInName,
                                ToolchainProfileValidationIssue.OuterWhitespace,
                                ToolchainProfileValidationIssue.NameTooLong,
                                -> {
                                    ProfileActivationStatus.InvalidName
                                }

                                ToolchainProfileValidationIssue.EmptyTargets -> {
                                    ProfileActivationStatus.Empty
                                }

                                ToolchainProfileValidationIssue.InvalidCandidateName,
                                ToolchainProfileValidationIssue.InvalidVersion,
                                -> {
                                    ProfileActivationStatus.InvalidTargets
                                }

                                ToolchainProfileValidationIssue.DuplicateCandidate -> {
                                    ProfileActivationStatus.DuplicateTargets
                                }

                                null -> {
                                    if (desiredState == null) {
                                        ProfileActivationStatus.InvalidTargets
                                    } else if (activationPlan.isEmpty()) {
                                        ProfileActivationStatus.Active
                                    } else {
                                        ProfileActivationStatus.NeedsActivation
                                    }
                                }
                            }
                        val missingCount = activationPlan.count { it.action == SdkmanCommandAction.Install }
                        val defaultChangeCount = activationPlan.count { it.action == SdkmanCommandAction.SetDefault }
                        val targetBadges =
                            compareProjectToolchainByState(profile.targets, installedByName).map { diff ->
                                ProfileTargetBadge(
                                    label = "${diff.target.candidate} ${diff.target.version}",
                                    tone = diff.status.badgeTone(),
                                )
                            }
                        ToolchainProfilePresentation(
                            activationPlan = activationPlan,
                            desiredState = desiredState,
                            status = status,
                            validationError = profile.validationError(),
                            missingCount = missingCount,
                            defaultChangeCount = defaultChangeCount,
                            targetBadges = targetBadges,
                        )
                    }
                val activationPlan = presentation.activationPlan
                val profileDesiredState = presentation.desiredState
                val isDesiredState = profileDesiredState != null && settings.desiredToolchainState == profileDesiredState
                ZephyrPanel(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ZephyrRecordLayout(
                            modifier = Modifier.fillMaxWidth(),
                            content = {
                                Column {
                                    Text(profile.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        when (presentation.status) {
                                            ProfileActivationStatus.Empty -> {
                                                "No targets saved in this profile"
                                            }

                                            ProfileActivationStatus.InvalidName -> {
                                                presentation.validationError ?: "Profile name is invalid"
                                            }

                                            ProfileActivationStatus.InvalidTargets -> {
                                                "Contains invalid target identifiers and cannot be activated"
                                            }

                                            ProfileActivationStatus.DuplicateTargets -> {
                                                "Contains duplicate candidate targets and cannot be activated"
                                            }

                                            ProfileActivationStatus.Active -> {
                                                "${profile.targets.size} target(s) active"
                                            }

                                            ProfileActivationStatus.NeedsActivation -> {
                                                "${presentation.missingCount} missing • ${presentation.defaultChangeCount} default change(s)"
                                            }
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                        ) {
                            when (presentation.status) {
                                ProfileActivationStatus.Empty -> {
                                    Badge("No valid targets", BadgeTone.Neutral)
                                }

                                ProfileActivationStatus.InvalidName -> {
                                    Badge("Invalid name", BadgeTone.Warning)
                                }

                                ProfileActivationStatus.InvalidTargets -> {
                                    Badge("Invalid targets", BadgeTone.Warning)
                                }

                                ProfileActivationStatus.DuplicateTargets -> {
                                    Badge("Duplicate targets", BadgeTone.Warning)
                                }

                                ProfileActivationStatus.Active -> {
                                    Badge("Active", BadgeTone.Success)
                                }

                                ProfileActivationStatus.NeedsActivation -> {
                                    ZephyrToolbarButton(
                                        label = "Review activation (${activationPlan.size})",
                                        onClick = {
                                            viewModel.requestTransaction(
                                                SdkmanTransaction.ToolchainActivation(
                                                    profileDesiredState?.sourceLabel ?: profile.name,
                                                    activationPlan,
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                            if (isDesiredState) {
                                Badge("Desired state", BadgeTone.Primary)
                            } else {
                                ZephyrToolbarButton(
                                    label = "Use as desired",
                                    enabled = profileDesiredState != null,
                                    onClick = {
                                        profileDesiredState?.let { desired ->
                                            onSettingsChange {
                                                it.copy(desiredToolchainState = desired)
                                            }
                                        }
                                    },
                                )
                            }
                            ZephyrToolbarButton(
                                label = "Delete profile",
                                onClick = {
                                    onSettingsChange { current ->
                                        val updated = current.toolchainProfiles.removeProfileAtOrByValue(index, profile)
                                        if (updated === current.toolchainProfiles) {
                                            current
                                        } else {
                                            current.copy(toolchainProfiles = updated)
                                        }
                                    }
                                },
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            presentation.targetBadges.forEach { badge ->
                                Badge(badge.label, badge.tone)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolchainProfileCreationPanel(
    currentDefaultCount: Int,
    onSaveProfile: (String) -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    var profileName by remember { mutableStateOf("") }
    ZephyrPanel(Modifier.fillMaxWidth()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = profileName,
                onValueChange = {
                    profileName = it.filterNot(Char::isControlCharacter).take(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
                },
                modifier = Modifier.width(300.dp),
                singleLine = true,
                label = { Text("Profile name") },
                placeholder = { Text("Backend, Android, Data…") },
            )
            Column {
                Text("Capture current defaults", fontWeight = FontWeight.SemiBold)
                Text(
                    "$currentDefaultCount candidate default(s) will be saved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ZephyrToolbarButton(
                label = "Save profile",
                onClick = {
                    onSaveProfile(profileName)
                    profileName = ""
                },
                enabled = sanitizeToolchainProfileName(profileName).isNotBlank() && currentDefaultCount > 0,
            )
        }
    }
}

private data class ProfileTargetBadge(
    val label: String,
    val tone: BadgeTone,
)

private enum class ProfileActivationStatus {
    Empty,
    InvalidName,
    InvalidTargets,
    DuplicateTargets,
    Active,
    NeedsActivation,
}

private data class ToolchainProfilePresentation(
    val activationPlan: List<PlannedSdkmanCommand>,
    val desiredState: DesiredToolchainState?,
    val status: ProfileActivationStatus,
    val validationError: String?,
    val missingCount: Int,
    val defaultChangeCount: Int,
    val targetBadges: List<ProfileTargetBadge>,
)

internal fun List<ToolchainProfile>.removeProfileAtOrByValue(
    index: Int,
    profile: ToolchainProfile,
): List<ToolchainProfile> {
    val removalIndex =
        if (getOrNull(index) == profile) {
            index
        } else {
            indexOf(profile)
        }
    return if (removalIndex >= 0) {
        filterIndexed { i, _ -> i != removalIndex }
    } else {
        this
    }
}

internal fun ProjectTargetStatus.badgeTone(): BadgeTone =
    when (this) {
        ProjectTargetStatus.Current -> BadgeTone.Success
        ProjectTargetStatus.DefaultChange -> BadgeTone.Primary
        ProjectTargetStatus.Install -> BadgeTone.Warning
        ProjectTargetStatus.Invalid -> BadgeTone.Error
    }
