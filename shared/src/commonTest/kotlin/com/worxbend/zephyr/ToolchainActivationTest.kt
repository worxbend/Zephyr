package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateInstalledState
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.DesiredCandidateState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.settings.ToolchainProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolchainActivationTest {
    @Test
    fun installsEveryMissingTargetBeforeChangingDefaultsAndNeverRemovesVersions() {
        val current =
            listOf(
                candidate("java", default = "17-tem", installed = listOf("17-tem")),
                candidate("gradle", default = "8.0", installed = listOf("8.0", "9.0")),
            )

        val plan =
            planToolchainActivation(
                targets =
                    listOf(
                        InstallTarget("java", "21-tem"),
                        InstallTarget("gradle", "9.0"),
                    ),
                currentCandidates = current,
            )

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            plan,
        )
        assertTrue(plan.none { it.action == SdkmanCommandAction.Uninstall })
    }

    @Test
    fun activationIsIdempotentWhenAllTargetsAreAlreadyDefaults() {
        val current =
            listOf(
                candidate("java", default = "21-tem", installed = listOf("17-tem", "21-tem")),
                candidate("gradle", default = "9.0", installed = listOf("9.0")),
            )

        assertEquals(
            emptyList(),
            planToolchainActivation(
                listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0")),
                current,
            ),
        )
    }

    @Test
    fun danglingDefaultPlansInstallAndSetDefault() {
        val current =
            listOf(
                candidate("java", default = "21-tem", installed = listOf("17-tem")),
            )

        val plan = planToolchainActivation(listOf(InstallTarget("java", "21-tem")), current)

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            plan,
        )
    }

    @Test
    fun malformedTargetsFailClosedWithoutThrowing() {
        val current = listOf(candidate("java", default = "17-tem", installed = listOf("17-tem")))

        assertEquals(
            emptyList(),
            planToolchainActivation(
                listOf(InstallTarget("java", "21-tem"), InstallTarget("../gradle", "9.0")),
                current,
            ),
        )
        assertEquals(
            emptyList(),
            planToolchainActivation(listOf(InstallTarget("java", "current")), current),
        )
        assertEquals(
            emptyList(),
            planToolchainActivation(listOf(InstallTarget("java", "21;bad")), current),
        )
    }

    @Test
    fun typedActivationBoundaryRejectsDefaultBeforeInstall() {
        assertFailsWith<IllegalArgumentException> {
            com.worxbend.zephyr.domain.SdkmanTransaction.ToolchainActivation(
                "Invalid order",
                listOf(
                    PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                    PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.0"),
                ),
            )
        }
    }

    @Test
    fun mergesDuplicateCandidatesAcrossInstalledVersionsAndAmbiguousDefaults() {
        val current =
            listOf(
                candidate("java", default = "21-tem", installed = listOf("21-tem")),
                candidate("java", default = null, installed = listOf("17-tem")),
                candidate("gradle", default = "8.10", installed = listOf("8.10")),
                candidate("gradle", default = "9.0", installed = listOf("9.0")),
            )

        // java 17-tem is installed on the second duplicate entry -> SetDefault only (no reinstall).
        // gradle has conflicting defaults (8.10 vs 9.0) -> ambiguous default must still plan SetDefault for 9.0 (no reinstall).
        val plan =
            planToolchainActivation(
                targets =
                    listOf(
                        InstallTarget("java", "17-tem"),
                        InstallTarget("gradle", "9.0"),
                    ),
                currentCandidates = current,
            )

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "17-tem"),
            ),
            plan,
        )
    }

    @Test
    fun duplicateCandidateTargetsAndHardenedInvalidIdentifiersFailClosedInPlanningAndDesiredState() {
        val current = listOf(candidate("java", default = "17-tem", installed = listOf("17-tem")))

        val duplicateDifferentVersions =
            listOf(
                InstallTarget("java", "21-tem"),
                InstallTarget("java", "17-tem"),
            )
        val duplicateSameVersion =
            listOf(
                InstallTarget("java", "21-tem"),
                InstallTarget("java", "21-tem"),
            )
        assertEquals(emptyList(), planToolchainActivation(duplicateDifferentVersions, current))
        assertEquals(emptyList(), planToolchainActivation(duplicateSameVersion, current))
        assertNull(desiredStateFromProfileOrNull(ToolchainProfile("Backend", duplicateDifferentVersions)))
        assertNull(desiredStateFromProfileOrNull(ToolchainProfile("Backend", duplicateSameVersion)))

        val hardenedInvalidVersions = listOf("a..b", "1.0.", "21/../17", "21/17", "21\\17", ".hidden", "1".repeat(257))
        hardenedInvalidVersions.forEach { badVersion ->
            assertEquals(
                emptyList(),
                planToolchainActivation(listOf(InstallTarget("java", badVersion)), current),
                "Expected fail-closed plan for version '$badVersion'",
            )
            assertNull(
                desiredStateFromProfileOrNull(ToolchainProfile("Backend", listOf(InstallTarget("java", badVersion)))),
                "Expected null desired state for version '$badVersion'",
            )
        }

        val upstreamPlan =
            planToolchainActivation(
                listOf(InstallTarget("java", "25.0.5.1+2-tem")),
                current,
            )
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "25.0.5.1+2-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "25.0.5.1+2-tem"),
            ),
            upstreamPlan,
        )
    }

    @Test
    fun sharedTargetConversionSortsCandidatesAndMatchesProfileDesiredState() {
        val unsortedTargets =
            listOf(
                InstallTarget("maven", "3.9.9"),
                InstallTarget("gradle", "8.14"),
                InstallTarget("java", "21-tem"),
            )
        val expected =
            listOf(
                DesiredCandidateState("gradle", "8.14", listOf("8.14")),
                DesiredCandidateState("java", "21-tem", listOf("21-tem")),
                DesiredCandidateState("maven", "3.9.9", listOf("3.9.9")),
            )

        assertEquals(expected, unsortedTargets.toDesiredCandidateStatesOrNull())
        assertEquals(
            expected,
            desiredStateFromProfile(ToolchainProfile("Backend", unsortedTargets)).candidates,
        )
        assertNull(emptyList<InstallTarget>().toDesiredCandidateStatesOrNull())
        assertNull(
            listOf(InstallTarget("java", "21-tem"), InstallTarget("java", "17-tem"))
                .toDesiredCandidateStatesOrNull(),
        )
        assertNull(
            listOf(InstallTarget("../java", "21-tem")).toDesiredCandidateStatesOrNull(),
        )
    }

    @Test
    fun planToolchainActivationByStateMatchesListPlanningAndFailsClosedOnInvalidTargets() {
        val current =
            listOf(
                candidate("java", default = "17-tem", installed = listOf("17-tem")),
                candidate("gradle", default = "8.0", installed = listOf("8.0", "9.0")),
                candidate("kotlin", default = "2.2", installed = listOf("2.2")),
            )
        val targets =
            listOf(
                InstallTarget("java", "21-tem"),
                InstallTarget("gradle", "9.0"),
                InstallTarget("kotlin", "2.2"),
            )

        val expected = planToolchainActivation(targets, current)
        val fromState = planToolchainActivationByState(targets, current.installedStateByName())
        assertEquals(expected, fromState)
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "9.0"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            fromState,
        )

        val directState =
            mapOf(
                "java" to CandidateInstalledState("java", defaultVersion = "21-tem", installedVersions = setOf("17-tem")),
            )
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
            ),
            planToolchainActivationByState(listOf(InstallTarget("java", "21-tem")), directState),
        )
        assertEquals(emptyList(), planToolchainActivationByState(emptyList(), directState))
        assertEquals(
            emptyList(),
            planToolchainActivationByState(
                listOf(InstallTarget("java", "21-tem"), InstallTarget("java", "17-tem")),
                directState,
            ),
        )
        assertEquals(
            emptyList(),
            planToolchainActivationByState(listOf(InstallTarget("../java", "21-tem")), directState),
        )
    }

    private fun candidate(
        name: String,
        default: String?,
        installed: List<String>,
    ) = Candidate(
        name = name,
        displayName = name,
        kind = if (name == "java") CandidateKind.Jdk else CandidateKind.Sdk,
        installedVersions =
            installed.map { version ->
                CandidateVersion(version, true, version == default, true)
            },
        defaultVersion = default,
        hasLocalOnlyVersions = false,
        localOnlyVersionCount = 0,
        localOnlyVersions = emptyList(),
    )
}
