package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class OperationJournalTest {
    private val entries =
        listOf(
            OperationJournalEntry(
                id = 2,
                transaction = SdkmanTransaction.Uninstall("java", "17.0.1-tem"),
                startedAtEpochMillis = 200,
                completedAtEpochMillis = 210,
                status = OperationStatus.Failed,
                outcome = "Network unavailable",
            ),
            OperationJournalEntry(
                id = 1,
                transaction = SdkmanTransaction.Install("gradle", "9.0.0"),
                startedAtEpochMillis = 100,
                completedAtEpochMillis = 110,
                status = OperationStatus.Succeeded,
                outcome = "Installed",
            ),
        )

    @Test
    fun searchesActionsCandidatesVersionsStatusesAndOutcomes() {
        assertEquals(listOf(2L), entries.searchOperationJournal("uninstall").map { it.id })
        assertEquals(listOf(1L), entries.searchOperationJournal("gradle").map { it.id })
        assertEquals(listOf(2L), entries.searchOperationJournal("17.0.1").map { it.id })
        assertEquals(listOf(1L), entries.searchOperationJournal("succeeded").map { it.id })
        assertEquals(listOf(2L), entries.searchOperationJournal("network").map { it.id })
        assertEquals(entries, entries.searchOperationJournal(""))
    }

    @Test
    fun resumesFailedUpdateInstallTogetherWithItsSkippedDefault() {
        val transaction =
            SdkmanTransaction.UpdateActivation(
                listOf(UpdateActivationTarget("gradle", "8.14", true)),
            )
        val entry =
            OperationJournalEntry(
                id = 3,
                transaction = transaction,
                startedAtEpochMillis = 300,
                status = OperationStatus.Failed,
                steps =
                    listOf(
                        OperationStep(0, transaction.commands[0], OperationStepStatus.Failed),
                        OperationStep(1, transaction.commands[1], OperationStepStatus.Skipped),
                    ),
            )

        assertEquals(
            transaction,
            assertIs<SdkmanTransaction.UpdateActivation>(entry.resumeTransaction()),
        )
    }

    @Test
    fun withCommandsGuardsMismatchedActionsDuplicatesAndOrderingWithoutThrowing() {
        val installJava = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem")
        val installGradle = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14")
        val uninstallJava = PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "17-tem")
        val uninstallJavaOld = PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "11-tem")
        val setDefaultJava = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem")
        val setDefaultJavaAlt = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "17-tem")
        val setDefaultGradle = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14")

        // Single-command transactions reject mismatched actions and multi-command lists.
        assertNull(SdkmanTransaction.Install("java", "21-tem").withCommands(listOf(uninstallJava)))
        assertNull(SdkmanTransaction.Install("java", "21-tem").withCommands(listOf(installJava, installGradle)))
        assertEquals(
            SdkmanTransaction.Install("gradle", "8.14"),
            SdkmanTransaction.Install("java", "21-tem").withCommands(listOf(installGradle)),
        )
        assertNull(SdkmanTransaction.Uninstall("java", "17-tem").withCommands(listOf(installJava)))
        assertNull(SdkmanTransaction.SetDefault("java", "21-tem").withCommands(listOf(installJava)))

        // Batch transactions reject mismatched actions and duplicates.
        val batchInstall = SdkmanTransaction.BatchInstall(listOf(InstallTarget("java", "21-tem")))
        assertNull(batchInstall.withCommands(listOf(installJava, uninstallJava)))
        assertNull(batchInstall.withCommands(listOf(installJava, installJava)))

        val batchUninstall = SdkmanTransaction.BatchUninstall(listOf(UninstallTarget("java", "17-tem")))
        assertNull(batchUninstall.withCommands(listOf(uninstallJava, installJava)))
        assertNull(batchUninstall.withCommands(listOf(uninstallJava, uninstallJava)))

        // CleanLocalOnly requires Uninstall-only, single candidate, unique versions.
        val clean = SdkmanTransaction.CleanLocalOnly("java", listOf("17-tem", "11-tem"))
        assertNull(clean.withCommands(listOf(installJava)))
        assertNull(clean.withCommands(listOf(uninstallJava, uninstallJava)))
        assertNull(
            clean.withCommands(
                listOf(
                    uninstallJava,
                    PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "gradle", "8.10"),
                ),
            ),
        )
        assertEquals(
            SdkmanTransaction.CleanLocalOnly("java", listOf("17-tem", "11-tem")),
            clean.withCommands(listOf(uninstallJava, uninstallJavaOld)),
        )

        // SnapshotRestore and ToolchainActivation validate allowed actions, uniqueness, and install-before-default order.
        val restore = SdkmanTransaction.SnapshotRestore(listOf(installJava, setDefaultJava))
        assertNull(restore.withCommands(listOf(uninstallJava)))
        assertNull(restore.withCommands(listOf(installJava, installJava)))
        assertNull(restore.withCommands(listOf(setDefaultJava, installGradle)))
        assertNull(restore.withCommands(listOf(setDefaultJava, setDefaultJavaAlt)))
        assertEquals(
            SdkmanTransaction.SnapshotRestore(listOf(installGradle, setDefaultJava)),
            restore.withCommands(listOf(installGradle, setDefaultJava)),
        )

        val activation = SdkmanTransaction.ToolchainActivation("Team", listOf(installJava, setDefaultJava))
        assertNull(activation.withCommands(listOf(uninstallJava)))
        assertNull(activation.withCommands(listOf(installJava, installJava)))
        assertNull(activation.withCommands(listOf(setDefaultJava, installGradle)))
        assertNull(activation.withCommands(listOf(setDefaultJava, setDefaultJavaAlt)))
        assertEquals(
            SdkmanTransaction.ToolchainActivation("Team", listOf(setDefaultJava)),
            activation.withCommands(listOf(setDefaultJava)),
        )

        // UpdateActivation guards duplicate candidates, invalid ordering, unmatched installs, and handles install-only fallback.
        val update =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("java", "21-tem", requiresInstall = true),
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                ),
            )
        assertNull(update.withCommands(listOf(setDefaultJava, setDefaultJavaAlt)))
        assertNull(update.withCommands(listOf(setDefaultJava, installGradle)))
        assertNull(update.withCommands(listOf(installJava, setDefaultGradle)))
        assertNull(update.withCommands(listOf(uninstallJava)))
        assertEquals(
            SdkmanTransaction.Install("java", "21-tem"),
            update.withCommands(listOf(installJava)),
        )
        assertEquals(
            SdkmanTransaction.BatchInstall(listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "8.14"))),
            update.withCommands(listOf(installJava, installGradle)),
        )
    }
}
