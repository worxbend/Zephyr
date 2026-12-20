package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateInstalledState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.domain.planInstallThenDefaultByState

internal fun planToolchainActivation(
    targets: List<InstallTarget>,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> = planToolchainActivationByState(targets, currentCandidates.installedStateByName())

internal fun planToolchainActivationByState(
    targets: List<InstallTarget>,
    installedByName: Map<String, CandidateInstalledState>,
): List<PlannedSdkmanCommand> {
    val desired = targets.toDesiredCandidateStatesOrNull() ?: return emptyList()
    return planInstallThenDefaultByState(desired, installedByName)
}
