package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.SdkmanPostconditionVerifier
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException

/** Evidence reconciliation only. The coordinator supplies exclusive lifecycle ownership. */
internal class OperationRecovery(
    private val verifier: SdkmanPostconditionVerifier,
    private val clock: () -> Long,
) {
    suspend fun reconcileAfterRestart(entry: OperationJournalEntry): OperationJournalEntry = reconcile(entry, ReconciliationMode.Restart)

    suspend fun reconcileForReview(entry: OperationJournalEntry): OperationJournalEntry = reconcile(entry, ReconciliationMode.Review)

    private suspend fun reconcile(
        entry: OperationJournalEntry,
        mode: ReconciliationMode,
    ): OperationJournalEntry {
        val steps = entry.steps.map { step -> reconcileStep(step, entry.startedAtEpochMillis, mode) }
        return summarizeReconciliation(entry, steps, mode)
    }

    private suspend fun reconcileStep(
        step: OperationStep,
        startedAtEpochMillis: Long,
        mode: ReconciliationMode,
    ): OperationStep {
        if (shouldPreserveUnchecked(step, mode)) return step
        if (!step.command.action.isPostconditionVerifiable()) return reconcileIndeterminateStep(step)

        return when (safeCommandSatisfaction(step.command)) {
            CommandSatisfaction.Satisfied -> {
                step.copy(
                    status = OperationStepStatus.Succeeded,
                    outcome = "Verified from current SDKMAN state.",
                    completedAtEpochMillis = step.completedAtEpochMillis ?: clampedNow(startedAtEpochMillis),
                )
            }

            CommandSatisfaction.Unsatisfied -> {
                reconcileUnsatisfiedStep(step)
            }

            CommandSatisfaction.Indeterminate -> {
                reconcileIndeterminateStep(step)
            }
        }
    }

    private fun shouldPreserveUnchecked(
        step: OperationStep,
        mode: ReconciliationMode,
    ): Boolean =
        when (step.status) {
            OperationStepStatus.Succeeded -> {
                true
            }

            OperationStepStatus.Failed -> {
                mode == ReconciliationMode.Restart || !step.command.action.isPostconditionVerifiable()
            }

            OperationStepStatus.Skipped -> {
                mode == ReconciliationMode.Restart
            }

            OperationStepStatus.Pending,
            OperationStepStatus.Interrupted,
            -> {
                !step.command.action.isPostconditionVerifiable()
            }

            OperationStepStatus.Running,
            OperationStepStatus.Indeterminate,
            -> {
                false
            }
        }

    private fun reconcileUnsatisfiedStep(step: OperationStep): OperationStep =
        when (step.status) {
            OperationStepStatus.Running,
            OperationStepStatus.Indeterminate,
            -> {
                step.copy(
                    status = OperationStepStatus.Interrupted,
                    outcome = UNSATISFIED_STEP_OUTCOME,
                    completedAtEpochMillis = null,
                )
            }

            OperationStepStatus.Interrupted -> {
                if (step.outcome != null) {
                    step
                } else {
                    step.copy(
                        outcome = UNSATISFIED_STEP_OUTCOME,
                        completedAtEpochMillis = null,
                    )
                }
            }

            OperationStepStatus.Pending,
            OperationStepStatus.Succeeded,
            OperationStepStatus.Failed,
            OperationStepStatus.Skipped,
            -> {
                step
            }
        }

    private fun reconcileIndeterminateStep(step: OperationStep): OperationStep =
        when (step.status) {
            OperationStepStatus.Running -> {
                step.copy(
                    status = OperationStepStatus.Indeterminate,
                    outcome = INDETERMINATE_STEP_OUTCOME,
                    completedAtEpochMillis = null,
                )
            }

            OperationStepStatus.Indeterminate -> {
                step.copy(
                    status = OperationStepStatus.Indeterminate,
                    outcome = step.outcome ?: INDETERMINATE_STEP_OUTCOME,
                )
            }

            OperationStepStatus.Pending,
            OperationStepStatus.Succeeded,
            OperationStepStatus.Failed,
            OperationStepStatus.Interrupted,
            OperationStepStatus.Skipped,
            -> {
                step
            }
        }

    private suspend fun safeCommandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction =
        try {
            verifier.commandSatisfaction(command)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to verify SDKMAN postcondition for ${command.action.name}.", failure)
            CommandSatisfaction.Indeterminate
        }

    private fun summarizeReconciliation(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
        mode: ReconciliationMode,
    ): OperationJournalEntry {
        val status = deriveReconciledStatus(steps)
        val hasRunningStep = entry.steps.any { it.status == OperationStepStatus.Running }
        val completedAt =
            if (entry.status == OperationStatus.Running || hasRunningStep || status == ReconciledStatus.Succeeded) {
                entry.completedAtEpochMillis ?: clampedNow(entry.startedAtEpochMillis)
            } else {
                entry.completedAtEpochMillis
            }
        return entry.copy(
            completedAtEpochMillis = completedAt,
            status = status.operationStatus,
            outcome = reconciliationOutcome(entry, steps, status, mode),
            steps = steps,
        )
    }

    private fun deriveReconciledStatus(steps: List<OperationStep>): ReconciledStatus =
        when {
            steps.all { it.status == OperationStepStatus.Succeeded } -> ReconciledStatus.Succeeded

            steps.any { it.status == OperationStepStatus.Indeterminate } -> ReconciledStatus.Indeterminate

            steps.any {
                it.status == OperationStepStatus.Interrupted || it.status == OperationStepStatus.Pending
            } -> ReconciledStatus.Interrupted

            steps.any { it.status == OperationStepStatus.Failed || it.status == OperationStepStatus.Skipped } -> ReconciledStatus.Failed

            else -> ReconciledStatus.Interrupted
        }

    private fun reconciliationOutcome(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
        status: ReconciledStatus,
        mode: ReconciliationMode,
    ): String =
        when (status) {
            ReconciledStatus.Succeeded -> succeededOutcome(entry, mode)
            ReconciledStatus.Interrupted -> interruptedOutcome(entry, steps)
            ReconciledStatus.Indeterminate -> indeterminateOutcome(entry, steps, mode)
            ReconciledStatus.Failed -> failedOutcome(entry, steps)
        }

    private fun interruptedOutcome(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
    ): String =
        if (entry.status == OperationStatus.Interrupted && steps == entry.steps && entry.outcome != null) {
            entry.outcome
        } else {
            INTERRUPTED_ENTRY_OUTCOME
        }

    private fun succeededOutcome(
        entry: OperationJournalEntry,
        mode: ReconciliationMode,
    ): String =
        when {
            entry.status == OperationStatus.Succeeded && entry.outcome != null -> entry.outcome
            mode == ReconciliationMode.Restart -> "Every task step was verified after restart."
            else -> "Every task step was verified from current SDKMAN state."
        }

    private fun indeterminateOutcome(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
        mode: ReconciliationMode,
    ): String =
        when {
            entry.status == OperationStatus.Indeterminate && steps == entry.steps && entry.outcome != null -> entry.outcome
            mode == ReconciliationMode.Restart -> "Task outcome could not be verified after restart."
            else -> "Task outcome could not be verified from current SDKMAN state."
        }

    private fun failedOutcome(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
    ): String =
        when {
            entry.status == OperationStatus.Failed && steps == entry.steps && entry.outcome != null -> {
                entry.outcome
            }

            steps.size == 1 -> {
                steps.single().outcome ?: "Task execution failed."
            }

            else -> {
                val succeeded = steps.count { it.status == OperationStepStatus.Succeeded }
                "$succeeded of ${steps.size} task steps verified. Review the remaining steps before resuming."
            }
        }

    private fun clampedNow(startedAtEpochMillis: Long): Long =
        try {
            maxOf(clock(), startedAtEpochMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to read clock during task reconciliation; falling back to task start time.", failure)
            startedAtEpochMillis
        }

    private enum class ReconciliationMode {
        Restart,
        Review,
    }

    private enum class ReconciledStatus(
        val operationStatus: OperationStatus,
    ) {
        Succeeded(OperationStatus.Succeeded),
        Interrupted(OperationStatus.Interrupted),
        Indeterminate(OperationStatus.Indeterminate),
        Failed(OperationStatus.Failed),
    }
}

private fun SdkmanCommandAction.isPostconditionVerifiable(): Boolean =
    when (this) {
        SdkmanCommandAction.Install,
        SdkmanCommandAction.Uninstall,
        SdkmanCommandAction.SetDefault,
        -> true

        SdkmanCommandAction.UpdateMetadata,
        SdkmanCommandAction.SelfUpdate,
        -> false
    }

private const val UNSATISFIED_STEP_OUTCOME = "Current SDKMAN state does not satisfy this step."
private const val INDETERMINATE_STEP_OUTCOME = "Current SDKMAN state could not verify this step."
private const val INTERRUPTED_ENTRY_OUTCOME = "Task execution was interrupted. Review the remaining steps before resuming."
