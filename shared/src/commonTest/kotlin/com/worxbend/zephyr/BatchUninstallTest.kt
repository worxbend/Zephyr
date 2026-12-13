package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BatchUninstallTest {
    @Test
    fun defaultAndProtectedVersionsAreNotEligible() {
        val candidate =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion("8.10", true, true, true),
                        CandidateVersion("8.11", true, false, true),
                        CandidateVersion("8.12", true, false, true),
                    ),
                defaultVersion = "8.10",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        val items =
            uninstallSelectionItems(
                listOf(candidate),
                setOf(ProtectedVersion("gradle", "8.11")),
            )

        assertEquals("Default version", items.single { it.target.version == "8.10" }.blockedReason)
        assertEquals("Protected version", items.single { it.target.version == "8.11" }.blockedReason)
        assertNull(items.single { it.target.version == "8.12" }.blockedReason)
    }

    @Test
    fun invalidIdentifiersAreBlockedAndDuplicatesKeepStrictestReason() {
        val invalidCandidate =
            Candidate(
                name = "../gradle",
                displayName = "Bad Gradle",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion("8.10", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                        CandidateVersion("8.10", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                    ),
                defaultVersion = "8.10",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val duplicateCandidateA =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion("8.10", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                        CandidateVersion("8.11", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                        CandidateVersion("8.12", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                        CandidateVersion("8.13;bad", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                    ),
                defaultVersion = null,
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val duplicateCandidateB =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion("8.10", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                        CandidateVersion("8.11", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                        CandidateVersion("8.12", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                    ),
                defaultVersion = "8.10",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        val items =
            uninstallSelectionItems(
                listOf(invalidCandidate, duplicateCandidateA, duplicateCandidateB),
                setOf(ProtectedVersion("gradle", "8.10"), ProtectedVersion("gradle", "8.11")),
            )

        assertEquals(items.size, items.map { it.target }.distinct().size)
        assertEquals(
            "Invalid SDKMAN identifier",
            items.single { it.target.candidate == "../gradle" && it.target.version == "8.10" }.blockedReason,
        )
        assertEquals(
            "Invalid SDKMAN identifier",
            items.single { it.target.candidate == "gradle" && it.target.version == "8.13;bad" }.blockedReason,
        )
        assertEquals(
            "Default version",
            items.single { it.target.candidate == "gradle" && it.target.version == "8.10" }.blockedReason,
        )
        assertEquals(
            "Protected version",
            items.single { it.target.candidate == "gradle" && it.target.version == "8.11" }.blockedReason,
        )
        assertNull(
            items.single { it.target.candidate == "gradle" && it.target.version == "8.12" }.blockedReason,
        )
    }
}
