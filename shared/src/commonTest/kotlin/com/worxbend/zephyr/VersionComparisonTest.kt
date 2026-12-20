package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VersionComparisonTest {
    @Test
    fun derivesVendorAndSafetyStatusForSelectedVersions() {
        val candidate =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions =
                    listOf(
                        CandidateVersion("21.0.5-tem", true, true, true),
                        CandidateVersion("17.0.12-zulu", true, false, false),
                    ),
                defaultVersion = "21.0.5-tem",
                hasLocalOnlyVersions = true,
                localOnlyVersionCount = 1,
                localOnlyVersions = listOf("17.0.12-zulu"),
            )

        val rows =
            candidate.comparisonRows(
                setOf("21.0.5-tem", "17.0.12-zulu"),
                setOf(ProtectedVersion("java", "17.0.12-zulu")),
            )

        assertEquals("Eclipse Temurin", rows.first().vendor)
        assertTrue(rows.first().default)
        assertTrue(rows.last().localOnly)
        assertTrue(rows.last().protected)
    }

    @Test
    fun foldsDuplicateVersionsPreservingOrderAndLocalOnlySafetyAndIgnoresUninstalledDanglingDefault() {
        val candidate =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions =
                    listOf(
                        CandidateVersion("17.0.12-zulu", isInstalled = false, isDefault = false, RemoteAvailability.Available),
                        CandidateVersion("21.0.5-tem", isInstalled = false, isDefault = false, RemoteAvailability.Available),
                        CandidateVersion("17.0.12-zulu", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("11.0.25-tem", isInstalled = true, isDefault = false, RemoteAvailability.Unknown),
                        CandidateVersion("11.0.25-tem", isInstalled = true, isDefault = true, RemoteAvailability.Available),
                    ),
                defaultVersion = "21.0.5-tem",
                hasLocalOnlyVersions = true,
                localOnlyVersionCount = 1,
                localOnlyVersions = listOf("17.0.12-zulu"),
            )

        val rows =
            candidate.comparisonRows(
                selectedVersions = setOf("17.0.12-zulu", "21.0.5-tem", "11.0.25-tem"),
                protectedVersions = emptySet(),
            )

        assertEquals(listOf("17.0.12-zulu", "21.0.5-tem", "11.0.25-tem"), rows.map(VersionComparisonRow::version))

        val zulu = rows[0]
        assertTrue(zulu.installed)
        assertFalse(zulu.default)
        assertTrue(zulu.localOnly)
        assertFalse(zulu.available)

        val danglingDefault = rows[1]
        assertFalse(danglingDefault.installed)
        assertFalse(danglingDefault.default)
        assertTrue(danglingDefault.available)
        assertFalse(danglingDefault.localOnly)

        val tem11 = rows[2]
        assertTrue(tem11.installed)
        assertTrue(tem11.default)
        assertTrue(tem11.available)
        assertFalse(tem11.localOnly)
    }

    @Test
    fun resolvesVendorUsingJdkKindAndUsesDashForSdks() {
        val customJdk =
            Candidate(
                name = "custom-jdk",
                displayName = "Custom JDK",
                kind = CandidateKind.Jdk,
                installedVersions = listOf(CandidateVersion("21.0.5-tem", true, true, true)),
                defaultVersion = "21.0.5-tem",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val sdk =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                defaultVersion = "8.14",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        assertEquals("Eclipse Temurin", customJdk.comparisonRows(setOf("21.0.5-tem"), emptySet()).single().vendor)
        assertEquals("—", sdk.comparisonRows(setOf("8.14"), emptySet()).single().vendor)
    }

    @Test
    fun uninstalledDanglingDefaultWithLocalOnlyAvailabilityNeverReportsDefaultOrLocalOnly() {
        val candidate =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions =
                    listOf(
                        CandidateVersion(
                            version = "21.0.5-tem",
                            isInstalled = false,
                            isDefault = true,
                            remoteAvailability = RemoteAvailability.LocalOnly,
                        ),
                    ),
                defaultVersion = "21.0.5-tem",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        val row = candidate.comparisonRows(setOf("21.0.5-tem"), emptySet()).single()
        assertFalse(row.installed)
        assertFalse(row.default)
        assertFalse(row.localOnly)
        assertFalse(row.available)
    }
}
