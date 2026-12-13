package com.worxbend.zephyr.settings

import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.InstallTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PortablePreferencesTest {
    @Test
    fun formatRoundTripsDeterministicallyAndApplyPreservesMachineState() {
        val source =
            AppSettings(
                themePreference = ThemePreference.Dark,
                favoriteCandidates = setOf("gradle", "kotlin"),
                toolchainProfiles =
                    listOf(
                        ToolchainProfile("Backend JVM", listOf(InstallTarget("java", "21-tem"))),
                    ),
                projectWorkspaces =
                    listOf(
                        ProjectWorkspaceReference("/private/work/backend/.sdkmanrc", "Backend"),
                    ),
                desiredToolchainState =
                    DesiredToolchainState(
                        sourceKind = DesiredStateSourceKind.Profile,
                        sourceLabel = "Source profile",
                        candidates = listOf(DesiredCandidateState("java", "21-tem", listOf("21-tem"))),
                    ),
                savedJdkFilters = listOf(SavedJdkFilter("Local\tFilter", "17\nlts", "Installed", "tem", "Version")),
                navigationWidthDp = 300,
            )
        val portable = source.portablePreferences()
        val rendered = renderPortablePreferences(portable)
        val parsed = parsePortablePreferences(rendered)

        assertEquals(portable, parsed)
        assertEquals(rendered, renderPortablePreferences(parsed))

        val machineState =
            AppSettings(
                localOnlyObservations = listOf(LocalOnlyObservation("java", "old-local", 123)),
                projectWorkspaces =
                    listOf(
                        ProjectWorkspaceReference("/machine-only/.sdkmanrc", "Local"),
                    ),
                desiredToolchainState =
                    DesiredToolchainState(
                        sourceKind = DesiredStateSourceKind.Snapshot,
                        sourceLabel = "Machine baseline",
                        candidates = listOf(DesiredCandidateState("gradle", "9.0", listOf("9.0"))),
                    ),
            ).applyPortablePreferences(parsed)
        assertEquals(source.themePreference, machineState.themePreference)
        assertEquals(listOf(LocalOnlyObservation("java", "old-local", 123)), machineState.localOnlyObservations)
        assertEquals(
            listOf(ProjectWorkspaceReference("/machine-only/.sdkmanrc", "Local")),
            machineState.projectWorkspaces,
        )
        assertEquals(DesiredStateSourceKind.Snapshot, machineState.desiredToolchainState?.sourceKind)
        assertEquals("Machine baseline", machineState.desiredToolchainState?.sourceLabel)
        assertEquals(false, rendered.contains("/private/work/backend"))
    }

    @Test
    fun carriageReturnsAndEscapeSequencesRoundTripLosslessly() {
        val portable =
            AppSettings(
                savedJdkFilters =
                    listOf(
                        SavedJdkFilter(
                            name = "Win\r\nFilter\t\\r",
                            query = "21\r17\r\n\\n\\t\\\\",
                            status = "Installed",
                            providerCode = "tem",
                            sort = "Version",
                        ),
                    ),
                favoriteJdkVendors = setOf("tem\rzulu"),
                recentCandidates = listOf("java\r\nkotlin"),
            ).portablePreferences()

        val rendered = renderPortablePreferences(portable)
        assertFalse('\r' in rendered)
        assertTrue("\\r" in rendered)

        val parsed = parsePortablePreferences(rendered)
        assertEquals(portable, parsed)
        assertEquals(rendered, renderPortablePreferences(parsed))
        assertEquals(portable, parsePortablePreferences(rendered.replace("\n", "\r\n")))
    }

    @Test
    fun malformedRecordAritiesFailWithIllegalArgumentException() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val malformedRecords =
            listOf(
                "profile\tBackend",
                "profile\tBackend\tjava",
                "profile\tBackend\tjava\t21-tem\textra",
                "filter\tLocal",
                "filter\tLocal\t17\tInstalled\ttem",
                "filter\tLocal\t17\tInstalled\ttem\tVersion\textra",
                "favorite-candidate\tjava\textra",
                "favorite-vendor\ttem\textra",
                "recent\tjava\textra",
            )

        malformedRecords.forEach { record ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for record: $record") {
                parsePortablePreferences("$base$record\n")
            }
        }
    }

    @Test
    fun unknownRecordTagsFailWithIllegalArgumentException() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val unknownRecords =
            listOf(
                "unknown\tvalue",
                "workspace\t/tmp/.sdkmanrc\tBackend",
                "pro\\file\tBackend\tjava\t21-tem",
            )

        unknownRecords.forEach { record ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for unknown record: $record") {
                parsePortablePreferences("$base$record\n")
            }
        }
    }

    @Test
    fun invalidProfileNamesAndSdkmanTargetsFailWithIllegalArgumentException() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val invalidProfiles =
            listOf(
                "profile\t\tjava\t21-tem",
                "profile\t   \tjava\t21-tem",
                "profile\tBackend\\tJVM\tjava\t21-tem",
                "profile\tBackend\\nJVM\tjava\t21-tem",
                "profile\tBackend\\rJVM\tjava\t21-tem",
                "profile\tBackend\u0000JVM\tjava\t21-tem",
                "profile\tBackend\u007FJVM\tjava\t21-tem",
                "profile\tBackend\t\t21-tem",
                "profile\tBackend\t../java\t21-tem",
                "profile\tBackend\tJava\t21-tem",
                "profile\tBackend\tjava;rm\t21-tem",
                "profile\tBackend\tjava\t",
                "profile\tBackend\tjava\t../21-tem",
                "profile\tBackend\tjava\t21 tem",
                "profile\tBackend\tjava\t${"1".repeat(257)}",
            )

        invalidProfiles.forEach { record ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for invalid profile: $record") {
                parsePortablePreferences("$base$record\n")
            }
        }
    }

    @Test
    fun malformedUnknownAndDuplicateScalarLinesFailWithIllegalArgumentException() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val invalidScalarLines =
            listOf(
                "not-a-key-value-pair",
                "=missing-key",
                "unknown-key=value",
                "zephyr-portable-preferences=1",
                "theme=Dark",
                "navigation-width=240",
            )

        invalidScalarLines.forEach { line ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for scalar line: $line") {
                parsePortablePreferences("$base$line\n")
            }
        }
    }

    @Test
    fun invalidEscapesBlankRecordsDuplicateProfileCandidatesAndC1ControlsFail() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val invalidPayloads =
            listOf(
                // Unrecognized escape sequences and trailing lone backslashes.
                "favorite-candidate\tjava\\x",
                "favorite-vendor\ttem\\0",
                "recent\tjava\\",
                "recent\tjava\\\\\\",
                "filter\tLocal\\q\t17\tInstalled\ttem\tVersion",
                // Blank values / filter name.
                "favorite-candidate\t",
                "favorite-candidate\t   ",
                "favorite-vendor\t",
                "favorite-vendor\t   ",
                "recent\t",
                "recent\t   ",
                "filter\t\t17\tInstalled\ttem\tVersion",
                "filter\t   \t17\tInstalled\ttem\tVersion",
                // C1 control characters in profile name.
                "profile\tBackend\u0085JVM\tjava\t21-tem",
                "profile\tBackend\u009BJVM\tjava\t21-tem",
                // Duplicate candidate within the same profile.
                "profile\tBackend\tjava\t21-tem\nprofile\tBackend\tjava\t17-tem",
            )

        invalidPayloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for payload: $payload") {
                parsePortablePreferences("$base$payload\n")
            }
        }

        // Same candidate across distinct profiles remains valid.
        val validMultiProfile =
            parsePortablePreferences(
                "${base}profile\tBackend\tjava\t21-tem\nprofile\tLegacy\tjava\t17-tem\n",
            )
        assertEquals(2, validMultiProfile.toolchainProfiles.size)
    }

    @Test
    fun renderRejectsUnparseableFavoritesRecentsFiltersAndProfiles() {
        val invalidPreferences =
            listOf(
                AppSettings(favoriteCandidates = setOf("")),
                AppSettings(favoriteCandidates = setOf("   ")),
                AppSettings(favoriteJdkVendors = setOf("")),
                AppSettings(favoriteJdkVendors = setOf(" \t ")),
                AppSettings(recentCandidates = listOf("java", "")),
                AppSettings(recentCandidates = listOf("   ")),
                AppSettings(savedJdkFilters = listOf(SavedJdkFilter("  ", "21", "Installed", null, "Version"))),
                AppSettings(toolchainProfiles = listOf(ToolchainProfile("", listOf(InstallTarget("java", "21-tem"))))),
                AppSettings(toolchainProfiles = listOf(ToolchainProfile("Backend\nJVM", listOf(InstallTarget("java", "21-tem"))))),
                AppSettings(toolchainProfiles = listOf(ToolchainProfile("Backend\u0085JVM", listOf(InstallTarget("java", "21-tem"))))),
                AppSettings(toolchainProfiles = listOf(ToolchainProfile("Empty", emptyList()))),
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile("Backend", listOf(InstallTarget("java", "21-tem"))),
                            ToolchainProfile("Backend", listOf(InstallTarget("gradle", "8.14"))),
                        ),
                ),
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile("Backend", listOf(InstallTarget("../java", "21-tem"))),
                        ),
                ),
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile("Backend", listOf(InstallTarget("java", "current"))),
                        ),
                ),
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile(
                                "Backend",
                                listOf(
                                    InstallTarget("java", "21-tem"),
                                    InstallTarget("java", "17-tem"),
                                ),
                            ),
                        ),
                ),
            )

        invalidPreferences.forEach { settings ->
            assertFailsWith<IllegalArgumentException>("Expected render rejection for $settings") {
                renderPortablePreferences(settings.portablePreferences())
            }
        }
    }

    @Test
    fun parseAndRenderDeduplicateRecentCandidatesPreservingInsertionOrder() {
        val base = renderPortablePreferences(AppSettings().portablePreferences())
        val parsed =
            parsePortablePreferences(
                "${base}recent\tjava\nrecent\tkotlin\nrecent\tjava\nrecent\tgradle\nrecent\tkotlin\n",
            )
        assertEquals(listOf("java", "kotlin", "gradle"), parsed.recentCandidates)

        val rendered =
            renderPortablePreferences(
                AppSettings(recentCandidates = listOf("java", "kotlin", "java", "gradle")).portablePreferences(),
            )
        assertEquals(listOf("java", "kotlin", "gradle"), parsePortablePreferences(rendered).recentCandidates)
    }
}
