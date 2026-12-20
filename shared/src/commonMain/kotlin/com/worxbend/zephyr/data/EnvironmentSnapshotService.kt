package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.domain.planInstallThenDefault

data class EnvironmentSnapshot(
    val schemaVersion: Int = CURRENT_SNAPSHOT_SCHEMA,
    val capturedAtEpochMillis: Long,
    val candidates: List<SnapshotCandidate>,
)

data class SnapshotCandidate(
    val candidate: String,
    val defaultVersion: String?,
    val installedVersions: List<String>,
)

data class SnapshotCandidateDiff(
    val candidate: String,
    val previousDefault: String?,
    val currentDefault: String?,
    val addedVersions: List<String>,
    val removedVersions: List<String>,
) {
    val hasChanges: Boolean
        get() = previousDefault != currentDefault || addedVersions.isNotEmpty() || removedVersions.isNotEmpty()
}

data class EnvironmentSnapshotExportResult(
    val fileName: String,
    val candidateCount: Int,
    val versionCount: Int,
)

interface EnvironmentSnapshotService {
    suspend fun chooseAndRead(): EnvironmentSnapshot?

    suspend fun chooseAndWrite(snapshot: EnvironmentSnapshot): EnvironmentSnapshotExportResult?
}

expect fun createEnvironmentSnapshotService(): EnvironmentSnapshotService

fun captureEnvironmentSnapshot(
    candidates: List<Candidate>,
    capturedAtEpochMillis: Long,
): EnvironmentSnapshot =
    EnvironmentSnapshot(
        capturedAtEpochMillis = capturedAtEpochMillis,
        candidates =
            candidates
                .installedStateByName()
                .values
                .asSequence()
                .filter { isValidSdkmanCandidateName(it.candidate) }
                .map { state ->
                    val installedVersions =
                        state.installedVersions
                            .asSequence()
                            .filter(::isValidSdkmanVersion)
                            .sorted()
                            .toList()
                    SnapshotCandidate(
                        candidate = state.candidate,
                        defaultVersion =
                            state.defaultVersion
                                ?.takeIf(::isValidSdkmanVersion)
                                ?.takeIf { it in installedVersions },
                        installedVersions = installedVersions,
                    )
                }.filter { it.installedVersions.isNotEmpty() }
                .sortedBy(SnapshotCandidate::candidate)
                .toList(),
    )

fun diffEnvironmentSnapshots(
    previous: EnvironmentSnapshot,
    current: EnvironmentSnapshot,
): List<SnapshotCandidateDiff> {
    val previousByName = previous.candidates.associateBy(SnapshotCandidate::candidate)
    val currentByName = current.candidates.associateBy(SnapshotCandidate::candidate)
    return (previousByName.keys + currentByName.keys)
        .sorted()
        .map { candidate ->
            val before = previousByName[candidate]
            val after = currentByName[candidate]
            val beforeVersions = before?.installedVersions.orEmpty().toSet()
            val afterVersions = after?.installedVersions.orEmpty().toSet()
            SnapshotCandidateDiff(
                candidate = candidate,
                previousDefault = before?.defaultVersion,
                currentDefault = after?.defaultVersion,
                addedVersions = (afterVersions - beforeVersions).sorted(),
                removedVersions = (beforeVersions - afterVersions).sorted(),
            )
        }.filter(SnapshotCandidateDiff::hasChanges)
}

internal fun EnvironmentSnapshot.toDesiredCandidatesOrNull(): List<DesiredCandidateState>? {
    if (schemaVersion != CURRENT_SNAPSHOT_SCHEMA || capturedAtEpochMillis < 0) {
        return null
    }
    val allEntriesValid =
        candidates.all { entry ->
            isValidSdkmanCandidateName(entry.candidate) &&
                (entry.defaultVersion == null || isValidSdkmanVersion(entry.defaultVersion)) &&
                entry.installedVersions.all(::isValidSdkmanVersion)
        }
    if (!allEntriesValid) return null
    return candidates
        .filter { it.installedVersions.isNotEmpty() }
        .distinctBy(SnapshotCandidate::candidate)
        .sortedBy(SnapshotCandidate::candidate)
        .map { entry ->
            val versions = entry.installedVersions.distinct().sorted()
            DesiredCandidateState(
                candidate = entry.candidate,
                defaultVersion = entry.defaultVersion?.takeIf { it in versions },
                installedVersions = versions,
            )
        }
}

