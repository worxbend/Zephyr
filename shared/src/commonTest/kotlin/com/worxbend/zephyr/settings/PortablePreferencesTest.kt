package com.worxbend.zephyr.settings

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.DesiredStateSourceKind
import com.worxbend.zephyr.domain.DesiredToolchainState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.MAX_TOOLCHAIN_PROFILE_NAME_LENGTH
import com.worxbend.zephyr.domain.RemoteAvailability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
                "profile\t Backend\tjava\t21-tem",
                "profile\tBackend \tjava\t21-tem",
                "profile\t Backend \tjava\t21-tem",
                "profile\t${"p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1)}\tjava\t21-tem",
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
                // Case-insensitive duplicate profile names across records.
                "profile\tBackend\tjava\t21-tem\nprofile\tbackend\tgradle\t8.14",
            )

        invalidPayloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException>("Expected rejection for payload: $payload") {
                parsePortablePreferences("$base$payload\n")
            }
        }

        // Same candidate across distinct profiles and exact-length profile names remain valid.
        val maxName = "p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
        val validMultiProfile =
            parsePortablePreferences(
                "${base}profile\tBackend\tjava\t21-tem\nprofile\tBackend\tgradle\t8.14\nprofile\t$maxName\tjava\t17-tem\n",
            )
        assertEquals(2, validMultiProfile.toolchainProfiles.size)
        assertEquals(listOf("java", "gradle"), validMultiProfile.toolchainProfiles[0].targets.map(InstallTarget::candidate))
        assertEquals(maxName, validMultiProfile.toolchainProfiles[1].name)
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
                AppSettings(toolchainProfiles = listOf(ToolchainProfile(" Backend", listOf(InstallTarget("java", "21-tem"))))),
                AppSettings(toolchainProfiles = listOf(ToolchainProfile("Backend ", listOf(InstallTarget("java", "21-tem"))))),
                AppSettings(
                    toolchainProfiles =
                        listOf(
                            ToolchainProfile("p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1), listOf(InstallTarget("java", "21-tem"))),
                        ),
                ),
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
                            ToolchainProfile("Backend", listOf(InstallTarget("java", "21-tem"))),
                            ToolchainProfile("backend", listOf(InstallTarget("gradle", "8.14"))),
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

    @Test
    fun canonicalToolchainProfileValidationAndActiveDefaultCaptureEnforceSharedContract() {
        val validProfile =
            ToolchainProfile(
                "Backend JVM",
                listOf(
                    InstallTarget("java", "25.0.5.1+2-tem"),
                    InstallTarget("gradle", "8.14"),
                ),
            )
        assertTrue(validProfile.isValid)
        assertNull(validProfile.validationError())
        assertNull(validProfile.validationIssue())

        assertEquals(
            ToolchainProfileValidationIssue.BlankName,
            ToolchainProfile("   ", validProfile.targets).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.ControlCharactersInName,
            ToolchainProfile("Backend\nJVM", validProfile.targets).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.OuterWhitespace,
            ToolchainProfile(" Backend", validProfile.targets).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.OuterWhitespace,
            ToolchainProfile("Backend ", validProfile.targets).validationIssue(),
        )
        assertEquals(
            "Profile name cannot have leading or trailing whitespace.",
            ToolchainProfile(" Backend ", validProfile.targets).validationError(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.NameTooLong,
            ToolchainProfile("p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1), validProfile.targets).validationIssue(),
        )
        assertEquals(
            "Profile name cannot exceed $MAX_TOOLCHAIN_PROFILE_NAME_LENGTH characters.",
            ToolchainProfile("p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH + 1), validProfile.targets).validationError(),
        )
        assertTrue(ToolchainProfile("p".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH), validProfile.targets).isValid)
        assertEquals(
            ToolchainProfileValidationIssue.EmptyTargets,
            ToolchainProfile("Empty", emptyList()).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.InvalidCandidateName,
            ToolchainProfile("Bad", listOf(InstallTarget("../java", "21-tem"))).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.InvalidVersion,
            ToolchainProfile("Bad", listOf(InstallTarget("java", "a..b"))).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.InvalidVersion,
            ToolchainProfile("Bad", listOf(InstallTarget("java", "1.0."))).validationIssue(),
        )
        assertEquals(
            ToolchainProfileValidationIssue.DuplicateCandidate,
            ToolchainProfile(
                "Dup",
                listOf(
                    InstallTarget("java", "21-tem"),
                    InstallTarget("java", "17-tem"),
                ),
            ).validationIssue(),
        )
        assertFalse(ToolchainProfile("Bad\u0085Name", validProfile.targets).isValid)
        assertEquals("Backend JVM", sanitizeToolchainProfileName("  Backend\n\u0085 JVM\t "))
        assertEquals(
            "a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH - 1),
            sanitizeToolchainProfileName("${"a".repeat(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH - 1)} ${"b".repeat(10)}"),
        )

        val captured =
            captureActiveDefaultTargets(
                listOf(
                    Candidate(
                        name = "../bad",
                        displayName = "Bad",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("1.0", true, true, RemoteAvailability.Available)),
                        defaultVersion = "1.0",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("8.14", true, false, RemoteAvailability.Available)),
                        defaultVersion = "9.0-dangling",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "kotlin",
                        displayName = "Kotlin",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("2.1.0.", true, true, RemoteAvailability.Available)),
                        defaultVersion = "2.1.0.",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "java",
                        displayName = "Java",
                        kind = CandidateKind.Jdk,
                        installedVersions = listOf(CandidateVersion("25.0.5.1+2-tem", true, true, RemoteAvailability.Available)),
                        defaultVersion = "25.0.5.1+2-tem",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "java",
                        displayName = "Java duplicate",
                        kind = CandidateKind.Jdk,
                        installedVersions = listOf(CandidateVersion("17-tem", true, false, RemoteAvailability.Available)),
                        defaultVersion = null,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "ant",
                        displayName = "Ant",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("1.10.15", true, true, RemoteAvailability.Available)),
                        defaultVersion = "1.10.15",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                ),
            )
        assertEquals(
            listOf(
                InstallTarget("ant", "1.10.15"),
                InstallTarget("java", "25.0.5.1+2-tem"),
            ),
            captured,
        )
        assertTrue(ToolchainProfile("Captured", captured).isValid)
    }

    @Test
    fun captureActiveDefaultTargetsUnionsDuplicateVersionsAndClearsConflictingDefaults() {
        val captured =
            captureActiveDefaultTargets(
                listOf(
                    Candidate(
                        name = "java",
                        displayName = "Java conflicting 1",
                        kind = CandidateKind.Jdk,
                        installedVersions = listOf(CandidateVersion("21-tem", true, true, RemoteAvailability.Available)),
                        defaultVersion = "21-tem",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "java",
                        displayName = "Java conflicting 2",
                        kind = CandidateKind.Jdk,
                        installedVersions = listOf(CandidateVersion("17-tem", true, true, RemoteAvailability.Available)),
                        defaultVersion = "17-tem",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle default holder",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("8.10", true, false, RemoteAvailability.Available)),
                        defaultVersion = "8.14",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle version holder",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("8.14", true, false, RemoteAvailability.Available)),
                        defaultVersion = null,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "kotlin",
                        displayName = "Kotlin matching 1",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("2.1.0", true, true, RemoteAvailability.Available)),
                        defaultVersion = "2.1.0",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                    Candidate(
                        name = "kotlin",
                        displayName = "Kotlin matching 2",
                        kind = CandidateKind.Sdk,
                        installedVersions = listOf(CandidateVersion("2.0.21", true, false, RemoteAvailability.Available)),
                        defaultVersion = "2.1.0",
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    ),
                ),
            )

        assertEquals(
            listOf(
                InstallTarget("gradle", "8.14"),
                InstallTarget("kotlin", "2.1.0"),
            ),
            captured,
        )
    }
}
