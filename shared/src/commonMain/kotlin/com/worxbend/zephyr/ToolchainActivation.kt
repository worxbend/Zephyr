package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.planInstallThenDefault
import com.worxbend.zephyr.settings.hasValidUniqueToolchainTargets

internal fun planToolchainActivation(
    targets: List<InstallTarget>,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> {
    if (!targets.hasValidUniqueToolchainTargets()) {
        return emptyList()
    }
    val desired =
        targets.map { target ->
            DesiredCandidateState(
                candidate = target.candidate,
                defaultVersion = target.version,
                installedVersions = listOf(target.version),
            )
        }
    return planInstallThenDefault(desired, currentCandidates)
}
