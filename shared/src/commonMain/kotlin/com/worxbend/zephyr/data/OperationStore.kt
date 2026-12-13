package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.OperationJournalEntry

/**
 * Fail-closed durable store for operation journal entries.
 * A failed load or unreadable ledger poisons the store so caller fallbacks cannot overwrite evidence.
 */
interface OperationStore {
    /** Missing ledger returns empty history; unreadable, corrupt, or unsupported data must throw and poison the store. */
    suspend fun load(): List<OperationJournalEntry>

    /** Revalidate readable storage and return only after an atomic replacement is acknowledged; never overwrite corrupt or poisoned data. */
    suspend fun save(entries: List<OperationJournalEntry>)
}

object NoOpOperationStore : OperationStore {
    override suspend fun load(): List<OperationJournalEntry> = emptyList()

    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
}

expect fun createOperationStore(): OperationStore
