package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.ActivityEvent

/**
 * Fail-closed durable store for activity events.
 * A failed load or unreadable ledger poisons the store so caller fallbacks cannot overwrite evidence.
 */
interface ActivityStore {
    /** Missing ledger returns empty history; unreadable, corrupt, or unsupported data must throw and poison the store. */
    suspend fun load(): List<ActivityEvent>

    /** Revalidate readable storage and return only after an atomic replacement is acknowledged; never overwrite corrupt or poisoned data. */
    suspend fun save(events: List<ActivityEvent>)
}

object NoOpActivityStore : ActivityStore {
    override suspend fun load(): List<ActivityEvent> = emptyList()

    override suspend fun save(events: List<ActivityEvent>) = Unit
}

expect fun createActivityStore(): ActivityStore
