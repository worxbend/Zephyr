package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.SdkmanCommandExecutor
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.TypedSdkmanCommand
import com.worxbend.zephyr.domain.toTypedCommand
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException

internal const val SDKMAN_UPDATED_OUTCOME = "SDKMAN was updated."

/** Executes one durable plan step; never retries a mutation or performs presentation refreshes. */
internal class OperationExecution(
    private val executor: SdkmanCommandExecutor,
) {
    suspend fun execute(
        transaction: SdkmanTransaction,
        command: PlannedSdkmanCommand,
    ): CommandOutcome =
        try {
            when (val typed = command.toTypedCommand()) {
                is TypedSdkmanCommand.Install -> {
                    executor.install(typed.candidate, typed.version)
                }

                is TypedSdkmanCommand.Uninstall -> {
                    if (transaction is SdkmanTransaction.CleanLocalOnly) {
                        // Singleton calls retain each receipt while keeping repository evidence/default/protection checks.
                        executor.cleanLocalOnly(typed.candidate, listOf(typed.version))
                    } else {
                        executor.uninstall(typed.candidate, typed.version)
                    }
                }

                is TypedSdkmanCommand.SetDefault -> {
                    executor.setDefault(typed.candidate, typed.version)
                }

                TypedSdkmanCommand.UpdateMetadata -> {
                    executor.refreshCandidateMetadata()
                }

                TypedSdkmanCommand.SelfUpdate -> {
                    executeSelfUpdate()
                }
            }.normalizeMessage()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Task step ${command.action.name} failed with an unexpected exception.", failure)
            // A thrown adapter error does not prove the external effect did not happen.
            CommandOutcome(
                success = false,
                message = failure.message?.takeIf(String::isNotBlank) ?: INDETERMINATE_OUTCOME_FALLBACK,
                status = CommandOutcomeStatus.Indeterminate,
            )
        }

    private suspend fun executeSelfUpdate(): CommandOutcome =
        when (val result = executor.selfUpdate()) {
            SdkmanSelfUpdateStatus.NotChecked -> {
                CommandOutcome(
                    success = false,
                    message = "SDKMAN update was not checked.",
                    status = CommandOutcomeStatus.Indeterminate,
                )
            }

            SdkmanSelfUpdateStatus.UpToDate -> {
                CommandOutcome(
                    success = true,
                    message =
                        "Verified the native SDKMAN home layout and refreshed candidate metadata with Zephyr's " +
                            "built-in pure-Kotlin core.",
                )
            }

            SdkmanSelfUpdateStatus.Updated -> {
                CommandOutcome(success = true, message = SDKMAN_UPDATED_OUTCOME)
            }

            is SdkmanSelfUpdateStatus.Failed -> {
                val status =
                    if (result.indeterminate) {
                        CommandOutcomeStatus.Indeterminate
                    } else {
                        CommandOutcomeStatus.Failed
                    }
                val fallback =
                    if (result.indeterminate) {
                        "SDKMAN update outcome could not be verified."
                    } else {
                        "unexpected error"
                    }
                CommandOutcome(
                    success = false,
                    message = result.message.takeIf(String::isNotBlank) ?: fallback,
                    status = status,
                )
            }
        }
}

internal fun CommandOutcome.operationStepStatus(): OperationStepStatus =
    when (status) {
        CommandOutcomeStatus.Indeterminate -> OperationStepStatus.Indeterminate

        CommandOutcomeStatus.Failed -> OperationStepStatus.Failed

        CommandOutcomeStatus.Applied,
        CommandOutcomeStatus.AppliedWithWarning,
        CommandOutcomeStatus.AlreadySatisfied,
        -> OperationStepStatus.Succeeded
    }

private fun CommandOutcome.normalizeMessage(): CommandOutcome {
    if (message.isNotBlank()) return this
    val fallback =
        when (status) {
            CommandOutcomeStatus.Indeterminate -> {
                INDETERMINATE_OUTCOME_FALLBACK
            }

            CommandOutcomeStatus.Failed -> {
                FAILED_OUTCOME_FALLBACK
            }

            CommandOutcomeStatus.Applied,
            CommandOutcomeStatus.AppliedWithWarning,
            CommandOutcomeStatus.AlreadySatisfied,
            -> {
                return this
            }
        }
    return copy(message = fallback)
}

private const val INDETERMINATE_OUTCOME_FALLBACK = "Task outcome could not be verified."
private const val FAILED_OUTCOME_FALLBACK = "Task execution failed."
