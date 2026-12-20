package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun repairActivationOrNullReturnsNullWhenNoRemediationIsNeeded() {
        val desired =
            DesiredToolchainState(
                sourceKind = DesiredStateSourceKind.Profile,
                sourceLabel = "Aligned baseline",
                candidates = listOf(DesiredCandidateState("java", "21-tem", listOf("21-tem"))),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "21-tem",
                    versions =
                        listOf(
                            CandidateVersion("21-tem", isInstalled = true, isDefault = true, RemoteAvailability.LocalOnly),
                            CandidateVersion("17-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        ),
                ),
            )

        val drift = calculateDesiredStateDrift(desired, current)
        assertTrue(drift.remediationCommands.isEmpty())
        assertEquals(listOf(InstallTarget("java", "17-tem")), drift.extraInstalledVersions)
        assertEquals(listOf(InstallTarget("java", "21-tem")), drift.localOnlyDesiredVersions)
        assertNull(desired.repairActivationOrNull(drift))
    }

    @Test
    fun repairActivationOrNullBoundsProfileNameAndTrimsTrailingWhitespaceAfterTruncation() {
        val candidates = listOf(DesiredCandidateState("java", "21-tem", listOf("21-tem")))
        val drift =
            DesiredStateDrift(
                missingVersions = listOf(InstallTarget("java", "21-tem")),
                defaultChanges = listOf(InstallTarget("java", "21-tem")),
                extraInstalledVersions = emptyList(),
                localOnlyDesiredVersions = emptyList(),
            )

        val label104 = "a".repeat(104)
        val activation104 =
            assertNotNull(
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Profile,
                    sourceLabel = label104,
                    candidates = candidates,
                ).repairActivationOrNull(drift),
            )
        assertEquals("Desired state · $label104", activation104.profileName)
        assertEquals(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH, activation104.profileName.length)
        assertEquals(drift.remediationCommands, activation104.commands)

        val label105 = "b".repeat(104) + "X"
        assertEquals(105, label105.length)
        val activation105 =
            assertNotNull(
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Profile,
                    sourceLabel = label105,
                    candidates = candidates,
                ).repairActivationOrNull(drift),
            )
        assertEquals("Desired state · ${"b".repeat(104)}", activation105.profileName)
        assertEquals(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH, activation105.profileName.length)

        val label120 = "c".repeat(120)
        val activation120 =
            assertNotNull(
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Snapshot,
                    sourceLabel = label120,
                    candidates = candidates,
                ).repairActivationOrNull(drift),
            )
        assertEquals("Desired state · ${"c".repeat(104)}", activation120.profileName)
        assertEquals(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH, activation120.profileName.length)

        val boundaryWhitespace105 = "d".repeat(101) + "   z"
        assertEquals(105, boundaryWhitespace105.length)
        val trimmedBoundary =
            assertNotNull(
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Profile,
                    sourceLabel = boundaryWhitespace105,
                    candidates = candidates,
                ).repairActivationOrNull(drift),
            )
        assertEquals("Desired state · ${"d".repeat(101)}", trimmedBoundary.profileName)
        assertTrue(trimmedBoundary.profileName.isNotBlank())
        assertTrue(trimmedBoundary.profileName.length <= MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
        assertTrue(!trimmedBoundary.profileName.last().isWhitespace())

        val leadingWhitespace120 = " ".repeat(119) + "z"
        assertEquals(120, leadingWhitespace120.length)
        val trimmedPrefixOnly =
            assertNotNull(
                DesiredToolchainState(
                    sourceKind = DesiredStateSourceKind.Profile,
                    sourceLabel = leadingWhitespace120,
                    candidates = candidates,
                ).repairActivationOrNull(drift),
            )
        assertEquals("Desired state ·", trimmedPrefixOnly.profileName)
        assertTrue(trimmedPrefixOnly.profileName.isNotBlank())
        assertTrue(trimmedPrefixOnly.profileName.length <= MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
    }

    @Test
    fun planInstallThenDefaultByStateMatchesCandidatePlanningAndRejectsDuplicateCandidates() {
        val desired =
            listOf(
                DesiredCandidateState("java", "21-tem", listOf("17-tem", "21-tem")),
                DesiredCandidateState("gradle", "9.0", listOf("9.0")),
                DesiredCandidateState("kotlin", "2.2", listOf("2.2")),
            )
        val current =
            listOf(
                candidate(
                    "java",
                    default = "17-tem",
                    versions = listOf(CandidateVersion("17-tem", true, true, RemoteAvailability.Available)),
                ),
                candidate(
                    "gradle",
                    default = "8.14",
                    versions =
                        listOf(
                            CandidateVersion("8.14", true, true, RemoteAvailability.Available),
                            CandidateVersion("9.0", true, false, RemoteAvailability.Available),
                        ),
                ),
                candidate(
                    "kotlin",
                    default = "2.2",
                    versions = listOf(CandidateVersion("2.2", true, true, RemoteAvailability.Available)),
                ),
            )

        val expected =
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            )
        val fromList = planInstallThenDefault(desired, current)
        val fromState = planInstallThenDefaultByState(desired, current.installedStateByName())

        assertEquals(expected, fromList)
        assertEquals(fromList, fromState)

        assertFailsWith<IllegalArgumentException> {
            planInstallThenDefaultByState(
                listOf(
                    DesiredCandidateState("java", "21-tem", listOf("21-tem")),
                    DesiredCandidateState("java", "17-tem", listOf("17-tem")),
                ),
                current.installedStateByName(),
            )
        }
    }

    @Test
    fun desiredStateDriftEnforcesTargetIdentifiersAndUniqueness() {
        val empty =
            DesiredStateDrift(
                missingVersions = emptyList(),
                defaultChanges = emptyList(),
                extraInstalledVersions = emptyList(),
                localOnlyDesiredVersions = emptyList(),
            )
        assertTrue(empty.isAligned)

        val valid =
            DesiredStateDrift(
                missingVersions = listOf(InstallTarget("java", "17-tem"), InstallTarget("java", "21-tem")),
                defaultChanges = listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0")),
                extraInstalledVersions = listOf(InstallTarget("java", "11-tem"), InstallTarget("java", "8-tem")),
                localOnlyDesiredVersions = listOf(InstallTarget("java", "17-tem"), InstallTarget("java", "21-tem")),
            )
        assertEquals(2, valid.missingVersions.size)
        assertEquals(2, valid.defaultChanges.size)

        val invalidTargets =
            listOf(
                InstallTarget("../java", "21-tem"),
                InstallTarget("Java", "21-tem"),
                InstallTarget("java", "current"),
                InstallTarget("java", "21-tem;bad"),
            )
        for (invalid in invalidTargets) {
            assertFailsWith<IllegalArgumentException> {
                DesiredStateDrift(listOf(invalid), emptyList(), emptyList(), emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                DesiredStateDrift(emptyList(), listOf(invalid), emptyList(), emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                DesiredStateDrift(emptyList(), emptyList(), listOf(invalid), emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                DesiredStateDrift(emptyList(), emptyList(), emptyList(), listOf(invalid))
            }
        }

        val java21 = InstallTarget("java", "21-tem")
        val java17 = InstallTarget("java", "17-tem")
        assertFailsWith<IllegalArgumentException> {
            DesiredStateDrift(listOf(java21, java21), emptyList(), emptyList(), emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredStateDrift(emptyList(), listOf(java21, java21), emptyList(), emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredStateDrift(emptyList(), listOf(java21, java17), emptyList(), emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredStateDrift(emptyList(), emptyList(), listOf(java21, java21), emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            DesiredStateDrift(emptyList(), emptyList(), emptyList(), listOf(java21, java21))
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
