package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EnvironmentSnapshotServiceTest {
    @Test
    fun captureAndRenderingAreDeterministic() {
        val candidates =
            listOf(
                candidate("java", "21-tem", "21-tem", "17-tem"),
                candidate("gradle", "8.14", "8.14"),
            )
        val first = captureEnvironmentSnapshot(candidates, 42)
        val second = captureEnvironmentSnapshot(candidates.reversed(), 42)

        assertEquals(renderEnvironmentSnapshot(first), renderEnvironmentSnapshot(second))
        assertEquals(first, parseEnvironmentSnapshot(renderEnvironmentSnapshot(first)))
    }

    @Test
    fun diffIgnoresInputOrderAndReportsVersionAndDefaultChanges() {
        val previous =
            captureEnvironmentSnapshot(
                listOf(candidate("java", "17-tem", "21-tem", "17-tem")),
                1,
            )
        val current =
            captureEnvironmentSnapshot(
                listOf(candidate("java", "21-tem", "22-tem", "21-tem")),
                2,
            )

        assertEquals(
            listOf(
                SnapshotCandidateDiff(
                    candidate = "java",
                    previousDefault = "17-tem",
                    currentDefault = "21-tem",
                    addedVersions = listOf("22-tem"),
                    removedVersions = listOf("17-tem"),
                ),
            ),
            diffEnvironmentSnapshots(previous, current),
        )
    }

    @Test
    fun restorePlanInstallsMissingVersionsBeforeChangingDefaultsAndCanResume() {
        val snapshot =
            captureEnvironmentSnapshot(
                listOf(
                    candidate("java", "21-tem", "17-tem", "21-tem"),
                    candidate("gradle", "8.14", "8.14"),
                ),
                1,
            )
        val current = listOf(candidate("java", "17-tem", "17-tem"))

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            planSnapshotRestore(snapshot, current),
        )

        val afterPartialRun =
            listOf(
                candidate("java", "17-tem", "17-tem", "21-tem"),
                candidate("gradle", null, "8.14"),
            )
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            planSnapshotRestore(snapshot, afterPartialRun),
        )
    }

    @Test
    fun captureFiltersInvalidIdentifiersAndSanitizesDanglingDefaultsForCleanRoundTrip() {
        val candidates =
            listOf(
                candidate("../bad", "1.0", "1.0"),
                candidate("maven", "3.9.9"),
                candidate("gradle", "99-dangling", "8.14", "bad;ver", "current"),
                candidate("java", "21-tem", "21-tem", "17-tem"),
            )

        val captured = captureEnvironmentSnapshot(candidates, 99)
        assertEquals(listOf("gradle", "java"), captured.candidates.map { it.candidate })
        val gradle = captured.candidates.single { it.candidate == "gradle" }
        assertNull(gradle.defaultVersion)
        assertEquals(listOf("8.14"), gradle.installedVersions)

        val rendered = renderEnvironmentSnapshot(captured)
        assertEquals(captured, parseEnvironmentSnapshot(rendered))
    }

    @Test
    fun renderRejectsInvalidIdentifiersDuplicatesAndDanglingDefaults() {
        val invalidSnapshots =
            listOf(
                EnvironmentSnapshot(
                    schemaVersion = 99,
                    capturedAtEpochMillis = 1,
                    candidates = emptyList(),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = -1,
                    candidates = emptyList(),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("../java", "21-tem", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "21;bad", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", null, listOf("21-tem", "bad;ver"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "99-dangling", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                            SnapshotCandidate("java", "17-tem", listOf("17-tem")),
                        ),
                ),
            )

        invalidSnapshots.forEach { snapshot ->
            assertFailsWith<IllegalArgumentException>("Expected render rejection for $snapshot") {
                renderEnvironmentSnapshot(snapshot)
            }
        }
    }

    @Test
    fun restorePlanDeduplicatesSnapshotEntriesAndRepairsBrokenDefaultLinks() {
        val snapshot =
            EnvironmentSnapshot(
                capturedAtEpochMillis = 42,
                candidates =
                    listOf(
                        SnapshotCandidate("java", "21-tem", listOf("21-tem", "21-tem", "17-tem")),
                        SnapshotCandidate("java", "17-tem", listOf("17-tem")),
                    ),
            )
        // Current environment has a broken default link pointing to 21-tem while only 17-tem is installed.
        val current = listOf(candidate("java", default = "21-tem", "17-tem"))

        val commands = planSnapshotRestore(snapshot, current)

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            commands,
        )
        assertEquals(commands, SdkmanTransaction.SnapshotRestore(commands).commands)
    }

    @Test
    fun restorePlanFailsClosedForInvalidSchemaTimestampAndIdentifiersWithoutThrowing() {
        val current = listOf(candidate("java", "17-tem", "17-tem"))
        val invalidSnapshots =
            listOf(
                EnvironmentSnapshot(
                    schemaVersion = 99,
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "21-tem", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = -1,
                    candidates = listOf(SnapshotCandidate("java", "21-tem", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("../java", "21-tem", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "current", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", "a..b", listOf("21-tem"))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates = listOf(SnapshotCandidate("java", null, listOf("21-tem", "1.0."))),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates =
                        listOf(
                            SnapshotCandidate("../bad", null, emptyList()),
                            SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                        ),
                ),
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 1,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "21-tem", listOf("21-tem")),
                            SnapshotCandidate("java", null, listOf("17;bad")),
                        ),
                ),
            )

        invalidSnapshots.forEach { snapshot ->
            assertEquals(emptyList(), planSnapshotRestore(snapshot, current), "Expected fail-closed plan for $snapshot")
        }
    }

    @Test
    fun restorePlanSanitizesDanglingSnapshotDefaultsAndFiltersEmptyEntriesBeforeDeduplicating() {
        val snapshot =
            EnvironmentSnapshot(
                capturedAtEpochMillis = 42,
                candidates =
                    listOf(
                        SnapshotCandidate("java", null, emptyList()),
                        SnapshotCandidate("java", "99-dangling", listOf("21-tem")),
                        SnapshotCandidate("gradle", null, emptyList()),
                        SnapshotCandidate("gradle", "8.14", listOf("8.14")),
                    ),
            )
        val current = listOf(candidate("java", "17-tem", "17-tem"))

        val commands = planSnapshotRestore(snapshot, current)

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14"),
            ),
            commands,
        )
        assertEquals(commands, SdkmanTransaction.SnapshotRestore(commands).commands)
    }

    @Test
    fun parseRejectsMissingInvalidAndNegativeTimestampsWithIllegalArgumentException() {
        val invalidPayloads =
            listOf(
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\n",
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\ncaptured-at-epoch-millis=not-a-number\n",
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\ntimestamp=42\n",
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\ncaptured-at-epoch-millis=-1\n",
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\ncaptured-at-epoch-millis=${Long.MIN_VALUE}\n",
            )

        invalidPayloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException>("Expected parse rejection for payload: $payload") {
                parseEnvironmentSnapshot(payload)
            }
        }

        val epochZero =
            parseEnvironmentSnapshot(
                "zephyr-environment-snapshot=$CURRENT_SNAPSHOT_SCHEMA\ncaptured-at-epoch-millis=0\n",
            )
        assertEquals(0L, epochZero.capturedAtEpochMillis)
        assertEquals(emptyList(), epochZero.candidates)
    }

    @Test
    fun captureAggregatesDuplicateCandidateVersionsAndClearsConflictingDefaults() {
        val candidates =
            listOf(
                candidate("java", default = "21-tem", "21-tem"),
                candidate("java", default = "17-tem", "17-tem", "bad;ver"),
                candidate("gradle", default = "8.14", "8.10"),
                candidate("gradle", default = null, "8.14"),
                candidate("kotlin", default = "2.1.0", "2.1.0"),
                candidate("kotlin", default = "2.1.0", "2.0.21"),
            )

        val captured = captureEnvironmentSnapshot(candidates, 123)

        assertEquals(
            listOf(
                SnapshotCandidate("gradle", "8.14", listOf("8.10", "8.14")),
                SnapshotCandidate("java", null, listOf("17-tem", "21-tem")),
                SnapshotCandidate("kotlin", "2.1.0", listOf("2.0.21", "2.1.0")),
            ),
            captured.candidates,
        )
        assertEquals(captured, parseEnvironmentSnapshot(renderEnvironmentSnapshot(captured)))
    }

    private fun candidate(
        name: String,
        default: String?,
        vararg versions: String,
    ) = Candidate(
        name = name,
        displayName = name,
        kind = if (name == "java") CandidateKind.Jdk else CandidateKind.Sdk,
        installedVersions =
            versions.map {
                CandidateVersion(
                    it,
                    isInstalled = true,
                    isDefault = it == default,
                    remoteAvailability = RemoteAvailability.Available,
                )
            },
        defaultVersion = default,
        hasLocalOnlyVersions = false,
        localOnlyVersionCount = 0,
        localOnlyVersions = emptyList(),
    )
}
