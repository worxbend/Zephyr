package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun resumableCommandsExcludeDependentSetDefaultWhileInstallIsIndeterminateOrRunning() {
        val update =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("java", "21-tem", requiresInstall = true),
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                ),
            )
        for (installStatus in listOf(OperationStepStatus.Indeterminate, OperationStepStatus.Running)) {
            val entry =
                OperationJournalEntry(
                    id = 10,
                    transaction = update,
                    startedAtEpochMillis = 500,
                    status = OperationStatus.Indeterminate,
                    steps =
                        listOf(
                            OperationStep(0, update.commands[0], installStatus),
                            OperationStep(1, update.commands[1], OperationStepStatus.Failed),
                            OperationStep(2, update.commands[2], OperationStepStatus.Skipped),
                            OperationStep(3, update.commands[3], OperationStepStatus.Pending),
                        ),
                )

            assertEquals(
                listOf(update.commands[1], update.commands[3]),
                entry.resumableCommands(),
            )
            assertEquals(
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                ),
                entry.resumeTransaction(),
            )
        }

        // Single target whose install is indeterminate cannot resume its dependent SetDefault alone.
        val singleUpdate =
            SdkmanTransaction.UpdateActivation(
                listOf(UpdateActivationTarget("java", "21-tem", requiresInstall = true)),
            )
        val blockedEntry =
            OperationJournalEntry(
                id = 11,
                transaction = singleUpdate,
                startedAtEpochMillis = 600,
                status = OperationStatus.Indeterminate,
                steps =
                    listOf(
                        OperationStep(0, singleUpdate.commands[0], OperationStepStatus.Indeterminate),
                        OperationStep(1, singleUpdate.commands[1], OperationStepStatus.Pending),
                    ),
            )
        assertEquals(emptyList(), blockedEntry.resumableCommands())
        assertNull(blockedEntry.resumeTransaction())

        // A SetDefault targeting a different version of the same candidate is not blocked by an unrelated install.
        val installJava21 = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem")
        val setDefaultJava17 = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "17-tem")
        val restore = SdkmanTransaction.SnapshotRestore(listOf(installJava21, setDefaultJava17))
        val restoreEntry =
            OperationJournalEntry(
                id = 12,
                transaction = restore,
                startedAtEpochMillis = 700,
                status = OperationStatus.Indeterminate,
                steps =
                    listOf(
                        OperationStep(0, installJava21, OperationStepStatus.Indeterminate),
                        OperationStep(1, setDefaultJava17, OperationStepStatus.Pending),
                    ),
            )
        assertEquals(listOf(setDefaultJava17), restoreEntry.resumableCommands())
        assertEquals(SdkmanTransaction.SnapshotRestore(listOf(setDefaultJava17)), restoreEntry.resumeTransaction())
    }

    @Test
    fun enforcesStepAndJournalEntryInvariants() {
        val installJava = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem")
        val setDefaultJava = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem")
        val batch =
            SdkmanTransaction.SnapshotRestore(
                listOf(installJava, setDefaultJava),
            )

        assertFailsWith<IllegalArgumentException> {
            OperationStep(index = -1, command = installJava)
        }
        assertFailsWith<IllegalArgumentException> {
            OperationStep(index = 0, command = installJava, completedAtEpochMillis = -1)
        }

        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(id = 0, transaction = batch, startedAtEpochMillis = 100)
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(id = -3, transaction = batch, startedAtEpochMillis = 100)
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(id = 1, transaction = batch, startedAtEpochMillis = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                completedAtEpochMillis = 99,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                steps =
                    listOf(
                        OperationStep(0, installJava),
                        OperationStep(2, setDefaultJava),
                    ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                steps =
                    listOf(
                        OperationStep(1, setDefaultJava),
                        OperationStep(0, installJava),
                    ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                steps = listOf(OperationStep(0, installJava)),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                steps =
                    listOf(
                        OperationStep(0, setDefaultJava),
                        OperationStep(1, installJava),
                    ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OperationJournalEntry(
                id = 1,
                transaction = batch,
                startedAtEpochMillis = 100,
                steps =
                    listOf(
                        OperationStep(0, installJava, OperationStepStatus.Succeeded, completedAtEpochMillis = 99),
                        OperationStep(1, setDefaultJava, OperationStepStatus.Pending),
                    ),
            )
        }
    }

    @Test
    fun runningJournalEntryNeverExposesResumableCommands() {
        val transaction =
            SdkmanTransaction.UpdateActivation(
                listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
            )
        val runningEntry =
            OperationJournalEntry(
                id = 20,
                transaction = transaction,
                startedAtEpochMillis = 1_000,
                status = OperationStatus.Running,
                steps =
                    listOf(
                        OperationStep(0, transaction.commands[0], OperationStepStatus.Running),
                        OperationStep(1, transaction.commands[1], OperationStepStatus.Pending),
                    ),
            )
        val runningWithFailedStep =
            runningEntry.copy(
                steps =
                    listOf(
                        OperationStep(0, transaction.commands[0], OperationStepStatus.Failed),
                        OperationStep(1, transaction.commands[1], OperationStepStatus.Skipped),
                    ),
            )

        assertEquals(emptyList(), runningEntry.resumableCommands())
        assertNull(runningEntry.resumeTransaction())
        assertEquals(emptyList(), runningWithFailedStep.resumableCommands())
        assertNull(runningWithFailedStep.resumeTransaction())
    }

    @Test
    fun succeededJournalEntryNeverExposesResumableCommandsEvenWithDefaultPendingSteps() {
        val install = SdkmanTransaction.Install("gradle", "8.14")
        val succeededWithPendingDefaultSteps =
            OperationJournalEntry(
                id = 21,
                transaction = install,
                startedAtEpochMillis = 1_000,
                completedAtEpochMillis = 1_100,
                status = OperationStatus.Succeeded,
                outcome = "Installed",
            )
        val update =
            SdkmanTransaction.UpdateActivation(
                listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
            )
        val succeededUpdateWithPendingSteps =
            OperationJournalEntry(
                id = 22,
                transaction = update,
                startedAtEpochMillis = 1_200,
                completedAtEpochMillis = 1_300,
                status = OperationStatus.Succeeded,
                outcome = "Completed",
            )
        val succeededWithFailedStep =
            succeededUpdateWithPendingSteps.copy(
                steps =
                    listOf(
                        OperationStep(0, update.commands[0], OperationStepStatus.Failed),
                        OperationStep(1, update.commands[1], OperationStepStatus.Skipped),
                    ),
            )

        assertEquals(emptyList(), succeededWithPendingDefaultSteps.resumableCommands())
        assertNull(succeededWithPendingDefaultSteps.resumeTransaction())
        assertEquals(emptyList(), succeededUpdateWithPendingSteps.resumableCommands())
        assertNull(succeededUpdateWithPendingSteps.resumeTransaction())
        assertEquals(emptyList(), succeededWithFailedStep.resumableCommands())
        assertNull(succeededWithFailedStep.resumeTransaction())
    }

    @Test
    fun resumesMixedStateUpdateActivationPreservingCompletedInstalls() {
        val update =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("java", "21-tem", requiresInstall = true),
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                ),
            )
        val partialInstallFailure =
            OperationJournalEntry(
                id = 23,
                transaction = update,
                startedAtEpochMillis = 2_000,
                completedAtEpochMillis = 2_100,
                status = OperationStatus.Failed,
                steps =
                    listOf(
                        OperationStep(0, update.commands[0], OperationStepStatus.Succeeded, completedAtEpochMillis = 2_050),
                        OperationStep(1, update.commands[1], OperationStepStatus.Failed, completedAtEpochMillis = 2_100),
                        OperationStep(2, update.commands[2], OperationStepStatus.Skipped),
                        OperationStep(3, update.commands[3], OperationStepStatus.Pending),
                    ),
            )

        assertEquals(
            listOf(update.commands[1], update.commands[2], update.commands[3]),
            partialInstallFailure.resumableCommands(),
        )
        assertEquals(
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("java", "21-tem", requiresInstall = false),
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                ),
            ),
            partialInstallFailure.resumeTransaction(),
        )

        val partialDefaultInterruption =
            OperationJournalEntry(
                id = 24,
                transaction = update,
                startedAtEpochMillis = 3_000,
                completedAtEpochMillis = 3_150,
                status = OperationStatus.Interrupted,
                steps =
                    listOf(
                        OperationStep(0, update.commands[0], OperationStepStatus.Succeeded, completedAtEpochMillis = 3_050),
                        OperationStep(1, update.commands[1], OperationStepStatus.Succeeded, completedAtEpochMillis = 3_100),
                        OperationStep(2, update.commands[2], OperationStepStatus.Succeeded, completedAtEpochMillis = 3_120),
                        OperationStep(3, update.commands[3], OperationStepStatus.Interrupted, completedAtEpochMillis = 3_150),
                    ),
            )

        assertEquals(listOf(update.commands[3]), partialDefaultInterruption.resumableCommands())
        assertEquals(
            SdkmanTransaction.UpdateActivation(
                listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = false)),
            ),
            partialDefaultInterruption.resumeTransaction(),
        )
    }

    @Test
    fun withCommandsRejectsReorderedUpdateActivationInstallsAndPreservesExactCommandSequence() {
        val installJava = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem")
        val installGradle = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14")
        val setDefaultJava = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem")
        val setDefaultGradle = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "gradle", "8.14")
        val setDefaultKotlin = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.2")
        val uninstallJava = PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "17-tem")
        val uninstallJavaOld = PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "java", "11-tem")
        val updateMetadata = PlannedSdkmanCommand(SdkmanCommandAction.UpdateMetadata)
        val selfUpdate = PlannedSdkmanCommand(SdkmanCommandAction.SelfUpdate)

        val update =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("java", "21-tem", requiresInstall = true),
                    UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                ),
            )

        // Reordered installs relative to SetDefault order must be rejected instead of silently mutating order.
        assertNull(update.withCommands(listOf(installGradle, installJava, setDefaultJava, setDefaultGradle)))
        assertNull(
            update.withCommands(
                listOf(installGradle, installJava, setDefaultKotlin, setDefaultJava, setDefaultGradle),
            ),
        )

        val acceptedCases: List<Pair<SdkmanTransaction, List<PlannedSdkmanCommand>>> =
            listOf(
                SdkmanTransaction.Install("java", "21-tem") to listOf(installGradle),
                SdkmanTransaction.BatchInstall(listOf(InstallTarget("java", "21-tem"))) to
                    listOf(installGradle, installJava),
                SdkmanTransaction.SnapshotRestore(listOf(installJava, setDefaultJava)) to
                    listOf(installGradle, installJava, setDefaultJava, setDefaultGradle),
                SdkmanTransaction.ToolchainActivation("Team", listOf(installJava, setDefaultJava)) to
                    listOf(installGradle, setDefaultJava),
                update to listOf(installJava, installGradle, setDefaultJava, setDefaultGradle),
                update to listOf(installJava, setDefaultKotlin, setDefaultJava, setDefaultGradle),
                update to listOf(setDefaultJava, setDefaultGradle),
                update to listOf(installJava),
                update to listOf(installGradle, installJava),
                SdkmanTransaction.Uninstall("java", "17-tem") to listOf(uninstallJava),
                SdkmanTransaction.BatchUninstall(listOf(UninstallTarget("java", "17-tem"))) to
                    listOf(uninstallJava, uninstallJavaOld),
                SdkmanTransaction.SetDefault("java", "21-tem") to listOf(setDefaultGradle),
                SdkmanTransaction.CleanLocalOnly("java", listOf("17-tem")) to listOf(uninstallJava, uninstallJavaOld),
                SdkmanTransaction.RefreshMetadata to listOf(updateMetadata),
                SdkmanTransaction.SelfUpdate to listOf(selfUpdate),
            )

        for ((transaction, commands) in acceptedCases) {
            val rebuilt = transaction.withCommands(commands)
            assertEquals(
                commands,
                rebuilt?.commands,
                "Expected withCommands to preserve exact command sequence for ${transaction::class.simpleName}",
            )
        }
    }

    @Test
    fun journalExportResultEnforcesNonBlankPathAndNonNegativeCount() {
        val emptyExport = JournalExportResult("/tmp/journal.csv", 0)
        assertEquals("/tmp/journal.csv", emptyExport.path)
        assertEquals(0, emptyExport.exportedEntries)

        val populatedExport = JournalExportResult("/tmp/journal.csv", 5)
        assertEquals(5, populatedExport.exportedEntries)

        assertFailsWith<IllegalArgumentException> { JournalExportResult("", 0) }
        assertFailsWith<IllegalArgumentException> { JournalExportResult("  \t\n ", 1) }
        assertFailsWith<IllegalArgumentException> { JournalExportResult("/tmp/journal.csv", -1) }
    }
}
