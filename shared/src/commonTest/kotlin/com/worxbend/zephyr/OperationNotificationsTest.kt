package com.worxbend.zephyr

import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.runtime.operationNotification
import com.worxbend.zephyr.settings.OperationNotificationPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class OperationNotificationsTest {
    @Test
    fun longRunningPolicyIgnoresQuickOperations() {
        assertNull(operationNotification(OperationNotificationPolicy.LongRunning, entry(completedAt = 9_999)))
        assertEquals(
            7,
            operationNotification(OperationNotificationPolicy.LongRunning, entry(completedAt = 10_000))?.entryId,
        )
    }

    @Test
    fun notificationNeverIncludesRepositoryOutcomeOrSensitivePaths() {
        val notification =
            operationNotification(
                OperationNotificationPolicy.AllCompletions,
                entry(completedAt = 2, status = OperationStatus.Failed, outcome = "Failed in /home/alex/.sdkman"),
            )

        assertFalse(notification!!.message.contains("/home/alex"))
        assertEquals(
            "1 reviewed step(s) finished with a failure. Open Task Center for details.",
            notification.message,
        )
    }

    @Test
    fun interruptedAndIndeterminateStatusesUseHonestNonFailureCopy() {
        val interrupted =
            operationNotification(
                OperationNotificationPolicy.AllCompletions,
                entry(completedAt = 2, status = OperationStatus.Interrupted, outcome = "Stopped in /home/alex"),
            )!!
        val indeterminate =
            operationNotification(
                OperationNotificationPolicy.AllCompletions,
                entry(completedAt = 2, status = OperationStatus.Indeterminate, outcome = "Timeout in /home/alex"),
            )!!
        val succeeded =
            operationNotification(
                OperationNotificationPolicy.AllCompletions,
                entry(completedAt = 2, status = OperationStatus.Succeeded),
            )!!

        assertEquals("Toolchain operation completed", succeeded.title)
        assertEquals("1 reviewed step(s) completed in Zephyr.", succeeded.message)

        assertEquals("Toolchain operation interrupted", interrupted.title)
        assertFalse(interrupted.message.contains("failure", ignoreCase = true))
        assertFalse(interrupted.message.contains("/home/alex"))

        assertEquals("Toolchain operation needs verification", indeterminate.title)
        assertFalse(indeterminate.message.contains("failure", ignoreCase = true))
        assertFalse(indeterminate.message.contains("/home/alex"))

        assertNull(
            operationNotification(
                OperationNotificationPolicy.AllCompletions,
                entry(completedAt = 2, status = OperationStatus.Running),
            ),
        )
    }

    private fun entry(
        completedAt: Long,
        status: OperationStatus = OperationStatus.Succeeded,
        outcome: String = "Installed",
    ) = OperationJournalEntry(
        id = 7,
        transaction = SdkmanTransaction.Install("java", "21-tem"),
        startedAtEpochMillis = 0,
        completedAtEpochMillis = completedAt,
        status = status,
        outcome = outcome,
    )
}
