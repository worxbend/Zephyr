package com.worxbend.zephyr

import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.runtime.OperationCompletionTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OperationCompletionTrackerTest {
    private fun entry(
        id: Long,
        completed: Long? = 2L,
    ) = OperationJournalEntry(
        id = id,
        transaction = SdkmanTransaction.Install("gradle", "8.0"),
        startedAtEpochMillis = 1L,
        completedAtEpochMillis = completed,
        status = if (completed == null) OperationStatus.Running else OperationStatus.Succeeded,
    )

    @Test
    fun hydratedHistoryNeverBecomesLiveCompletion() {
        val tracker = OperationCompletionTracker()
        assertTrue(tracker.observe(listOf(entry(1L))).isEmpty())
        assertTrue(tracker.observe(listOf(entry(1L))).isEmpty())
    }

    @Test
    fun aNewCompletionIsDeliveredOnlyOnceEvenIfRunningSnapshotWasConflated() {
        val tracker = OperationCompletionTracker()
        tracker.observe(listOf(entry(1L)))
        val live = entry(2L)
        assertEquals(listOf(live), tracker.observe(listOf(live, entry(1L))))
        assertTrue(tracker.observe(listOf(live, entry(1L))).isEmpty())
    }

    @Test
    fun existingRunningEntryCompletesAfterHydration() {
        val tracker = OperationCompletionTracker()
        tracker.observe(listOf(entry(1L, null)))
        assertEquals(listOf(entry(1L)), tracker.observe(listOf(entry(1L))))
    }

    @Test
    fun disabledPolicyCanConsumeCompletionsWithoutReplayingThemWhenEnabled() {
        val tracker = OperationCompletionTracker()
        tracker.observe(emptyList())
        tracker.observe(listOf(entry(1L))) // Observed while notification policy is off.
        assertTrue(tracker.observe(listOf(entry(1L))).isEmpty())
    }

    @Test
    fun runningEntryWithNonNullCompletedTimestampIsIgnoredUntilTerminal() {
        val runningWithTimestamp =
            OperationJournalEntry(
                id = 1L,
                transaction = SdkmanTransaction.Install("gradle", "8.0"),
                startedAtEpochMillis = 1L,
                completedAtEpochMillis = 5L,
                status = OperationStatus.Running,
            )
        val terminal = entry(1L, completed = 10L)

        // Ignored during hydration so the real terminal completion is still emitted later.
        val hydratedTracker = OperationCompletionTracker()
        assertTrue(hydratedTracker.observe(listOf(runningWithTimestamp)).isEmpty())
        assertEquals(listOf(terminal), hydratedTracker.observe(listOf(terminal)))
        assertTrue(hydratedTracker.observe(listOf(terminal)).isEmpty())

        // Ignored during live observation as well.
        val liveTracker = OperationCompletionTracker()
        assertTrue(liveTracker.observe(emptyList()).isEmpty())
        assertTrue(liveTracker.observe(listOf(runningWithTimestamp)).isEmpty())
        assertEquals(listOf(terminal), liveTracker.observe(listOf(terminal)))
    }
}
