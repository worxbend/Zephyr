package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateVersion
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
    val currentByName = currentCandidates.associateBy(Candidate::name)
    val installedByName =
        currentByName.mapValues { (_, candidate) ->
            candidate.installedVersions
                .asSequence()
                .filter(CandidateVersion::isInstalled)
                .map(CandidateVersion::version)
                .toSet()
        }
    val desired =
        targets
            .distinctBy(InstallTarget::candidate)
            .sortedBy(InstallTarget::candidate)
    val installs =
        desired.mapNotNull { target ->
            val installed = target.version in installedByName[target.candidate].orEmpty()
            if (installed) {
                null
            } else {
                PlannedSdkmanCommand(SdkmanCommandAction.Install, target.candidate, target.version)
            }
        }
    val defaults =
        desired.mapNotNull { target ->
            val installed = target.version in installedByName[target.candidate].orEmpty()
            if (installed && currentByName[target.candidate]?.defaultVersion == target.version) {
                null
            } else {
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, target.candidate, target.version)
            }
        }
    return installs + defaults
}
