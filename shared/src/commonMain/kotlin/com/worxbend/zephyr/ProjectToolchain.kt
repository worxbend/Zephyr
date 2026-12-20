package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateInstalledState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion

internal enum class ProjectTargetStatus(
    val label: String,
) {
    Current("Current default"),
    DefaultChange("Default change required"),
    Install("Install required"),
    Invalid("Invalid target"),
}

internal data class ProjectTargetDiff(
    val target: InstallTarget,
    val status: ProjectTargetStatus,
)

internal enum class ProjectWorkspaceStatus(
    val label: String,
) {
    Empty("No targets"),
    Ready("Ready"),
    DefaultsDiffer("Defaults differ"),
    Missing("Missing versions"),
    Invalid("Invalid targets"),
}

internal fun projectWorkspaceStatus(diff: List<ProjectTargetDiff>): ProjectWorkspaceStatus =
    when {
        diff.isEmpty() -> ProjectWorkspaceStatus.Empty
        diff.any { it.status == ProjectTargetStatus.Invalid } -> ProjectWorkspaceStatus.Invalid
        diff.any { it.status == ProjectTargetStatus.Install } -> ProjectWorkspaceStatus.Missing
        diff.any { it.status == ProjectTargetStatus.DefaultChange } -> ProjectWorkspaceStatus.DefaultsDiffer
        else -> ProjectWorkspaceStatus.Ready
    }

internal fun sanitizedBatchInstallTargets(targets: List<InstallTarget>): List<InstallTarget> =
    targets
        .asSequence()
        .filter { isValidSdkmanCandidateName(it.candidate) && isValidSdkmanVersion(it.version) }
        .distinct()
        .toList()

internal fun compareProjectToolchain(
    targets: List<InstallTarget>,
    candidates: List<Candidate>,
): List<ProjectTargetDiff> = compareProjectToolchainByState(targets, candidates.installedStateByName())

internal fun compareProjectToolchainByState(
    targets: List<InstallTarget>,
    installedByName: Map<String, CandidateInstalledState>,
): List<ProjectTargetDiff> =
    targets.map { target ->
        val validIdentifiers = isValidSdkmanCandidateName(target.candidate) && isValidSdkmanVersion(target.version)
        val state = if (validIdentifiers) installedByName[target.candidate] else null
        ProjectTargetDiff(
            target = target,
            status =
                when {
                    !validIdentifiers -> ProjectTargetStatus.Invalid
                    state?.isActiveDefault(target.version) == true -> ProjectTargetStatus.Current
                    state != null && target.version in state.installedVersions -> ProjectTargetStatus.DefaultChange
                    else -> ProjectTargetStatus.Install
                },
        )
    }
