package com.worxbend.zephyr.domain

sealed interface StorageMeasurement {
    data class Exact(
        val bytes: Long,
    ) : StorageMeasurement {
        init {
            require(bytes >= 0) { "Storage bytes cannot be negative." }
        }
    }

    data class Unknown(
        val reason: StorageUnknownReason,
    ) : StorageMeasurement
}

enum class StorageUnknownReason(
    val label: String,
) {
    Missing("Directory disappeared during scan"),
    NotDirectory("Version path is not a directory"),
    SymbolicLink("Symbolic link found in payload"),
    Unreadable("Directory or file metadata is unreadable"),
    EntryLimit("Payload exceeds the safe scan limit"),
    ChangedDuringScan("Payload changed during scan"),
    UnsupportedEntry("Unsupported filesystem entry found"),
    Overflow("Payload is too large to represent"),
}

data class VersionStorage(
    val candidate: String,
    val candidateDisplayName: String,
    val version: String,
    val measurement: StorageMeasurement,
    val isDefault: Boolean,
    val isProtected: Boolean,
    val remoteAvailability: RemoteAvailability,
) {
    init {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
        require(isValidSdkmanVersion(version)) { "Invalid SDKMAN version identifier." }
    }

    val bytes: Long?
        get() =
            when (measurement) {
                is StorageMeasurement.Exact -> measurement.bytes
                is StorageMeasurement.Unknown -> null
            }

    val cleanupDisposition: StorageCleanupDisposition
        get() =
            when {
                isDefault -> StorageCleanupDisposition.BlockedDefault
                isProtected -> StorageCleanupDisposition.BlockedProtected
                remoteAvailability == RemoteAvailability.LocalOnly -> StorageCleanupDisposition.VerifiedLocalOnly
                else -> StorageCleanupDisposition.OptionalNonDefault
            }
}

enum class StorageCleanupDisposition(
    val label: String,
    val eligible: Boolean,
) {
    VerifiedLocalOnly("Verified local-only", true),
    OptionalNonDefault("Optional non-default version", true),
    BlockedDefault("Current default", false),
    BlockedProtected("Protected from cleanup", false),
}

data class StorageTotal(
    val knownBytes: Long,
    val unknownEntries: Int,
) {
    init {
        require(knownBytes >= 0) { "Known storage bytes cannot be negative." }
        require(unknownEntries >= 0) { "Unknown storage entry count cannot be negative." }
    }

    val exactBytes: Long?
        get() = knownBytes.takeIf { unknownEntries == 0 }

    val isExact: Boolean
        get() = unknownEntries == 0
}

data class CandidateStorage(
    val candidate: String,
    val displayName: String,
    val versions: List<VersionStorage>,
) {
    init {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
        require(versions.all { it.candidate == candidate }) {
            "Candidate storage versions must belong to candidate '$candidate'."
        }
        require(versions.distinctBy(VersionStorage::version).size == versions.size) {
            "Candidate storage versions must be unique."
        }
    }

    val total: StorageTotal = versions.storageTotal()
}

data class StorageInventory(
    val versions: List<VersionStorage>,
    val scannedAtEpochMillis: Long,
    val availableBytes: Long? = null,
) {
    init {
        require(scannedAtEpochMillis >= 0) { "Storage scan timestamp cannot be negative." }
        require(availableBytes == null || availableBytes >= 0) { "Available storage bytes cannot be negative." }
        require(versions.distinctBy { it.candidate to it.version }.size == versions.size) {
            "Storage inventory versions must be unique per candidate."
        }
    }

    val total: StorageTotal = versions.storageTotal()

    val candidates: List<CandidateStorage> =
        versions
            .groupBy(VersionStorage::candidate)
            .map { (candidate, candidateVersions) ->
                CandidateStorage(
                    candidate = candidate,
                    displayName = candidateVersions.first().candidateDisplayName,
                    versions = candidateVersions.sortedWith(storageSizeComparator),
                )
            }.sortedWith(
                compareByDescending<CandidateStorage> { it.total.knownBytes }
                    .thenBy { it.displayName.lowercase() }
                    .thenBy(CandidateStorage::candidate),
            )

    companion object {
        val Empty = StorageInventory(emptyList(), scannedAtEpochMillis = 0L)
    }
}

val storageSizeComparator: Comparator<VersionStorage> =
    compareByDescending<VersionStorage> { it.bytes != null }
        .thenByDescending { it.bytes ?: 0L }
        .thenBy { it.candidateDisplayName.lowercase() }
        .thenBy(VersionStorage::candidate)
        .thenBy { it.version }

fun List<VersionStorage>.storageTotal(): StorageTotal {
    var knownBytes = 0L
    var unknownEntries = 0
    for (entry in this) {
        when (val measurement = entry.measurement) {
            is StorageMeasurement.Exact -> {
                if (Long.MAX_VALUE - knownBytes < measurement.bytes) {
                    knownBytes = Long.MAX_VALUE
                    unknownEntries += 1
                } else {
                    knownBytes += measurement.bytes
                }
            }

            is StorageMeasurement.Unknown -> {
                unknownEntries += 1
            }
        }
    }
    return StorageTotal(knownBytes = knownBytes, unknownEntries = unknownEntries)
}
