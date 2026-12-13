package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException

internal const val SDKMAN_UPDATED_OUTCOME = "SDKMAN was updated."

/** Executes one durable plan step; never retries a mutation or performs presentation refreshes. */
internal class OperationExecution(
    private val repository: SdkmanRepository,
) {
    suspend fun execute(
        transaction: SdkmanTransaction,
        command: PlannedSdkmanCommand,
    ): CommandOutcome =
        try {
            when (command.action) {
                SdkmanCommandAction.Install -> {
                    repository.install(requireNotNull(command.candidate), requireNotNull(command.version))
                }

                SdkmanCommandAction.Uninstall -> {
                    if (transaction is SdkmanTransaction.CleanLocalOnly) {
                        // Singleton calls retain each receipt while keeping repository evidence/default/protection checks.
                        repository.cleanLocalOnly(requireNotNull(command.candidate), listOf(requireNotNull(command.version)))
                    } else {
                        repository.uninstall(requireNotNull(command.candidate), requireNotNull(command.version))
                    }
                }

                SdkmanCommandAction.SetDefault -> {
                    repository.setDefault(requireNotNull(command.candidate), requireNotNull(command.version))
                }

                SdkmanCommandAction.UpdateMetadata -> {
                    repository.refreshCandidateMetadata()
                }

                SdkmanCommandAction.SelfUpdate -> {
                    executeSelfUpdate()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Task step ${command.action.name} failed with an unexpected exception.", failure)
            // A thrown adapter error does not prove the external effect did not happen.
            CommandOutcome(false, failure.message ?: "Task outcome could not be verified.", CommandOutcomeStatus.Indeterminate)
        }

    private suspend fun executeSelfUpdate(): CommandOutcome =
        when (val result = repository.selfUpdate()) {
            SdkmanSelfUpdateStatus.NotChecked -> {
                CommandOutcome(
                    success = false,
                    message = "SDKMAN update was not checked.",
                    status = CommandOutcomeStatus.Indeterminate,
                )
            }

            SdkmanSelfUpdateStatus.UpToDate -> {
                CommandOutcome(success = true, message = "SDKMAN is up to date.")
            }

            SdkmanSelfUpdateStatus.Updated -> {
                CommandOutcome(success = true, message = SDKMAN_UPDATED_OUTCOME)
            }

            is SdkmanSelfUpdateStatus.Failed -> {
                val status =
                    if (isTimeoutFailureMessage(result.message)) {
                        CommandOutcomeStatus.Indeterminate
                    } else {
                        CommandOutcomeStatus.Failed
                    }
                CommandOutcome(success = false, message = result.message, status = status)
            }
        }
}

private fun isTimeoutFailureMessage(message: String): Boolean {
    val normalized = message.lowercase()
    return "timed out" in normalized || "timeout" in normalized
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
