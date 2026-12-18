package com.worxbend.zephyr.features.maintenance

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageCleanupDisposition
import com.worxbend.zephyr.domain.VersionStorage
import com.worxbend.zephyr.domain.cleanupEligibility
import com.worxbend.zephyr.viewmodel.ZephyrUiState

/** A detail read is not an audit admission. Only completed, live audit findings grant targets. */
fun trustedCleanupVersionsByCandidate(
    state: ZephyrUiState.Ready,
    candidates: List<Candidate>,
): Map<String, List<String>> {
    // Indexed once (first finding per name, as in trustedCleanupVersions) instead of a scan per candidate.
    val findingsByName =
        state.localOnlyScanProgress
            ?.trustedFindings
            .orEmpty()
            .distinctBy(Candidate::name)
            .associateBy(Candidate::name)
    return candidates
        .mapNotNull { candidate ->
            findingsByName[candidate.name]?.let { finding -> candidate.name to trustedCleanupVersions(state, candidate, finding) }
        }.toMap()
}

fun trustedCleanupVersions(
    state: ZephyrUiState.Ready,
    candidate: Candidate,
): List<String> {
    val finding =
        state.localOnlyScanProgress?.trustedFindings?.firstOrNull { it.name == candidate.name }
            ?: return emptyList()
    return trustedCleanupVersions(state, candidate, finding)
}

private fun trustedCleanupVersions(
    state: ZephyrUiState.Ready,
    candidate: Candidate,
    finding: Candidate,
): List<String> {
    val admitted = cleanupEligibility(finding, state.protectedVersions, evidenceTrusted = true).eligibleVersions.toSet()
    return cleanupEligibility(candidate, state.protectedVersions, evidenceTrusted = true).eligibleVersions.filter { it in admitted }
}

/** What a Storage Center row offers; local-only cleanup is reviewable only once the trusted audit admits the version. */
internal sealed interface StorageCleanupAction {
    data class Review(
        val transaction: SdkmanTransaction,
    ) : StorageCleanupAction

    data object RequiresAudit : StorageCleanupAction

    data object Unavailable : StorageCleanupAction
}

/** [admitted] is [trustedCleanupVersionsByCandidate]: the same gate the view model applies to local-only cleanup. */
internal fun storageCleanupAction(
    entry: VersionStorage,
    admitted: Map<String, List<String>>,
): StorageCleanupAction =
    when (entry.cleanupDisposition) {
        StorageCleanupDisposition.VerifiedLocalOnly -> {
            if (entry.version in admitted[entry.candidate].orEmpty()) {
                StorageCleanupAction.Review(SdkmanTransaction.CleanLocalOnly(entry.candidate, listOf(entry.version)))
            } else {
                StorageCleanupAction.RequiresAudit
            }
        }

        StorageCleanupDisposition.OptionalNonDefault -> {
            StorageCleanupAction.Review(SdkmanTransaction.Uninstall(entry.candidate, entry.version))
        }

        StorageCleanupDisposition.BlockedDefault,
        StorageCleanupDisposition.BlockedProtected,
        -> {
            StorageCleanupAction.Unavailable
        }
    }
