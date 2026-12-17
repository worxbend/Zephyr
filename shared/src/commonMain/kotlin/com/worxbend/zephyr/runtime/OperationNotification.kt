package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.settings.OperationNotificationPolicy

internal data class OperationNotification(
    val entryId: Long,
    val title: String,
    val message: String,
)

internal fun operationNotification(
    policy: OperationNotificationPolicy,
    entry: OperationJournalEntry,
    longRunningThresholdMillis: Long = 10_000L,
): OperationNotification? {
    val completedAt = entry.completedAtEpochMillis ?: return null
    if (policy == OperationNotificationPolicy.Off) return null
    val duration = (completedAt - entry.startedAtEpochMillis).coerceAtLeast(0)
    if (policy == OperationNotificationPolicy.LongRunning && duration < longRunningThresholdMillis) return null
    val stepCount = entry.transaction.commands.size
    val (title, message) =
        when (entry.status) {
            OperationStatus.Running -> {
                return null
            }

            OperationStatus.Succeeded -> {
                "Toolchain operation completed" to
                    "$stepCount reviewed step(s) completed in Zephyr."
            }

            OperationStatus.Failed -> {
                "Toolchain operation needs attention" to
                    "$stepCount reviewed step(s) finished with a failure. Open Task Center for details."
            }

            OperationStatus.Interrupted -> {
                "Toolchain operation interrupted" to
                    "$stepCount reviewed step(s) stopped before completion. Open Task Center to review or resume."
            }

            OperationStatus.Indeterminate -> {
                "Toolchain operation needs verification" to
                    "$stepCount reviewed step(s) could not be verified automatically. Open Task Center to check status."
            }
        }
    return OperationNotification(
        entryId = entry.id,
        title = title,
        message = message,
    )
}
