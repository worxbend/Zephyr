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

    @Test
    fun timestampLessHistoricalEntriesAreRecordedDuringHydrationAndNeverReplayWhenReconciled() {
        val historicalInterrupted =
            OperationJournalEntry(
                id = 10L,
                transaction = SdkmanTransaction.Install("gradle", "8.0"),
                startedAtEpochMillis = 1L,
                completedAtEpochMillis = null,
                status = OperationStatus.Interrupted,
            )
        val historicalIndeterminate =
            OperationJournalEntry(
                id = 11L,
                transaction = SdkmanTransaction.Install("java", "21.0.5-tem"),
                startedAtEpochMillis = 2L,
                completedAtEpochMillis = null,
                status = OperationStatus.Indeterminate,
            )
        val liveRunning = entry(12L, completed = null)

        val tracker = OperationCompletionTracker()
        assertTrue(tracker.observe(listOf(historicalInterrupted, historicalIndeterminate, liveRunning)).isEmpty())

        // Reconciling the historical timestamp-less entries to Succeeded with timestamps must not emit notifications,
        // while the live Running entry completing afterwards must still emit exactly once.
        val reconciledInterrupted =
            historicalInterrupted.copy(
                status = OperationStatus.Succeeded,
                completedAtEpochMillis = 50L,
            )
        val reconciledIndeterminate =
            historicalIndeterminate.copy(
                status = OperationStatus.Succeeded,
                completedAtEpochMillis = 60L,
            )
        val completedLive = entry(12L, completed = 70L)

        assertEquals(
            listOf(completedLive),
            tracker.observe(listOf(reconciledInterrupted, reconciledIndeterminate, completedLive)),
        )
        assertTrue(tracker.observe(listOf(reconciledInterrupted, reconciledIndeterminate, completedLive)).isEmpty())
    }
}
