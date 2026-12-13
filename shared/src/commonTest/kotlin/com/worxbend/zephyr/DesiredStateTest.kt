package com.worxbend.zephyr

import com.worxbend.zephyr.data.EnvironmentSnapshot
import com.worxbend.zephyr.data.SnapshotCandidate
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.ToolchainProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DesiredStateTest {
    @Test
    fun profileBaselineStoresOnlyValidatedToolIdentifiers() {
        val desired =
            desiredStateFromProfile(
                ToolchainProfile(
                    "Backend\nteam",
                    listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0")),
                ),
            )

        assertEquals(DesiredStateSourceKind.Profile, desired.sourceKind)
        assertEquals("Backend team", desired.sourceLabel)
        assertEquals(listOf("gradle", "java"), desired.candidates.map { it.candidate })
        assertFalse(desired.sourceLabel.contains('/'))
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
}
