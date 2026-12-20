package com.worxbend.zephyr

import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.data.SnapshotCandidate
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.MAX_TOOLCHAIN_PROFILE_NAME_LENGTH
import com.worxbend.zephyr.settings.ToolchainProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DesiredStateTest {
    @Test
    fun profileBaselineStoresOnlyValidatedToolIdentifiers() {
        val desired =
            desiredStateFromProfile(
                ToolchainProfile(
                    "Backend team",
                    listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0")),
                ),
            )

        assertEquals(DesiredStateSourceKind.Profile, desired.sourceKind)
        assertEquals("Backend team", desired.sourceLabel)
        assertEquals(listOf("gradle", "java"), desired.candidates.map { it.candidate })
        assertFalse(desired.sourceLabel.contains('/'))

        val maxLengthName = "p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
        val maxDesired =
            desiredStateFromProfile(
                ToolchainProfile(maxLengthName, listOf(InstallTarget("java", "21-tem"))),
            )
        assertEquals(maxLengthName, maxDesired.sourceLabel)
    }

    @Test
    fun snapshotBaselineUsesCapturedIdentifiersAndTimestampNotSourcePath() {
        val desired =
            desiredStateFromSnapshot(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1234,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "21-tem", listOf("17-tem", "21-tem")),
                        ),
                ),
            )

        assertEquals(DesiredStateSourceKind.Snapshot, desired.sourceKind)
        assertEquals("Snapshot 1234", desired.sourceLabel)
        assertEquals(listOf("17-tem", "21-tem"), desired.candidates.single().installedVersions)
    }

    @Test
    fun snapshotBaselineDeduplicatesCandidatesAndSanitizesDanglingDefaults() {
        val desired =
            desiredStateFromSnapshot(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 42,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "99-dangling", listOf("17-tem", "21-tem")),
                            SnapshotCandidate("java", "17-tem", listOf("17-tem")),
                        ),
                ),
            )

        val java = desired.candidates.single()
        assertEquals("java", java.candidate)
        assertNull(java.defaultVersion)
        assertEquals(listOf("17-tem", "21-tem"), java.installedVersions)
    }

    @Test
    fun orNullHelpersReturnNullForEmptyOrInvalidSources() {
        assertNull(desiredStateFromProfileOrNull(ToolchainProfile("Empty", emptyList())))
        assertNull(
            desiredStateFromProfileOrNull(
                ToolchainProfile("Bad", listOf(InstallTarget("../java", "21-tem"))),
            ),
        )
        assertNull(desiredStateFromSnapshotOrNull(EnvironmentSnapshot(capturedAtEpochMillis = 1, candidates = emptyList())))
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", null, listOf("21;bad"))),
                ),
            ),
        )
    }

    @Test
    fun validationRunsBeforeDeduplicationAndEmptyFilteringAndRejectsInvalidProfileNames() {
        // Duplicate candidate with an invalid version on the later entry must still be rejected.
        assertNull(
            desiredStateFromProfileOrNull(
                ToolchainProfile(
                    "DuplicateBad",
                    listOf(
                        InstallTarget("java", "21-tem"),
                        InstallTarget("java", "21;bad"),
                    ),
                ),
            ),
        )
        // Snapshot entry with empty installed versions and invalid candidate name must be rejected before filtering.
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates =
                        listOf(
                            SnapshotCandidate("../bad", null, emptyList()),
                            SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                        ),
                ),
            ),
        )
        // Duplicate snapshot candidate with an invalid installed version on the second entry must be rejected.
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                            SnapshotCandidate("java", null, listOf("17;bad")),
                        ),
                ),
            ),
        )

        val validTargets = listOf(InstallTarget("java", "21-tem"))
        val invalidProfileNames =
            listOf(
                "Backend\nteam",
                "Backend\u0085Team\u009B1",
                " Backend",
                "Backend ",
                "p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1),
            )
        invalidProfileNames.forEach { badName ->
            val profile = ToolchainProfile(badName, validTargets)
            assertNull(
                desiredStateFromProfileOrNull(profile),
                "Expected invalid profile name '$badName' to be rejected",
            )
            assertFailsWith<IllegalArgumentException> {
                desiredStateFromProfile(profile)
            }
        }
    }

    @Test
    fun malformedOrReservedSnapshotDefaultFailsClosedWhileSyntacticallyValidDanglingDefaultSanitizes() {
        val malformedDefaults = listOf("current", "CURRENT", "../21-tem", "21;bad", "")
        malformedDefaults.forEach { badDefault ->
            assertNull(
                desiredStateFromSnapshotOrNull(
                    EnvironmentSnapshot(
                        capturedAtEpochMillis = 1,
                        candidates = listOf(SnapshotCandidate("java", badDefault, listOf("21-tem"))),
                    ),
                ),
                "Expected malformed default '$badDefault' to fail closed",
            )
            assertNull(
                desiredStateFromSnapshotOrNull(
                    EnvironmentSnapshot(
                        capturedAtEpochMillis = 1,
                        candidates =
                            listOf(
                                SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                                SnapshotCandidate("gradle", badDefault, emptyList()),
                            ),
                    ),
                ),
                "Expected malformed default '$badDefault' on empty candidate entry to fail closed",
            )
        }

        val sanitized =
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "99-dangling", listOf("21-tem"))),
                ),
            )
        val java = requireNotNull(sanitized).candidates.single()
        assertEquals(listOf("21-tem"), java.installedVersions)
        assertNull(java.defaultVersion)
    }

    @Test
    fun rejectsUnsupportedSnapshotSchemaNegativeTimestampAndBlankOrControlOnlyProfileNames() {
        val validCandidates = listOf(SnapshotCandidate("java", "21-tem", listOf("21-tem")))
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    schemaVersion = 99,
                    capturedAtEpochMillis = 1,
                    candidates = validCandidates,
                ),
            ),
        )
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    schemaVersion = 0,
                    capturedAtEpochMillis = 1,
                    candidates = validCandidates,
                ),
            ),
        )
        assertNull(
            desiredStateFromSnapshotOrNull(
                EnvironmentSnapshot(
                    capturedAtEpochMillis = -1,
                    candidates = validCandidates,
                ),
            ),
        )

        val validTargets = listOf(InstallTarget("java", "21-tem"))
        listOf("", "   ", "\n\r\t", "\u0000\u0085\u009B").forEach { blankName ->
            assertNull(
                desiredStateFromProfileOrNull(ToolchainProfile(blankName, validTargets)),
                "Expected blank or control-only profile name to fail closed",
            )
        }
    }
}
