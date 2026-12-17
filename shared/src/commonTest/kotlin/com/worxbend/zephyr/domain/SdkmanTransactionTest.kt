package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SdkmanTransactionTest {
    @Test
    fun cleanupExpandsIntoAnExactTypedCommandPerVersion() {
        val transaction =
            SdkmanTransaction.CleanLocalOnly(
                candidate = "java",
                versions = listOf("17.0.1-tem", "19.0.2-tem"),
            )

        assertTrue(transaction.destructive)
        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "17.0.1-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "19.0.2-tem"),
            ),
            transaction.commands,
        )
    }

    @Test
    fun transactionPlanRejectsUnsafeCommandArguments() {
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.Install("../java", "21.0.5-tem")
        }
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.Uninstall("java", "21; rm -rf /")
        }
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.CleanLocalOnly("java", listOf("17-tem", "17-tem"))
        }
    }

    @Test
    fun updateActivationPlansUniqueMissingInstallsBeforeAllDefaultChanges() {
        val transaction =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                    UpdateActivationTarget("kotlin", "2.2.0", requiresInstall = false),
                ),
            )

        assertEquals(
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.2.0"),
            ),
            transaction.commands,
        )
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("gradle", "8.14", true),
                    UpdateActivationTarget("gradle", "8.14", false),
                ),
            )
        }
    }

    @Test
    fun snapshotRestoreRejectsDefaultBeforeInstall() {
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.SnapshotRestore(
                listOf(
                    PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                    PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.0"),
                ),
            )
        }
    }

    @Test
    fun installThenDefaultPlansRejectConflictingDefaultsForSameCandidate() {
        val conflicting =
            listOf(
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "17-tem"),
            )

        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.SnapshotRestore(conflicting)
        }
        assertFailsWith<IllegalArgumentException> {
            SdkmanTransaction.ToolchainActivation("Backend", conflicting)
        }
        assertEquals(
            "Plan default steps must target unique candidates.",
            installThenDefaultPlanViolation(conflicting),
        )
    }

    @Test
    fun toolchainActivationRejectsBlankAndControlCharacterProfileNames() {
        val validPlan = listOf(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"))
        listOf("", "   ", "Backend\nTeam", "Backend\rTeam", "Backend\u0000Team", "Backend\u0085Team", "Backend\u009BTeam")
            .forEach { badName ->
                assertFailsWith<IllegalArgumentException> {
                    SdkmanTransaction.ToolchainActivation(badName, validPlan)
                }
            }
    }
}