fun planSnapshotRestore(
    snapshot: EnvironmentSnapshot,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> {
    val desired = snapshot.toDesiredCandidatesOrNull() ?: return emptyList()
    if (desired.isEmpty()) return emptyList()
    return planInstallThenDefault(desired, currentCandidates)
}

fun renderEnvironmentSnapshot(snapshot: EnvironmentSnapshot): String {
    require(snapshot.schemaVersion == CURRENT_SNAPSHOT_SCHEMA) {
        "Unsupported Zephyr snapshot schema: ${snapshot.schemaVersion}."
    }
    require(snapshot.capturedAtEpochMillis >= 0) {
        "Snapshot capture timestamp cannot be negative."
    }
    val seenCandidates = linkedSetOf<String>()
    val validatedCandidates =
        snapshot.candidates
            .map { candidate ->
                require(isValidSdkmanCandidateName(candidate.candidate)) {
                    "Invalid candidate key: ${candidate.candidate}."
                }
                require(seenCandidates.add(candidate.candidate)) {
                    "Snapshot contains duplicate candidate entries."
                }
                val defaultVersion = candidate.defaultVersion
                require(defaultVersion == null || isValidSdkmanVersion(defaultVersion)) {
                    "Invalid default version for ${candidate.candidate}."
                }
                require(candidate.installedVersions.all(::isValidSdkmanVersion)) {
                    "Invalid installed version for ${candidate.candidate}."
                }
                val versions = candidate.installedVersions.distinct().sorted()
                require(defaultVersion == null || defaultVersion in versions) {
                    "Default version for ${candidate.candidate} is not included in installed versions."
                }
                SnapshotCandidate(candidate.candidate, defaultVersion, versions)
            }.sortedBy(SnapshotCandidate::candidate)
    return buildString {
        appendLine("zephyr-environment-snapshot=${snapshot.schemaVersion}")
        appendLine("captured-at-epoch-millis=${snapshot.capturedAtEpochMillis}")
        validatedCandidates.forEach { candidate ->
            append("candidate=")
            append(candidate.candidate)
            append('\t')
            append(candidate.defaultVersion.orEmpty())
            append('\t')
            appendLine(candidate.installedVersions.joinToString(","))
        }
    }
}

fun parseEnvironmentSnapshot(content: String): EnvironmentSnapshot {
    val lines = content.lineSequence().filter(String::isNotBlank).toList()
    require(lines.firstOrNull() == "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA") {
        "Unsupported or missing Zephyr snapshot schema."
    }
    val capturedAt =
        requireNotNull(
            lines
                .getOrNull(1)
                ?.removePrefix("captured-at-epoch-millis=")
                ?.takeIf { lines[1].startsWith("captured-at-epoch-millis=") }
                ?.toLongOrNull(),
        ) { "Snapshot capture timestamp is missing or invalid." }
    require(capturedAt >= 0) { "Snapshot capture timestamp cannot be negative." }
    val candidates =
        lines.drop(2).mapIndexed { index, line ->
            require(line.startsWith("candidate=")) { "Line ${index + 3}: expected a candidate entry." }
            val fields = line.removePrefix("candidate=").split('\t')
            require(fields.size == 3) { "Line ${index + 3}: malformed candidate entry." }
            val candidate = fields[0]
            val defaultVersion = fields[1].ifBlank { null }
            val versions = fields[2].split(',').filter(String::isNotBlank)
            require(isValidSdkmanCandidateName(candidate)) { "Line ${index + 3}: invalid candidate key." }
            require(defaultVersion == null || isValidSdkmanVersion(defaultVersion)) {
                "Line ${index + 3}: invalid default version."
            }
            require(versions.all(::isValidSdkmanVersion)) { "Line ${index + 3}: invalid installed version." }
            require(defaultVersion == null || defaultVersion in versions) {
                "Line ${index + 3}: default version is not included in installed versions."
            }
            SnapshotCandidate(candidate, defaultVersion, versions.distinct().sorted())
        }
    require(candidates.distinctBy(SnapshotCandidate::candidate).size == candidates.size) {
        "Snapshot contains duplicate candidate entries."
    }
    return EnvironmentSnapshot(
        capturedAtEpochMillis = capturedAt,
        candidates = candidates.sortedBy(SnapshotCandidate::candidate),
    )
}

const val CURRENT_SNAPSHOT_SCHEMA = 1
