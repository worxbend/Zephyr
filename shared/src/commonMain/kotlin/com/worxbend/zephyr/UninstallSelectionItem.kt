package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.UninstallTarget
import com.worxbend.zephyr.domain.containsTarget
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion

internal data class UninstallSelectionItem(
    val target: UninstallTarget,
    val displayName: String,
    val kind: CandidateKind,
    val blockedReason: String? = null,
)

private enum class UninstallBlockPriority(
    val reason: String?,
) {
    Selectable(null),
    Protected("Protected version"),
    Default("Default version"),
    InvalidIdentifier("Invalid SDKMAN identifier"),
}

internal fun uninstallSelectionItems(
    candidates: List<Candidate>,
    protectedVersions: Set<ProtectedVersion>,
): List<UninstallSelectionItem> {
    val deduplicated = linkedMapOf<UninstallTarget, Pair<UninstallSelectionItem, UninstallBlockPriority>>()
    for (candidate in candidates) {
        val candidateValid = isValidSdkmanCandidateName(candidate.name)
        for (version in candidate.installedVersions) {
            if (!version.isInstalled) continue
            val target = UninstallTarget(candidate.name, version.version)
            val priority =
                when {
                    !candidateValid || !isValidSdkmanVersion(version.version) -> {
                        UninstallBlockPriority.InvalidIdentifier
                    }

                    version.isDefault || candidate.defaultVersion == version.version -> {
                        UninstallBlockPriority.Default
                    }

                    protectedVersions.containsTarget(candidate.name, version.version) -> {
                        UninstallBlockPriority.Protected
                    }

                    else -> {
                        UninstallBlockPriority.Selectable
                    }
                }
            val existing = deduplicated[target]
            if (existing == null) {
                deduplicated[target] =
                    UninstallSelectionItem(
                        target = target,
                        displayName = candidate.displayName,
                        kind = candidate.kind,
                        blockedReason = priority.reason,
                    ) to priority
            } else if (priority.ordinal > existing.second.ordinal) {
                deduplicated[target] = existing.first.copy(blockedReason = priority.reason) to priority
            }
        }
    }
    return deduplicated.values
        .map { it.first }
        .sortedWith(
            compareBy<UninstallSelectionItem> { it.kind.ordinal }
                .thenBy { it.displayName.lowercase() }
                .thenBy { it.target.version },
        )
}
