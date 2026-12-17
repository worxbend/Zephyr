package com.worxbend.zephyr

import com.worxbend.zephyr.actions.ZEPHYR_ACTIONS
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GlobalSearchTest {
    private val java =
        Candidate(
            name = "java",
            displayName = "Java",
            kind = CandidateKind.Jdk,
            installedVersions =
                listOf(
                    CandidateVersion("21.0.5-tem", true, true, true),
                ),
            defaultVersion = "21.0.5-tem",
            hasLocalOnlyVersions = false,
            localOnlyVersionCount = 0,
            localOnlyVersions = emptyList(),
        )
    private val gradle =
        CandidateCatalogItem(
            name = "gradle",
            displayName = "Gradle",
            stableVersion = "8.14",
            description = "Build automation",
            websiteUrl = null,
            kind = CandidateKind.Sdk,
            isInstalled = false,
        )

    @Test
    fun indexesCandidatesVersionsSettingsAndActions() {
        val index = buildGlobalSearchIndex(listOf(java), listOf(gradle))

        assertTrue(index.any { it.kind == GlobalSearchKind.Candidate && it.title == "Java" })
        assertTrue(index.any { it.kind == GlobalSearchKind.Candidate && it.title == "Gradle" })
        assertTrue(index.any { it.kind == GlobalSearchKind.Version && it.title == "21.0.5-tem" })
        assertTrue(index.any { it.kind == GlobalSearchKind.Setting && it.title == "Theme preference" })
        assertTrue(index.any { it.kind == GlobalSearchKind.Action && it.title == "Refresh installed state" })
        ZEPHYR_ACTIONS.forEach { descriptor ->
            assertTrue(
                index.any {
                    it.kind == GlobalSearchKind.Action &&
                        it.title == descriptor.title &&
                        it.subtitle == descriptor.description
                },
            )
        }
    }

    @Test
    fun ranksExactAndTitleMatchesBeforeDescriptiveMatches() {
        val results = searchGlobalIndex(buildGlobalSearchIndex(listOf(java), listOf(gradle)), "gradle")

        assertEquals("Gradle", results.first().title)
        assertEquals(GlobalSearchKind.Candidate, results.first().kind)
    }

    @Test
    fun versionResultOpensItsCandidateDetail() {
        val result = searchGlobalIndex(buildGlobalSearchIndex(listOf(java), emptyList()), "21.0.5").single()
        val target = assertIs<GlobalSearchTarget.Navigate>(result.target)

        assertEquals(ZephyrRoute.JdkDetail("java"), target.route)
    }

    @Test
    fun settingsTermsAreSearchable() {
        val result = searchGlobalIndex(buildGlobalSearchIndex(emptyList(), emptyList()), "privacy").single()

        assertEquals("SDKMAN path privacy", result.title)
        assertEquals(ZephyrRoute.Settings, assertIs<GlobalSearchTarget.Navigate>(result.target).route)
    }

    @Test
    fun commandPaletteContainsOnlyExecutableOrNavigationCommands() {
        val commands = commandPaletteItems(buildGlobalSearchIndex(listOf(java), listOf(gradle)))

        assertTrue(commands.isNotEmpty())
        assertTrue(commands.all { it.kind == GlobalSearchKind.Action || it.kind == GlobalSearchKind.Page })
        assertTrue(commands.none { it.kind == GlobalSearchKind.Candidate || it.kind == GlobalSearchKind.Version })
        assertEquals(
            ZephyrShortcutKeys.REFRESH_INSTALLED,
            commands.single { it.title == "Refresh installed state" }.shortcut,
        )
        assertEquals(
            ZephyrShortcutKeys.UPDATE_CENTER,
            commands.single { it.title == "Update Center" }.shortcut,
        )
        assertEquals(
            ZephyrShortcutKeys.TASK_CENTER,
            commands.single { it.title == "Task Center" }.shortcut,
        )
    }

    @Test
    fun versionIndexReportsUnknownRemoteAvailability() {
        val unknownVersion =
            java.copy(
                installedVersions =
                    listOf(
                        CandidateVersion(
                            version = "17.0.12-tem",
                            isInstalled = true,
                            isDefault = false,
                            remoteAvailability = RemoteAvailability.Unknown,
                        ),
                    ),
            )
        val result = searchGlobalIndex(buildGlobalSearchIndex(listOf(unknownVersion), emptyList()), "17.0.12").single()
        assertTrue(result.subtitle.contains("Availability unknown"))
    }

    @Test
    fun versionIndexDeduplicatesHonorsCandidateDefaultAndUsesRemoteAvailabilityLabel() {
        val candidate =
            java.copy(
                defaultVersion = "17.0.12-tem",
                installedVersions =
                    listOf(
                        CandidateVersion(
                            version = "17.0.12-tem",
                            isInstalled = true,
                            isDefault = false,
                            remoteAvailability = RemoteAvailability.LocalOnly,
                        ),
                        CandidateVersion(
                            version = "17.0.12-tem",
                            isInstalled = true,
                            isDefault = true,
                            remoteAvailability = RemoteAvailability.Available,
                        ),
                    ),
            )
        val index = buildGlobalSearchIndex(listOf(candidate, candidate), emptyList())
        val matches = index.filter { it.kind == GlobalSearchKind.Version && it.id == "version:java:17.0.12-tem" }

        assertEquals(1, matches.size)
        val item = matches.single()
        assertTrue(item.subtitle.contains("Default"))
        assertTrue(item.subtitle.contains("Installed"))
        assertTrue(item.subtitle.contains(RemoteAvailability.LocalOnly.label))
        val candidateItem = index.single { it.kind == GlobalSearchKind.Candidate && it.id == "candidate:java" }
        assertTrue(candidateItem.subtitle.contains("1 installed version(s)"))
    }

    @Test
    fun mergesDuplicateCandidatesCountsDistinctInstalledVersionsAndGuardsDanglingDefault() {
        val first =
            java.copy(
                displayName = "Java Primary",
                description = "Primary description",
                defaultVersion = "21.0.5-tem",
                installedVersions =
                    listOf(
                        CandidateVersion("21.0.5-tem", isInstalled = false, isDefault = false, RemoteAvailability.Available),
                        CandidateVersion("17.0.12-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                        CandidateVersion("17.0.12-tem", isInstalled = true, isDefault = false, RemoteAvailability.Available),
                    ),
            )
        val second =
            java.copy(
                displayName = "Java Duplicate",
                description = "Secondary description",
                defaultVersion = null,
                installedVersions =
                    listOf(
                        CandidateVersion("11.0.25-tem", isInstalled = true, isDefault = false, RemoteAvailability.LocalOnly),
                        CandidateVersion("17.0.12-tem", isInstalled = true, isDefault = false, RemoteAvailability.Unknown),
                    ),
            )

        val index = buildGlobalSearchIndex(listOf(first, second), emptyList())
        val candidateItems = index.filter { it.kind == GlobalSearchKind.Candidate && it.id == "candidate:java" }
        assertEquals(1, candidateItems.size)
        val candidateItem = candidateItems.single()
        assertEquals("Java Primary", candidateItem.title)
        assertTrue(candidateItem.subtitle.contains("2 installed version(s)"))
        assertTrue(candidateItem.terms.contains("Primary description"))
        assertTrue(candidateItem.terms.contains("Secondary description"))

        val danglingVersion = index.single { it.kind == GlobalSearchKind.Version && it.id == "version:java:21.0.5-tem" }
        assertTrue(!danglingVersion.subtitle.contains("Default"))
        assertTrue(!danglingVersion.subtitle.contains("Installed"))

        val installed11 = index.single { it.kind == GlobalSearchKind.Version && it.id == "version:java:11.0.25-tem" }
        assertTrue(installed11.subtitle.contains("Java Primary"))
        assertTrue(installed11.subtitle.contains("Installed"))
        assertTrue(installed11.subtitle.contains(RemoteAvailability.LocalOnly.label))
    }
}
