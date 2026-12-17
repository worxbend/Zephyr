package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion

internal fun planToolchainActivation(
    targets: List<InstallTarget>,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> {
    if (targets.any { !isValidSdkmanCandidateName(it.candidate) || !isValidSdkmanVersion(it.version) }) {
        return emptyList()
    }
    val desired =
        targets
            .distinctBy(InstallTarget::candidate)
            .sortedBy(InstallTarget::candidate)
    val installs = mutableListOf<PlannedSdkmanCommand>()
    val defaults = mutableListOf<PlannedSdkmanCommand>()
    for (diff in compareProjectToolchain(desired, currentCandidates)) {
        when (diff.status) {
            ProjectTargetStatus.Current -> {
                continue
            }

            ProjectTargetStatus.DefaultChange -> {
                defaults += PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, diff.target.candidate, diff.target.version)
            }

            ProjectTargetStatus.Install -> {
                installs += PlannedSdkmanCommand(SdkmanCommandAction.Install, diff.target.candidate, diff.target.version)
                defaults += PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, diff.target.candidate, diff.target.version)
            }
        }
    }
    return installs + defaults
}
