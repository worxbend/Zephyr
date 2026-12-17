package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateInstalledState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.domain.toInstalledState

internal enum class ProjectTargetStatus(
    val label: String,
) {
    Current("Current default"),
    DefaultChange("Default change required"),
    Install("Install required"),
}

internal data class ProjectTargetDiff(
    val target: InstallTarget,
    val status: ProjectTargetStatus,
)

internal enum class ProjectWorkspaceStatus(
    val label: String,
) {
    Ready("Ready"),
    DefaultsDiffer("Defaults differ"),
    Missing("Missing versions"),
}

internal fun projectWorkspaceStatus(diff: List<ProjectTargetDiff>): ProjectWorkspaceStatus =
    when {
        diff.any { it.status == ProjectTargetStatus.Install } -> ProjectWorkspaceStatus.Missing
        diff.any { it.status == ProjectTargetStatus.DefaultChange } -> ProjectWorkspaceStatus.DefaultsDiffer
        else -> ProjectWorkspaceStatus.Ready
    }

internal fun compareProjectToolchain(
    targets: List<InstallTarget>,
    candidates: List<Candidate>,
): List<ProjectTargetDiff> = compareProjectToolchainByState(targets, candidates.installedStateByName())

internal fun compareProjectToolchain(
    targets: List<InstallTarget>,
    candidatesByName: Map<String, Candidate>,
): List<ProjectTargetDiff> =
    compareProjectToolchainByState(
        targets,
        candidatesByName.mapValues { (_, candidate) -> candidate.toInstalledState() },
    )

internal fun compareProjectToolchainByState(
    targets: List<InstallTarget>,
    installedByName: Map<String, CandidateInstalledState>,
): List<ProjectTargetDiff> =
    targets.map { target ->
        val state = installedByName[target.candidate]
        ProjectTargetDiff(
            target = target,
            status =
                when {
                    state?.isActiveDefault(target.version) == true -> ProjectTargetStatus.Current
                    state != null && target.version in state.installedVersions -> ProjectTargetStatus.DefaultChange
                    else -> ProjectTargetStatus.Install
                },
        )
    }
