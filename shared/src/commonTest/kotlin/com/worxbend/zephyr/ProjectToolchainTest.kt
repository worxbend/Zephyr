package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateInstalledState
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.InstallTarget
import kotlin.test.Test
import kotlin.test.assertEquals

class ProjectToolchainTest {
    @Test
    fun distinguishesCurrentInstalledAndMissingTargets() {
        val candidate =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions =
                    listOf(
                        CandidateVersion("21-tem", true, true, true),
                        CandidateVersion("17-tem", true, false, true),
                    ),
                defaultVersion = "21-tem",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        val diff =
            compareProjectToolchain(
                listOf(
                    InstallTarget("java", "21-tem"),
                    InstallTarget("java", "17-tem"),
                    InstallTarget("gradle", "8.14"),
                ),
                listOf(candidate),
            )

        assertEquals(
            listOf(ProjectTargetStatus.Current, ProjectTargetStatus.DefaultChange, ProjectTargetStatus.Install),
            diff.map { it.status },
        )
        assertEquals(ProjectWorkspaceStatus.Missing, projectWorkspaceStatus(diff))
        assertEquals(
            ProjectWorkspaceStatus.DefaultsDiffer,
            projectWorkspaceStatus(diff.filterNot { it.status == ProjectTargetStatus.Install }),
        )
        assertEquals(
            ProjectWorkspaceStatus.Ready,
            projectWorkspaceStatus(diff.filter { it.status == ProjectTargetStatus.Current }),
        )
    }

    @Test
    fun danglingDefaultStillRequiresInstall() {
        val candidate =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions = listOf(CandidateVersion("17-tem", true, false, true)),
                defaultVersion = "21-tem",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )

        val diff = compareProjectToolchain(listOf(InstallTarget("java", "21-tem")), listOf(candidate))

        assertEquals(listOf(ProjectTargetStatus.Install), diff.map { it.status })
        assertEquals(ProjectWorkspaceStatus.Missing, projectWorkspaceStatus(diff))
    }

    @Test
    fun mergesDuplicateCandidatesAndTreatsConflictingDefaultsAsDefaultChange() {
        val firstJava =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions = listOf(CandidateVersion("21-tem", true, true, true)),
                defaultVersion = "21-tem",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val secondJava =
            Candidate(
                name = "java",
                displayName = "Java",
                kind = CandidateKind.Jdk,
                installedVersions = listOf(CandidateVersion("17-tem", true, false, true)),
                defaultVersion = null,
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val firstGradle =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions = listOf(CandidateVersion("8.10", true, true, true)),
                defaultVersion = "8.10",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val secondGradle =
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

        val diff =
            compareProjectToolchain(
                listOf(
                    InstallTarget("java", "21-tem"),
                    InstallTarget("java", "17-tem"),
                    InstallTarget("gradle", "8.14"),
                ),
                listOf(firstJava, secondJava, firstGradle, secondGradle),
            )

        assertEquals(
            listOf(
                ProjectTargetStatus.Current,
                ProjectTargetStatus.DefaultChange,
                ProjectTargetStatus.DefaultChange,
            ),
            diff.map(ProjectTargetDiff::status),
        )
    }

    @Test
    fun compareProjectToolchainByStateFailsClosedForInvalidTargetIdentifiers() {
        val installedByName =
            mapOf(
                "java" to
                    CandidateInstalledState(
                        candidate = "java",
                        defaultVersion = "21-tem",
                        installedVersions = setOf("21-tem", "17-tem", "current", "9.0;bad"),
                    ),
                "../java" to
                    CandidateInstalledState(
                        candidate = "../java",
                        defaultVersion = "21-tem",
                        installedVersions = setOf("21-tem"),
                    ),
                "" to
                    CandidateInstalledState(
                        candidate = "",
                        defaultVersion = "1.0",
                        installedVersions = setOf("1.0"),
                    ),
            )

        val diff =
            compareProjectToolchainByState(
                targets =
                    listOf(
                        InstallTarget("java", "21-tem"),
                        InstallTarget("java", "17-tem"),
                        InstallTarget("../java", "21-tem"),
                        InstallTarget("java", "current"),
                        InstallTarget("java", "9.0;bad"),
                        InstallTarget("", "1.0"),
                    ),
                installedByName = installedByName,
            )

        assertEquals(
            listOf(
                ProjectTargetStatus.Current,
                ProjectTargetStatus.DefaultChange,
                ProjectTargetStatus.Invalid,
                ProjectTargetStatus.Invalid,
                ProjectTargetStatus.Invalid,
                ProjectTargetStatus.Invalid,
            ),
            diff.map(ProjectTargetDiff::status),
        )
        assertEquals(ProjectWorkspaceStatus.Invalid, projectWorkspaceStatus(diff))
    }

    @Test
    fun projectWorkspaceStatusHandlesEmptyDiffAndInvalidPrecedence() {
        assertEquals(ProjectWorkspaceStatus.Empty, projectWorkspaceStatus(emptyList()))
        assertEquals(
            ProjectWorkspaceStatus.Invalid,
            projectWorkspaceStatus(
                listOf(
                    ProjectTargetDiff(InstallTarget("java", "21-tem"), ProjectTargetStatus.Install),
                    ProjectTargetDiff(InstallTarget("gradle", "8.14"), ProjectTargetStatus.DefaultChange),
                    ProjectTargetDiff(InstallTarget("../bad", "1.0"), ProjectTargetStatus.Invalid),
                ),
            ),
        )
    }

    @Test
    fun sanitizedBatchInstallTargetsFiltersInvalidAndDeduplicatesValidTargets() {
        val sanitized =
            sanitizedBatchInstallTargets(
                listOf(
                    InstallTarget("gradle", "9.0"),
                    InstallTarget("../java", "21-tem"),
                    InstallTarget("gradle", "9.0"),
                    InstallTarget("java", "current"),
                    InstallTarget("kotlin", "2.1.0"),
                    InstallTarget("kotlin", "2.1.0"),
                ),
            )

        assertEquals(
            listOf(
                InstallTarget("gradle", "9.0"),
                InstallTarget("kotlin", "2.1.0"),
            ),
            sanitized,
        )
        assertEquals(
            emptyList(),
            sanitizedBatchInstallTargets(
                listOf(
                    InstallTarget("../java", "21-tem"),
                    InstallTarget("java", "9.0;bad"),
                ),
            ),
        )
    }
}
