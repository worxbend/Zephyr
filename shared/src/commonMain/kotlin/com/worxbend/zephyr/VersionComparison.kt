package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.containsTarget
import com.worxbend.zephyr.domain.javaProviderCode
import com.worxbend.zephyr.domain.javaProviderName

internal data class VersionComparisonRow(
    val version: String,
    val vendor: String,
    val installed: Boolean,
    val default: Boolean,
    val available: Boolean,
    val localOnly: Boolean,
    val protected: Boolean,
)

internal fun Candidate.comparisonRows(
    selectedVersions: Set<String>,
    protectedVersions: Set<ProtectedVersion>,
): List<VersionComparisonRow> =
    installedVersions
        .filter { it.version in selectedVersions }
        .groupBy(CandidateVersion::version)
        .map { (version, entries) ->
            val installed = entries.any(CandidateVersion::isInstalled)
            val localOnly = entries.any { it.isInstalled && it.isConfirmedLocalOnly }
            VersionComparisonRow(
                version = version,
                vendor =
                    if (kind == CandidateKind.Jdk || name == "java") {
                        javaProviderName(javaProviderCode(version)) ?: "Unknown"
                    } else {
                        "—"
                    },
                installed = installed,
                default = installed && (entries.any { it.isInstalled && it.isDefault } || defaultVersion == version),
                available = !localOnly && entries.any(CandidateVersion::isRemoteAvailable),
                localOnly = localOnly,
                protected = protectedVersions.containsTarget(name, version),
            )
        }
