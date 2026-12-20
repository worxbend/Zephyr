package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesiredToolchainStateTest {
    @Test
    fun driftIsDeterministicAndRemediationNeverRemovesExtraVersions() {
        val desired =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Snapshot,
                sourceLabel = "Release baseline",
                candidates =
                    listOf(
                        DesiredCandidateState("java", "21-tem", listOf("17-tem", "21-tem")),
                        DesiredCandidateState("gradle", "9.0", listOf("9.0")),
                    ),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "17-tem",
                    versions =
                        listOf(
                            CandidateVersion("17-tem", true, true, RemoteAvailability.Available),
                            CandidateVersion("11-tem", true, false, RemoteAvailability.Available),
                        ),
                ),
                candidate(
                    "kotlin",
                    default = "2.2",
                    versions = listOf(CandidateVersion("2.2", true, true, RemoteAvailability.Available)),
                ),
            )

        val drift = calculateDesiredStateDrift(desired, current)

        assertEquals(
            listOf(InstallTarget("gradle", "9.0"), InstallTarget("java", "21-tem")),
            drift.missingVersions,
        )
        assertEquals(
            listOf(InstallTarget("gradle", "9.0"), InstallTarget("java", "21-tem")),
            drift.defaultChanges,
        )
        assertEquals(
            listOf(InstallTarget("java", "11-tem"), InstallTarget("kotlin", "2.2")),
            drift.extraInstalledVersions,
        )
        assertTrue(drift.remediationCommands.none { it.action == SdkmanCommandAction.Uninstall })
        assertEquals(
            listOf(
                SdkmanCommandAction.Install,
                SdkmanCommandAction.Install,
                SdkmanCommandAction.SetDefault,
                SdkmanCommandAction.SetDefault,
            ),
            drift.remediationCommands.map(PlannedSdkmanCommand::action),
        )
    }

    @Test
    fun reportsDesiredVersionsThatAreVerifiedLocalOnly() {
        val desired =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "Legacy",
                candidates = listOf(DesiredCandidateState("java", "17-tem", listOf("17-tem"))),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "17-tem",
                    versions =
                        listOf(
                            CandidateVersion("17-tem", true, true, RemoteAvailability.LocalOnly),
                        ),
                ),
            )

        val drift = calculateDesiredStateDrift(desired, current)

        assertTrue(drift.isAligned)
        assertEquals(listOf(InstallTarget("java", "17-tem")), drift.localOnlyDesiredVersions)
    }

    @Test
    fun danglingDefaultRequiresInstallAndDefaultRepairAndExcludesUninstalledLocalOnly() {
        val desired =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "Dangling check",
                candidates = listOf(DesiredCandidateState("java", "21-tem", listOf("21-tem"))),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "21-tem",
                    versions =
                        listOf(
                            CandidateVersion("21-tem", isInstalled = false, isDefault = true, RemoteAvailability.LocalOnly),
                            CandidateVersion("17-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                            CandidateVersion("17-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        ),
                ),
            )

        val drift = calculateDesiredStateDrift(desired, current)

        assertEquals(listOf(InstallTarget("java", "21-tem")), drift.missingVersions)
        assertEquals(listOf(InstallTarget("java", "21-tem")), drift.defaultChanges)
        assertEquals(listOf(InstallTarget("java", "17-tem")), drift.extraInstalledVersions)
        assertEquals(emptyList(), drift.localOnlyDesiredVersions)
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            drift.remediationCommands,
        )
    }

    @Test
    fun mergesDuplicateCandidatesFiltersInvalidExtrasAndSortsExtrasGlobally() {
        val desired =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Snapshot,
                sourceLabel = "Merged baseline",
                candidates =
                    listOf(
                        DesiredCandidateState("java", "21-tem", listOf("17-tem", "21-tem")),
                        DesiredCandidateState("gradle", "8.14", listOf("8.14")),
                    ),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "21-tem",
                    versions =
                        listOf(
                            CandidateVersion("21-tem", isInstalled = true, isDefault = true, RemoteAvailability.Available),
                            CandidateVersion("11-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                            CandidateVersion("current", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        ),
                ),
                candidate(
                    "java",
                    default = null,
                    versions =
                        listOf(
                            CandidateVersion("17-tem", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                            CandidateVersion("08-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                            CandidateVersion("bad;ver", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        ),
                ),
                candidate(
                    "../bad-candidate",
                    default = "1.0",
                    versions = listOf(CandidateVersion("1.0", isInstalled = true, isDefault = true, RemoteAvailability.Available)),
                ),
                candidate(
                    "gradle",
                    default = "8.14",
                    versions = listOf(CandidateVersion("8.14", isInstalled = true, isDefault = true, RemoteAvailability.Available)),
                ),
                candidate(
                    "gradle",
                    default = "8.10",
                    versions = listOf(CandidateVersion("8.10", isInstalled = true, isDefault = false, RemoteAvailability.Available)),
                ),
            )

        val drift = calculateDesiredStateDrift(desired, current)

        assertEquals(emptyList(), drift.missingVersions)
        assertEquals(listOf(InstallTarget("gradle", "8.14")), drift.defaultChanges)
        assertEquals(
            listOf(
                InstallTarget("gradle", "8.10"),
                InstallTarget("java", "08-tem"),
                InstallTarget("java", "11-tem"),
            ),
            drift.extraInstalledVersions,
        )
        assertEquals(listOf(InstallTarget("java", "17-tem")), drift.localOnlyDesiredVersions)
    }

    @Test
    fun enforcesSourceLabelLengthBoundAndControlCharacters() {
        val candidates = listOf(DesiredCandidateState("java", "21-tem", listOf("21-tem")))
        val maxLabel = "a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)

        val valid =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = maxLabel,
                candidates = candidates,
            )
        assertEquals(maxLabel, valid.sourceLabel)
        assertEquals(120, MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
        assertTrue(ZEPHYR_VERSION.isNotBlank())

        assertFailsWith<IllegalArgumentException> {
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1),
                candidates = candidates,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "   ",
                candidates = candidates,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "Team\nProfile",
                candidates = candidates,
            )
        }
    }

    private fun candidate(
        name: String,
        default: String?,
        versions: List<CandidateVersion>,
    ) = Candidate(
        name = name,
        displayName = name,
        kind = if (name == "java") CandidateKind.Jdk else CandidateKind.Sdk,
        installedVersions = versions,
        defaultVersion = default,
        hasLocalOnlyVersions = versions.any(CandidateVersion::isConfirmedLocalOnly),
        localOnlyVersionCount = versions.count(CandidateVersion::isConfirmedLocalOnly),
        localOnlyVersions = versions.filter(CandidateVersion::isConfirmedLocalOnly).map(CandidateVersion::version),
    )
}
