package com.worxbend.zephyr.domain

/** Shared presentation policy; platform admission still revalidates current filesystem evidence. */
data class CleanupEligibility(
    val eligibleVersions: List<String>,
    val blockedReasons: Map<String, CleanupBlockReason>,
)

enum class CleanupBlockReason {
    Unverified,
    Default,
    Protected,
    NotInstalledLocalOnly,
}

internal fun Set<ProtectedVersion>.containsTarget(
    candidate: String,
    version: String,
): Boolean =
    isValidSdkmanCandidateName(candidate) &&
        isValidSdkmanVersion(version) &&
        ProtectedVersion(candidate, version) in this

fun cleanupEligibility(
    candidate: Candidate,
    protectedVersions: Set<ProtectedVersion>,
    evidenceTrusted: Boolean,
): CleanupEligibility {
    val eligible = mutableListOf<String>()
    val blocked = linkedMapOf<String, CleanupBlockReason>()
    val installedByVersion = candidate.installedVersions.groupBy(CandidateVersion::version)
    val candidateValid = isValidSdkmanCandidateName(candidate.name)
    for (version in candidate.localOnlyVersions.distinct()) {
        val entries = installedByVersion[version].orEmpty()
        val reason =
            when {
                !candidateValid || !isValidSdkmanVersion(version) -> CleanupBlockReason.NotInstalledLocalOnly
                !evidenceTrusted || candidate.remoteEvidence != RemoteEvidenceState.LiveComplete -> CleanupBlockReason.Unverified
                version == candidate.defaultVersion || entries.any(CandidateVersion::isDefault) -> CleanupBlockReason.Default
                protectedVersions.containsTarget(candidate.name, version) -> CleanupBlockReason.Protected
                entries.isEmpty() || entries.any { !it.isInstalled || !it.isConfirmedLocalOnly } -> CleanupBlockReason.NotInstalledLocalOnly
                else -> null
            }
        if (reason == null) eligible += version else blocked[version] = reason
    }
    return CleanupEligibility(eligible.toList(), blocked.toMap())
}
