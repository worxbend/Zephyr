package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.SdkmanPostconditionVerifier
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.domain.resumeTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class OperationRecoveryTest {
    @Test
    fun reviewPreservesFailedStepAndEntryWhenUnsatisfiedOrIndeterminate() =
        runTest {
            val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
            val failedEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 150L,
                    status = OperationStatus.Failed,
                    outcome = "Archive checksum verification failed.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = transaction.commands.single(),
                                status = OperationStepStatus.Failed,
                                outcome = "Archive checksum verification failed.",
                                completedAtEpochMillis = 150L,
                            ),
                        ),
                )

            listOf(CommandSatisfaction.Unsatisfied, CommandSatisfaction.Indeterminate).forEach { satisfaction ->
                val recovery =
                    OperationRecovery(
                        verifier = StubOperationRepository(satisfaction = mapOf(transaction.commands.single() to satisfaction)),
                        clock = { 500L },
                    )
                val reviewed = recovery.reconcileForReview(failedEntry)
                assertEquals(failedEntry, reviewed)
                assertEquals(transaction, reviewed.resumeTransaction())
            }
        }

    @Test
    fun reviewPreservesFailedUnverifiableActionsWithoutDowngradingToIndeterminate() =
        runTest {
            listOf(SdkmanTransaction.RefreshMetadata, SdkmanTransaction.SelfUpdate).forEachIndexed { offset, transaction ->
                val failedEntry =
                    OperationJournalEntry(
                        id = offset + 1L,
                        transaction = transaction,
                        startedAtEpochMillis = 100L,
                        completedAtEpochMillis = 140L,
                        status = OperationStatus.Failed,
                        outcome = "Original failure reason",
                        steps =
                            listOf(
                                OperationStep(
                                    index = 0,
                                    command = transaction.commands.single(),
                                    status = OperationStepStatus.Failed,
                                    outcome = "Original failure reason",
                                    completedAtEpochMillis = 140L,
                                ),
                            ),
                    )
                val repository = StubOperationRepository(satisfactionReader = { CommandSatisfaction.Satisfied })
                val recovery = OperationRecovery(verifier = repository, clock = { 900L })

                val reviewed = recovery.reconcileForReview(failedEntry)
                assertEquals(failedEntry, reviewed)
                assertEquals(0, repository.commandSatisfactionCalls)
                assertEquals(transaction, reviewed.resumeTransaction())
            }
        }

    @Test
    fun reviewEvaluatesSkippedStepsAndTransitionsExternallySatisfiedStepsToSucceeded() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            val installCommand = transaction.commands[0]
            val defaultCommand = transaction.commands[1]
            val failedWithSkipped =
                OperationJournalEntry(
                    id = 2L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 130L,
                    status = OperationStatus.Failed,
                    outcome = "0 of 2 stable update steps succeeded.",
                    steps =
                        listOf(
                            OperationStep(0, installCommand, OperationStepStatus.Failed, "Download failed.", 120L),
                            OperationStep(
                                1,
                                defaultCommand,
                                OperationStepStatus.Skipped,
                                "Skipped because the required install did not succeed.",
                                125L,
                            ),
                        ),
                )

            val allSatisfied =
                OperationRecovery(
                    verifier =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    installCommand to CommandSatisfaction.Satisfied,
                                    defaultCommand to CommandSatisfaction.Satisfied,
                                ),
                        ),
                    clock = { 300L },
                ).reconcileForReview(failedWithSkipped)

            assertEquals(OperationStatus.Succeeded, allSatisfied.status)
            assertEquals(listOf(OperationStepStatus.Succeeded, OperationStepStatus.Succeeded), allSatisfied.steps.map { it.status })
            assertNull(allSatisfied.resumeTransaction())

            val onlyInstallSatisfied =
                OperationRecovery(
                    verifier =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    installCommand to CommandSatisfaction.Satisfied,
                                    defaultCommand to CommandSatisfaction.Unsatisfied,
                                ),
                        ),
                    clock = { 300L },
                ).reconcileForReview(failedWithSkipped)

            assertEquals(OperationStatus.Failed, onlyInstallSatisfied.status)
            assertEquals(listOf(OperationStepStatus.Succeeded, OperationStepStatus.Skipped), onlyInstallSatisfied.steps.map { it.status })
            assertEquals(
                "Skipped because the required install did not succeed.",
                onlyInstallSatisfied.steps[1].outcome,
            )
            assertEquals(125L, onlyInstallSatisfied.steps[1].completedAtEpochMillis)
            assertEquals(
                SdkmanTransaction.UpdateActivation(listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = false))),
                onlyInstallSatisfied.resumeTransaction(),
            )
        }

    @Test
    fun reconciliationPreservesAndDerivesIndeterminateStatusWhenNoStepsAreInterrupted() =
        runTest {
            val transaction = SdkmanTransaction.Install("kotlin", "2.2.0")
            val command = transaction.commands.single()
            val indeterminateEntry =
                OperationJournalEntry(
                    id = 3L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 180L,
                    status = OperationStatus.Indeterminate,
                    outcome = "Install timed out.",
                    steps =
                        listOf(
                            OperationStep(0, command, OperationStepStatus.Indeterminate, "Install timed out.", 180L),
                        ),
                )
            val recovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Indeterminate)),
                    clock = { 400L },
                )

            val reviewed = recovery.reconcileForReview(indeterminateEntry)
            assertEquals(OperationStatus.Indeterminate, reviewed.status)
            assertEquals(OperationStepStatus.Indeterminate, reviewed.steps.single().status)
            assertEquals("Install timed out.", reviewed.outcome)
            assertEquals(180L, reviewed.completedAtEpochMillis)

            val crashedEntry =
                OperationJournalEntry(
                    id = 4L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )
            val reconciledCrash = recovery.reconcileAfterRestart(crashedEntry)
            assertEquals(OperationStatus.Indeterminate, reconciledCrash.status)
            assertEquals(OperationStepStatus.Indeterminate, reconciledCrash.steps.single().status)
            assertEquals(400L, reconciledCrash.completedAtEpochMillis)
        }

    @Test
    fun restartStampsCompletedAtAndLeavesFailedAndSkippedStepsUntouched() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(
                        UpdateActivationTarget("java", "21.0.5-tem", requiresInstall = true),
                        UpdateActivationTarget("gradle", "8.14", requiresInstall = false),
                    ),
                )
            val installJava = transaction.commands[0]
            val defaultJava = transaction.commands[1]
            val defaultGradle = transaction.commands[2]
            val crashed =
                OperationJournalEntry(
                    id = 5L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps =
                        listOf(
                            OperationStep(0, installJava, OperationStepStatus.Failed, "Download failed", 110L),
                            OperationStep(1, defaultJava, OperationStepStatus.Skipped, "Skipped", 115L),
                            OperationStep(2, defaultGradle, OperationStepStatus.Running),
                        ),
                )
            val repository =
                StubOperationRepository(
                    satisfaction = mapOf(defaultGradle to CommandSatisfaction.Unsatisfied),
                )
            val recovery = OperationRecovery(verifier = repository, clock = { 250L })

            val reconciled = recovery.reconcileAfterRestart(crashed)
            assertEquals(1, repository.commandSatisfactionCalls)
            assertEquals(OperationStatus.Interrupted, reconciled.status)
            assertEquals(250L, reconciled.completedAtEpochMillis)
            assertEquals(
                listOf(OperationStepStatus.Failed, OperationStepStatus.Skipped, OperationStepStatus.Interrupted),
                reconciled.steps.map { it.status },
            )
            assertEquals("Download failed", reconciled.steps[0].outcome)
            assertEquals("Skipped", reconciled.steps[1].outcome)
        }

    @Test
    fun commandSatisfactionExceptionFallsBackToIndeterminateWithoutWipingFailedStep() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val command = transaction.commands.single()
            val repository =
                StubOperationRepository(
                    satisfactionReader = { error("filesystem unavailable") },
                )
            val recovery = OperationRecovery(verifier = repository, clock = { 320L })

            val running =
                OperationJournalEntry(
                    id = 6L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )
            val reconciledRunning = recovery.reconcileAfterRestart(running)
            assertEquals(OperationStatus.Indeterminate, reconciledRunning.status)
            assertEquals(OperationStepStatus.Indeterminate, reconciledRunning.steps.single().status)
            assertEquals(320L, reconciledRunning.completedAtEpochMillis)

            val failed =
                OperationJournalEntry(
                    id = 7L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Failed,
                    outcome = "Original install error.",
                    steps =
                        listOf(
                            OperationStep(0, command, OperationStepStatus.Failed, "Original install error.", 120L),
                        ),
                )
            val reconciledFailed = recovery.reconcileForReview(failed)
            assertEquals(failed, reconciledFailed)
        }

    @Test
    fun reconciliationPreservesPendingAndInterruptedNonVerifiableStepsAsResumable() =
        runTest {
            listOf(SdkmanTransaction.RefreshMetadata, SdkmanTransaction.SelfUpdate).forEachIndexed { idx, transaction ->
                listOf(OperationStepStatus.Pending, OperationStepStatus.Interrupted).forEach { stepStatus ->
                    var verifierCalls = 0
                    val verifier =
                        object : SdkmanPostconditionVerifier {
                            override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction {
                                verifierCalls += 1
                                return CommandSatisfaction.Satisfied
                            }
                        }
                    val entry =
                        OperationJournalEntry(
                            id = idx * 10L + stepStatus.ordinal + 1L,
                            transaction = transaction,
                            startedAtEpochMillis = 200L,
                            completedAtEpochMillis = 210L,
                            status = OperationStatus.Interrupted,
                            outcome = "Interrupted before dispatch.",
                            steps =
                                listOf(
                                    OperationStep(
                                        index = 0,
                                        command = transaction.commands.single(),
                                        status = stepStatus,
                                        outcome = if (stepStatus == OperationStepStatus.Interrupted) "Interrupted" else null,
                                    ),
                                ),
                        )
                    val recovery = OperationRecovery(verifier = verifier, clock = { 500L })

                    val reviewed = recovery.reconcileForReview(entry)
                    assertEquals(0, verifierCalls)
                    assertEquals(OperationStatus.Interrupted, reviewed.status)
                    assertEquals(stepStatus, reviewed.steps.single().status)
                    assertEquals(transaction, reviewed.resumeTransaction())

                    val restarted = recovery.reconcileAfterRestart(entry)
                    assertEquals(0, verifierCalls)
                    assertEquals(OperationStatus.Interrupted, restarted.status)
                    assertEquals(stepStatus, restarted.steps.single().status)
                    assertEquals(transaction, restarted.resumeTransaction())
                }
            }
        }

    @Test
    fun reconciliationPreservesPendingAndInterruptedVerifiableStepsOnIndeterminateWhileAllowingSatisfied() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            val installCommand = transaction.commands[0]
            val defaultCommand = transaction.commands[1]
            val entry =
                OperationJournalEntry(
                    id = 20L,
                    transaction = transaction,
                    startedAtEpochMillis = 200L,
                    completedAtEpochMillis = 210L,
                    status = OperationStatus.Interrupted,
                    steps =
                        listOf(
                            OperationStep(0, installCommand, OperationStepStatus.Interrupted, "Stopped before install."),
                            OperationStep(1, defaultCommand, OperationStepStatus.Pending),
                        ),
                )

            val indeterminateRecovery =
                OperationRecovery(
                    verifier =
                        object : SdkmanPostconditionVerifier {
                            override suspend fun commandSatisfaction(command: PlannedSdkmanCommand) = CommandSatisfaction.Indeterminate
                        },
                    clock = { 400L },
                )
            val reviewedIndeterminate = indeterminateRecovery.reconcileForReview(entry)
            assertEquals(OperationStatus.Interrupted, reviewedIndeterminate.status)
            assertEquals(
                listOf(OperationStepStatus.Interrupted, OperationStepStatus.Pending),
                reviewedIndeterminate.steps.map { it.status },
            )
            assertEquals("Stopped before install.", reviewedIndeterminate.steps[0].outcome)
            assertEquals(transaction, reviewedIndeterminate.resumeTransaction())

            val satisfiedRecovery =
                OperationRecovery(
                    verifier =
                        object : SdkmanPostconditionVerifier {
                            override suspend fun commandSatisfaction(command: PlannedSdkmanCommand) =
                                if (command == installCommand) CommandSatisfaction.Satisfied else CommandSatisfaction.Indeterminate
                        },
                    clock = { 400L },
                )
            val reviewedPartial = satisfiedRecovery.reconcileForReview(entry)
            assertEquals(OperationStatus.Interrupted, reviewedPartial.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Pending),
                reviewedPartial.steps.map { it.status },
            )
            assertEquals(400L, reviewedPartial.steps[0].completedAtEpochMillis)
            assertEquals(
                SdkmanTransaction.UpdateActivation(listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = false))),
                reviewedPartial.resumeTransaction(),
            )
        }

    @Test
    fun reconciliationClampsCompletedAtWhenWallClockStepsBackward() =
        runTest {
            val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
            val command = transaction.commands.single()
            val runningEntry =
                OperationJournalEntry(
                    id = 30L,
                    transaction = transaction,
                    startedAtEpochMillis = 1_000L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )
            val satisfiedRecovery =
                OperationRecovery(
                    verifier =
                        object : SdkmanPostconditionVerifier {
                            override suspend fun commandSatisfaction(command: PlannedSdkmanCommand) = CommandSatisfaction.Satisfied
                        },
                    clock = { 500L },
                )
            val reconciledSatisfied = satisfiedRecovery.reconcileAfterRestart(runningEntry)
            assertEquals(OperationStatus.Succeeded, reconciledSatisfied.status)
            assertEquals(1_000L, reconciledSatisfied.completedAtEpochMillis)
            assertEquals(1_000L, reconciledSatisfied.steps.single().completedAtEpochMillis)

            val unsatisfiedRecovery =
                OperationRecovery(
                    verifier =
                        object : SdkmanPostconditionVerifier {
                            override suspend fun commandSatisfaction(command: PlannedSdkmanCommand) = CommandSatisfaction.Unsatisfied
                        },
                    clock = { 500L },
                )
            val reconciledInterrupted = unsatisfiedRecovery.reconcileAfterRestart(runningEntry)
            assertEquals(OperationStatus.Interrupted, reconciledInterrupted.status)
            assertEquals(1_000L, reconciledInterrupted.completedAtEpochMillis)
        }

    @Test
    fun reconciliationShortCircuitsRunningAndIndeterminateUnverifiableStepsWithoutCallingVerifier() =
        runTest {
            listOf(SdkmanTransaction.RefreshMetadata, SdkmanTransaction.SelfUpdate).forEachIndexed { idx, transaction ->
                var verifierCalls = 0
                val verifier =
                    object : SdkmanPostconditionVerifier {
                        override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction {
                            verifierCalls += 1
                            return CommandSatisfaction.Satisfied
                        }
                    }
                val recovery = OperationRecovery(verifier = verifier, clock = { 500L })

                val runningEntry =
                    OperationJournalEntry(
                        id = 100L + idx * 2,
                        transaction = transaction,
                        startedAtEpochMillis = 200L,
                        completedAtEpochMillis = null,
                        status = OperationStatus.Running,
                        steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Running)),
                    )
                val restartedRunning = recovery.reconcileAfterRestart(runningEntry)
                assertEquals(0, verifierCalls)
                assertEquals(OperationStatus.Indeterminate, restartedRunning.status)
                assertEquals(OperationStepStatus.Indeterminate, restartedRunning.steps.single().status)
                assertEquals("Current SDKMAN state could not verify this step.", restartedRunning.steps.single().outcome)

                val reviewedRunning = recovery.reconcileForReview(runningEntry)
                assertEquals(0, verifierCalls)
                assertEquals(OperationStatus.Indeterminate, reviewedRunning.status)
                assertEquals(OperationStepStatus.Indeterminate, reviewedRunning.steps.single().status)

                val indeterminateEntry =
                    OperationJournalEntry(
                        id = 101L + idx * 2,
                        transaction = transaction,
                        startedAtEpochMillis = 200L,
                        completedAtEpochMillis = 260L,
                        status = OperationStatus.Indeterminate,
                        outcome = "Metadata check timed out.",
                        steps =
                            listOf(
                                OperationStep(
                                    index = 0,
                                    command = transaction.commands.single(),
                                    status = OperationStepStatus.Indeterminate,
                                    outcome = "Metadata check timed out.",
                                    completedAtEpochMillis = 260L,
                                ),
                            ),
                    )
                val restartedIndeterminate = recovery.reconcileAfterRestart(indeterminateEntry)
                assertEquals(0, verifierCalls)
                assertEquals(indeterminateEntry, restartedIndeterminate)

                val reviewedIndeterminate = recovery.reconcileForReview(indeterminateEntry)
                assertEquals(0, verifierCalls)
                assertEquals(indeterminateEntry, reviewedIndeterminate)
            }
        }

    @Test
    fun indeterminateStepTakesPrecedenceOverPendingAndInterruptedSteps() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            val installCommand = transaction.commands[0]
            val defaultCommand = transaction.commands[1]
            val crashedEntry =
                OperationJournalEntry(
                    id = 200L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps =
                        listOf(
                            OperationStep(0, installCommand, OperationStepStatus.Running),
                            OperationStep(1, defaultCommand, OperationStepStatus.Pending),
                        ),
                )
            val recovery =
                OperationRecovery(
                    verifier =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    installCommand to CommandSatisfaction.Indeterminate,
                                    defaultCommand to CommandSatisfaction.Unsatisfied,
                                ),
                        ),
                    clock = { 300L },
                )

            val reconciled = recovery.reconcileAfterRestart(crashedEntry)
            assertEquals(OperationStatus.Indeterminate, reconciled.status)
            assertEquals(
                listOf(OperationStepStatus.Indeterminate, OperationStepStatus.Pending),
                reconciled.steps.map { it.status },
            )
            assertNull(reconciled.steps[1].outcome)
            assertNull(reconciled.steps[1].completedAtEpochMillis)

            val mixedEntry =
                OperationJournalEntry(
                    id = 201L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 250L,
                    status = OperationStatus.Indeterminate,
                    outcome = "Install could not be verified.",
                    steps =
                        listOf(
                            OperationStep(0, installCommand, OperationStepStatus.Indeterminate, "Install could not be verified.", 250L),
                            OperationStep(1, defaultCommand, OperationStepStatus.Interrupted, "Stopped before default.", 250L),
                        ),
                )
            val reviewedMixed = recovery.reconcileForReview(mixedEntry)
            assertEquals(mixedEntry, reviewedMixed)
        }

    @Test
    fun unsatisfiedReconciliationPreservesExistingInterruptedAndPendingStepDiagnostics() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            val installCommand = transaction.commands[0]
            val defaultCommand = transaction.commands[1]
            val interruptedEntry =
                OperationJournalEntry(
                    id = 210L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 210L,
                    status = OperationStatus.Interrupted,
                    outcome = "Task execution stopped: network timeout.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = installCommand,
                                status = OperationStepStatus.Interrupted,
                                outcome = "Task execution stopped: network timeout.",
                                completedAtEpochMillis = 210L,
                            ),
                            OperationStep(
                                index = 1,
                                command = defaultCommand,
                                status = OperationStepStatus.Pending,
                                outcome = null,
                                completedAtEpochMillis = null,
                            ),
                        ),
                )
            val recovery =
                OperationRecovery(
                    verifier =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    installCommand to CommandSatisfaction.Unsatisfied,
                                    defaultCommand to CommandSatisfaction.Unsatisfied,
                                ),
                        ),
                    clock = { 500L },
                )

            val reviewed = recovery.reconcileForReview(interruptedEntry)
            assertEquals(interruptedEntry, reviewed)

            // An Interrupted step missing an outcome receives the unsatisfied fallback and clears its timestamp.
            val missingOutcomeEntry =
                interruptedEntry.copy(
                    id = 211L,
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = installCommand,
                                status = OperationStepStatus.Interrupted,
                                outcome = null,
                                completedAtEpochMillis = 210L,
                            ),
                            OperationStep(
                                index = 1,
                                command = defaultCommand,
                                status = OperationStepStatus.Pending,
                                outcome = null,
                                completedAtEpochMillis = null,
                            ),
                        ),
                )
            val reviewedMissingOutcome = recovery.reconcileForReview(missingOutcomeEntry)
            assertEquals(OperationStatus.Interrupted, reviewedMissingOutcome.status)
            assertEquals(
                "Current SDKMAN state does not satisfy this step.",
                reviewedMissingOutcome.steps[0].outcome,
            )
            assertNull(reviewedMissingOutcome.steps[0].completedAtEpochMillis)
            assertNull(reviewedMissingOutcome.steps[1].outcome)
            assertNull(reviewedMissingOutcome.steps[1].completedAtEpochMillis)
            assertEquals(
                "Task execution was interrupted. Review the remaining steps before resuming.",
                reviewedMissingOutcome.outcome,
            )
        }

    @Test
    fun timestampLessNonRunningEntryWithOrphanedRunningStepStampsCompletedAtDuringReconciliation() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val command = transaction.commands.single()
            val orphanedEntry =
                OperationJournalEntry(
                    id = 300L,
                    transaction = transaction,
                    startedAtEpochMillis = 1_000L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted with orphaned step.",
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )

            val unsatisfiedRecovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Unsatisfied)),
                    clock = { 1_500L },
                )
            val reconciledInterrupted = unsatisfiedRecovery.reconcileAfterRestart(orphanedEntry)
            assertEquals(OperationStatus.Interrupted, reconciledInterrupted.status)
            assertEquals(OperationStepStatus.Interrupted, reconciledInterrupted.steps.single().status)
            assertEquals(1_500L, reconciledInterrupted.completedAtEpochMillis)
            assertNull(reconciledInterrupted.steps.single().completedAtEpochMillis)

            val backwardClockRecovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Indeterminate)),
                    clock = { 500L },
                )
            val reconciledIndeterminate = backwardClockRecovery.reconcileAfterRestart(orphanedEntry)
            assertEquals(OperationStatus.Indeterminate, reconciledIndeterminate.status)
            assertEquals(OperationStepStatus.Indeterminate, reconciledIndeterminate.steps.single().status)
            assertEquals(1_000L, reconciledIndeterminate.completedAtEpochMillis)
        }

    @Test
    fun reviewTransitionsIndeterminateEntryToInterruptedOnUnsatisfiedAndSucceededOnSatisfied() =
        runTest {
            val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
            val command = transaction.commands.single()
            val indeterminateWithoutTimestamp =
                OperationJournalEntry(
                    id = 310L,
                    transaction = transaction,
                    startedAtEpochMillis = 200L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Indeterminate,
                    outcome = "Install outcome could not be verified.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = command,
                                status = OperationStepStatus.Indeterminate,
                                outcome = "Install outcome could not be verified.",
                                completedAtEpochMillis = 250L,
                            ),
                        ),
                )
            assertNull(indeterminateWithoutTimestamp.resumeTransaction())

            val unsatisfiedRecovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Unsatisfied)),
                    clock = { 600L },
                )
            val reviewedUnsatisfied = unsatisfiedRecovery.reconcileForReview(indeterminateWithoutTimestamp)
            assertEquals(OperationStatus.Interrupted, reviewedUnsatisfied.status)
            assertNull(reviewedUnsatisfied.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Interrupted, reviewedUnsatisfied.steps.single().status)
            assertNull(reviewedUnsatisfied.steps.single().completedAtEpochMillis)
            assertEquals("Current SDKMAN state does not satisfy this step.", reviewedUnsatisfied.steps.single().outcome)
            assertEquals(transaction, reviewedUnsatisfied.resumeTransaction())

            val satisfiedRecovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Satisfied)),
                    clock = { 600L },
                )
            val reviewedSatisfied = satisfiedRecovery.reconcileForReview(indeterminateWithoutTimestamp)
            assertEquals(OperationStatus.Succeeded, reviewedSatisfied.status)
            assertEquals(600L, reviewedSatisfied.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Succeeded, reviewedSatisfied.steps.single().status)
            assertEquals(250L, reviewedSatisfied.steps.single().completedAtEpochMillis)
            assertNull(reviewedSatisfied.resumeTransaction())
        }

    @Test
    fun throwingClockFallsBackToStartTimeAndPropagatesCancellation() =
        runTest {
            val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
            val command = transaction.commands.single()
            val runningEntry =
                OperationJournalEntry(
                    id = 320L,
                    transaction = transaction,
                    startedAtEpochMillis = 1_250L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )

            val satisfiedRestart =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Satisfied)),
                    clock = { throw IllegalStateException("clock unavailable") },
                ).reconcileAfterRestart(runningEntry)
            assertEquals(OperationStatus.Succeeded, satisfiedRestart.status)
            assertEquals(1_250L, satisfiedRestart.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Succeeded, satisfiedRestart.steps.single().status)
            assertEquals(1_250L, satisfiedRestart.steps.single().completedAtEpochMillis)

            val unsatisfiedRestart =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Unsatisfied)),
                    clock = { throw IllegalStateException("clock unavailable") },
                ).reconcileAfterRestart(runningEntry)
            assertEquals(OperationStatus.Interrupted, unsatisfiedRestart.status)
            assertEquals(1_250L, unsatisfiedRestart.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Interrupted, unsatisfiedRestart.steps.single().status)

            val interruptedEntry =
                OperationJournalEntry(
                    id = 321L,
                    transaction = transaction,
                    startedAtEpochMillis = 2_400L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Interrupted, "Interrupted.", null)),
                )
            val reviewedSatisfied =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Satisfied)),
                    clock = { throw IllegalStateException("clock fault") },
                ).reconcileForReview(interruptedEntry)
            assertEquals(OperationStatus.Succeeded, reviewedSatisfied.status)
            assertEquals(2_400L, reviewedSatisfied.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Succeeded, reviewedSatisfied.steps.single().status)
            assertEquals(2_400L, reviewedSatisfied.steps.single().completedAtEpochMillis)

            val cancelledRecovery =
                OperationRecovery(
                    verifier = StubOperationRepository(satisfaction = mapOf(command to CommandSatisfaction.Satisfied)),
                    clock = { throw CancellationException("cancelled during clock read") },
                )
            assertFailsWith<CancellationException> { cancelledRecovery.reconcileAfterRestart(runningEntry) }
            assertFailsWith<CancellationException> { cancelledRecovery.reconcileForReview(interruptedEntry) }
        }
}
