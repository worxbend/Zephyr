package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.SdkmanRepository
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
    private val repository: SdkmanRepository,
    private val clock: () -> Long,
) {
    suspend fun reconcileAfterRestart(entry: OperationJournalEntry): OperationJournalEntry = reconcile(entry, ReconciliationMode.Restart)

    suspend fun reconcileForReview(entry: OperationJournalEntry): OperationJournalEntry = reconcile(entry, ReconciliationMode.Review)

    private suspend fun reconcile(
        entry: OperationJournalEntry,
        mode: ReconciliationMode,
    ): OperationJournalEntry {
        val steps = entry.steps.map { step -> reconcileStep(step, mode) }
        return summarizeReconciliation(entry, steps, mode)
    }

    private suspend fun reconcileStep(
        step: OperationStep,
        mode: ReconciliationMode,
    ): OperationStep {
        val preserveUnchecked =
            step.status == OperationStepStatus.Succeeded ||
                (
                    mode == ReconciliationMode.Restart &&
                        (step.status == OperationStepStatus.Failed || step.status == OperationStepStatus.Skipped)
                ) ||
                (step.status == OperationStepStatus.Failed && !step.command.action.isPostconditionVerifiable())
        if (preserveUnchecked) return step

        return when (safeCommandSatisfaction(step.command)) {
            CommandSatisfaction.Satisfied -> {
                step.copy(
                    status = OperationStepStatus.Succeeded,
                    outcome = "Verified from current SDKMAN state.",
                    completedAtEpochMillis = step.completedAtEpochMillis ?: clock(),
                )
            }

            CommandSatisfaction.Unsatisfied -> {
                when (step.status) {
                    OperationStepStatus.Failed,
                    OperationStepStatus.Skipped,
                    -> {
                        step
                    }

                    OperationStepStatus.Pending -> {
                        step.copy(
                            status = OperationStepStatus.Pending,
                            outcome = "Current SDKMAN state does not satisfy this step.",
                            completedAtEpochMillis = null,
                        )
                    }

                    OperationStepStatus.Running,
                    OperationStepStatus.Interrupted,
                    OperationStepStatus.Indeterminate,
                    OperationStepStatus.Succeeded,
                    -> {
                        step.copy(
                            status = OperationStepStatus.Interrupted,
                            outcome = "Current SDKMAN state does not satisfy this step.",
                            completedAtEpochMillis = null,
                        )
                    }
                }
            }

            CommandSatisfaction.Indeterminate -> {
                when (step.status) {
                    OperationStepStatus.Failed,
                    OperationStepStatus.Skipped,
                    -> {
                        step
                    }

                    OperationStepStatus.Indeterminate -> {
                        step.copy(
                            status = OperationStepStatus.Indeterminate,
                            outcome = step.outcome ?: "Current SDKMAN state could not verify this step.",
                        )
                    }

                    OperationStepStatus.Pending,
                    OperationStepStatus.Running,
                    OperationStepStatus.Interrupted,
                    OperationStepStatus.Succeeded,
                    -> {
                        step.copy(
                            status = OperationStepStatus.Indeterminate,
                            outcome = "Current SDKMAN state could not verify this step.",
                            completedAtEpochMillis = null,
                        )
                    }
                }
            }
        }
    }

    private suspend fun safeCommandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction =
        try {
            repository.commandSatisfaction(command)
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
        val status =
            when {
                steps.all { it.status == OperationStepStatus.Succeeded } -> {
                    OperationStatus.Succeeded
                }

                steps.any {
                    it.status == OperationStepStatus.Interrupted || it.status == OperationStepStatus.Pending
                } -> {
                    OperationStatus.Interrupted
                }

                steps.any { it.status == OperationStepStatus.Indeterminate } -> {
                    OperationStatus.Indeterminate
                }

                steps.any { it.status == OperationStepStatus.Failed || it.status == OperationStepStatus.Skipped } -> {
                    OperationStatus.Failed
                }

                else -> {
                    OperationStatus.Interrupted
                }
            }
        val completedAt =
            if (entry.status == OperationStatus.Running || status == OperationStatus.Succeeded) {
                entry.completedAtEpochMillis ?: clock()
            } else {
                entry.completedAtEpochMillis
            }
        val outcome = reconciliationOutcome(entry, steps, status, mode)
        return entry.copy(
            completedAtEpochMillis = completedAt,
            status = status,
            outcome = outcome,
            steps = steps,
        )
    }

    private fun reconciliationOutcome(
        entry: OperationJournalEntry,
        steps: List<OperationStep>,
        status: OperationStatus,
        mode: ReconciliationMode,
    ): String =
        when (status) {
            OperationStatus.Succeeded -> {
                when {
                    entry.status == OperationStatus.Succeeded && entry.outcome != null -> {
                        entry.outcome
                    }

                    mode == ReconciliationMode.Restart -> {
                        "Every task step was verified after restart."
                    }

                    else -> {
                        "Every task step was verified from current SDKMAN state."
                    }
                }
            }

            OperationStatus.Interrupted -> {
                "Task execution was interrupted. Review the remaining steps before resuming."
            }

            OperationStatus.Indeterminate -> {
                when {
                    entry.status == OperationStatus.Indeterminate && steps == entry.steps && entry.outcome != null -> {
                        entry.outcome
                    }

                    mode == ReconciliationMode.Restart -> {
                        "Task outcome could not be verified after restart."
                    }

                    else -> {
                        "Task outcome could not be verified from current SDKMAN state."
                    }
                }
            }

            OperationStatus.Failed -> {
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
            }

            OperationStatus.Running -> {
                "Task execution was interrupted. Review the remaining steps before resuming."
            }
        }

    private enum class ReconciliationMode {
        Restart,
        Review,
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
