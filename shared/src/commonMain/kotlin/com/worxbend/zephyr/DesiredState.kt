package com.worxbend.zephyr

import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.data.toDesiredCandidatesOrNull
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.ToolchainProfile
import com.worxbend.zephyr.settings.hasValidUniqueToolchainTargets
import com.worxbend.zephyr.settings.isValid

internal fun List<InstallTarget>.toDesiredCandidateStatesOrNull(): List<DesiredCandidateState>? {
    if (!hasValidUniqueToolchainTargets()) {
        return null
    }
    return sortedBy(InstallTarget::candidate)
        .map { target ->
            DesiredCandidateState(
                candidate = target.candidate,
                defaultVersion = target.version,
                installedVersions = listOf(target.version),
            )
        }
}

internal fun desiredStateFromProfile(profile: ToolchainProfile): DesiredToolchainState =
    requireNotNull(desiredStateFromProfileOrNull(profile)) {
        "Profile cannot produce a valid desired toolchain state."
    }

internal fun desiredStateFromProfileOrNull(profile: ToolchainProfile): DesiredToolchainState? {
    if (!profile.isValid) {
        return null
    }
    val candidates = profile.targets.toDesiredCandidateStatesOrNull() ?: return null
    return DesiredToolchainState(
        sourceKind = DesiredStateSourceKind.Profile,
        sourceLabel = profile.name,
        candidates = candidates,
    )
}

internal fun desiredStateFromSnapshot(snapshot: EnvironmentSnapshot): DesiredToolchainState =
    requireNotNull(desiredStateFromSnapshotOrNull(snapshot)) {
        "Snapshot cannot produce a valid desired toolchain state."
    }

internal fun desiredStateFromSnapshotOrNull(snapshot: EnvironmentSnapshot): DesiredToolchainState? {
    val candidates = snapshot.toDesiredCandidatesOrNull()?.takeIf { it.isNotEmpty() } ?: return null
    return DesiredToolchainState(
        sourceKind = DesiredStateSourceKind.Snapshot,
        sourceLabel = "Snapshot ${snapshot.capturedAtEpochMillis}",
        candidates = candidates,
    )
}
