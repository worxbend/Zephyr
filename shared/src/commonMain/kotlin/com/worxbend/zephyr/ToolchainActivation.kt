package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.planInstallThenDefault

internal fun planToolchainActivation(
    targets: List<InstallTarget>,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> {
    val desired = targets.toDesiredCandidateStatesOrNull() ?: return emptyList()
    return planInstallThenDefault(desired, currentCandidates)
}
