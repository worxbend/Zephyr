package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CleanupEligibilityTest {
    private val candidate =
        Candidate(
            name = "gradle",
            displayName = "Gradle",
            kind = CandidateKind.Sdk,
            installedVersions =
                listOf("7.6", "8.0", "8.1").map {
                    CandidateVersion(it, true, it == "8.1", RemoteAvailability.LocalOnly)
                },
            defaultVersion = "8.1",
            hasLocalOnlyVersions = true,
            localOnlyVersionCount = 3,
            localOnlyVersions = listOf("7.6", "8.0", "8.1"),
            remoteEvidence = RemoteEvidenceState.LiveComplete,
        )

    @Test
    fun defaultsAndProtectionAreExcludedWithoutRejectingOtherVersions() {
        val result =
            cleanupEligibility(
                candidate,
                setOf(ProtectedVersion("gradle", "8.0"), ProtectedVersion("gradle", "8.1")),
                true,
            )
        assertEquals(listOf("7.6"), result.eligibleVersions)
        assertEquals(CleanupBlockReason.Protected, result.blockedReasons["8.0"])
        assertEquals(CleanupBlockReason.Default, result.blockedReasons["8.1"])
    }

    @Test
    fun containsTargetIgnoresInvalidIdentifiersWithoutThrowing() {
        val protectedVersions = setOf(ProtectedVersion("gradle", "8.0"))
        assertTrue(protectedVersions.containsTarget("gradle", "8.0"))
        assertFalse(protectedVersions.containsTarget("../gradle", "8.0"))
        assertFalse(protectedVersions.containsTarget("gradle", "8.0;bad"))
    }

    @Test
    fun liveDetailMetadataAloneCannotAdmitCleanup() {
        val result = cleanupEligibility(candidate, emptySet(), false)
        assertTrue(result.eligibleVersions.isEmpty())
        assertTrue(result.blockedReasons.values.all { it == CleanupBlockReason.Unverified })
    }

    @Test
    fun staleOrPartialEvidenceNeverAdmitsCleanup() {
        for (evidence in listOf(RemoteEvidenceState.Unknown, RemoteEvidenceState.LivePartial)) {
            assertTrue(cleanupEligibility(candidate.copy(remoteEvidence = evidence), emptySet(), true).eligibleVersions.isEmpty())
        }
    }

    @Test
    fun absentAndRemoteAvailableVersionsAreNotCleanableEvenWithInconsistentLocalOnlyList() {
        val result =
            cleanupEligibility(
                candidate.copy(installedVersions = listOf(CandidateVersion("7.6", true, false, RemoteAvailability.Available))),
                emptySet(),
                true,
            )
        assertTrue(result.eligibleVersions.isEmpty())
    }

    @Test
    fun invalidCandidateOrVersionIdentifiersAreNeverAdmittedToEligibleVersions() {
        val badCandidate =
            candidate.copy(
                name = "../gradle",
                defaultVersion = null,
                installedVersions = listOf(CandidateVersion("7.6", true, false, RemoteAvailability.LocalOnly)),
                localOnlyVersions = listOf("7.6"),
            )
        val badCandidateResult = cleanupEligibility(badCandidate, emptySet(), true)
        assertTrue(badCandidateResult.eligibleVersions.isEmpty())
        assertEquals(CleanupBlockReason.NotInstalledLocalOnly, badCandidateResult.blockedReasons["7.6"])

        val badVersionsCandidate =
            candidate.copy(
                defaultVersion = null,
                installedVersions =
                    listOf(
                        CandidateVersion("7.6", true, false, RemoteAvailability.LocalOnly),
                        CandidateVersion("7.6;rm", true, false, RemoteAvailability.LocalOnly),
                        CandidateVersion("current", true, false, RemoteAvailability.LocalOnly),
                    ),
                localOnlyVersions = listOf("7.6", "7.6;rm", "current"),
            )
        val badVersionsResult = cleanupEligibility(badVersionsCandidate, emptySet(), true)
        assertEquals(listOf("7.6"), badVersionsResult.eligibleVersions)
        assertEquals(CleanupBlockReason.NotInstalledLocalOnly, badVersionsResult.blockedReasons["7.6;rm"])
        assertEquals(CleanupBlockReason.NotInstalledLocalOnly, badVersionsResult.blockedReasons["current"])
    }

    @Test
    fun duplicateInstalledEntriesFailClosedAcrossAllMatchingRecords() {
        val duplicated =
            candidate.copy(
                defaultVersion = null,
                installedVersions =
                    listOf(
                        CandidateVersion("7.6", isInstalled = true, isDefault = true, RemoteAvailability.LocalOnly),
                        CandidateVersion("7.6", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("8.0", isInstalled = false, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("8.0", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("8.1", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        CandidateVersion("8.1", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("8.2", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("8.2", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                    ),
                localOnlyVersions = listOf("7.6", "8.0", "8.1", "8.2"),
            )

        val result = cleanupEligibility(duplicated, emptySet(), evidenceTrusted = true)

        assertEquals(listOf("8.2"), result.eligibleVersions)
        assertEquals(CleanupBlockReason.Default, result.blockedReasons["7.6"])
        assertEquals(CleanupBlockReason.NotInstalledLocalOnly, result.blockedReasons["8.0"])
        assertEquals(CleanupBlockReason.NotInstalledLocalOnly, result.blockedReasons["8.1"])
    }
}
