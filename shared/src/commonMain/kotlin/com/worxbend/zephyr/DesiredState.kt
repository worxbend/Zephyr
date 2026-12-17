package com.worxbend.zephyr

import com.worxbend.zephyr.data.CURRENT_SNAPSHOT_SCHEMA
import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isControlCharacter
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.settings.ToolchainProfile

internal fun desiredStateFromProfile(profile: ToolchainProfile): DesiredToolchainState =
    requireNotNull(desiredStateFromProfileOrNull(profile)) {
        "Profile cannot produce a valid desired toolchain state."
    }

internal fun desiredStateFromProfileOrNull(profile: ToolchainProfile): DesiredToolchainState? {
    val sourceLabel = profile.name.normalizedDesiredSourceLabelOrNull() ?: return null
    if (profile.targets.any { !isValidSdkmanCandidateName(it.candidate) || !isValidSdkmanVersion(it.version) }) {
        return null
    }
    val candidates =
        profile.targets
            .distinctBy { it.candidate }
            .sortedBy { it.candidate }
            .map { target ->
                DesiredCandidateState(
                    candidate = target.candidate,
                    defaultVersion = target.version,
                    installedVersions = listOf(target.version),
                )
            }
    if (candidates.isEmpty()) return null
    return DesiredToolchainState(
        sourceKind = DesiredStateSourceKind.Profile,
        sourceLabel = sourceLabel,
        candidates = candidates,
    )
}

internal fun desiredStateFromSnapshot(snapshot: EnvironmentSnapshot): DesiredToolchainState =
    requireNotNull(desiredStateFromSnapshotOrNull(snapshot)) {
        "Snapshot cannot produce a valid desired toolchain state."
    }

internal fun desiredStateFromSnapshotOrNull(snapshot: EnvironmentSnapshot): DesiredToolchainState? {
    if (snapshot.schemaVersion != CURRENT_SNAPSHOT_SCHEMA || snapshot.capturedAtEpochMillis < 0) {
        return null
    }
    val allEntriesValid =
        snapshot.candidates.all { entry ->
            isValidSdkmanCandidateName(entry.candidate) &&
                (entry.defaultVersion == null || isValidSdkmanVersion(entry.defaultVersion)) &&
                entry.installedVersions.all(::isValidSdkmanVersion)
        }
    if (!allEntriesValid) return null
    val candidates =
        snapshot.candidates
            .filter { it.installedVersions.isNotEmpty() }
            .distinctBy { it.candidate }
            .sortedBy { it.candidate }
            .map { entry ->
                val versions = entry.installedVersions.distinct().sorted()
                DesiredCandidateState(
                    candidate = entry.candidate,
                    defaultVersion = entry.defaultVersion?.takeIf { it in versions },
                    installedVersions = versions,
                )
            }
    if (candidates.isEmpty()) return null
    return DesiredToolchainState(
        sourceKind = DesiredStateSourceKind.Snapshot,
        sourceLabel = "Snapshot ${snapshot.capturedAtEpochMillis}",
        candidates = candidates,
    )
}

private const val MAX_DESIRED_SOURCE_LABEL_LENGTH = 80

private fun String.normalizedDesiredSourceLabelOrNull(): String? {
    val trimmed = trim()
    val sanitized =
        if (trimmed.containsControlCharacters()) {
            trimmed
                .map { if (it.isControlCharacter()) ' ' else it }
                .joinToString("")
                .trim()
        } else {
            trimmed
        }
    return sanitized
        .take(MAX_DESIRED_SOURCE_LABEL_LENGTH)
        .trim()
        .ifBlank { null }
}
