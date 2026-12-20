package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus

/** Hydration establishes a baseline; only completions observed afterwards are live events. */
internal class OperationCompletionTracker {
    private var hydrated = false
    private val observedCompletions = mutableSetOf<Long>()

    fun observe(entries: List<OperationJournalEntry>): List<OperationJournalEntry> {
        if (!hydrated) {
            hydrated = true
            observedCompletions.addAll(
                entries
                    .filter { it.status != OperationStatus.Running }
                    .map(OperationJournalEntry::id),
            )
            return emptyList()
        }
        return entries
            .filter { it.status != OperationStatus.Running && it.completedAtEpochMillis != null && observedCompletions.add(it.id) }
            .sortedWith(compareBy(OperationJournalEntry::completedAtEpochMillis, OperationJournalEntry::id))
    }
}
