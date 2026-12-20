package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal class ActivityLedgerController(
    private val store: ActivityStore,
    private val persistScope: CoroutineScope,
) {
    private data class Snapshot(
        val events: List<ActivityEvent> = emptyList(),
        val bufferedWhileLoading: List<ActivityEvent> = emptyList(),
        val loading: Boolean = true,
    )

    private val storeMutex = Mutex()
    private val nextActivityId = MutableStateFlow(1L)
    private val readable = MutableStateFlow(false)
    private val pendingPersistJobs = MutableStateFlow<Set<Job>>(emptySet())
    private val snapshot = MutableStateFlow(Snapshot())

    // An empty job set only means nothing is queued; these revisions say whether the latest snapshot reached disk.
    private val requestedRevision = MutableStateFlow(0L)
    private val persistedRevision = MutableStateFlow(0L)

    fun currentEvents(): List<ActivityEvent> = snapshot.value.events

    fun beginReload() {
        snapshot.update { it.copy(loading = true) }
    }

    fun endReloadWithoutHydration() {
        snapshot.update { it.copy(loading = false, bufferedWhileLoading = emptyList()) }
    }

    fun record(
        message: String,
        severity: ActivitySeverity,
        timestampEpochMillis: Long,
        action: ActivityAction?,
    ): List<ActivityEvent>? {
        val normalized = message.trim().take(MAX_ACTIVITY_MESSAGE_LENGTH)
        if (normalized.isEmpty()) return null
        val event =
            ActivityEvent(
                id = nextActivityId.getAndUpdate { it + 1L },
                timestampEpochMillis = timestampEpochMillis,
                severity = severity,
                message = normalized,
                action = action,
            )
        val updated =
            updateSnapshot { current ->
                val nextEvents = (listOf(event) + current.events).take(MAX_ACTIVITY_EVENTS)
                val nextBuffered =
                    if (current.loading) {
                        (listOf(event) + current.bufferedWhileLoading).take(MAX_ACTIVITY_EVENTS)
                    } else {
                        current.bufferedWhileLoading
                    }
                current.copy(events = nextEvents, bufferedWhileLoading = nextBuffered) to nextEvents
            }
        persistAsync()
        return updated
    }

    fun acknowledgeFirstUnacknowledged(): Boolean =
        updateSnapshot { current ->
            val targetId = current.events.firstOrNull { !it.acknowledged }?.id
            if (targetId == null) {
                current to false
            } else {
                current.copy(
                    events = current.events.acknowledgeById(targetId),
                    bufferedWhileLoading = current.bufferedWhileLoading.acknowledgeById(targetId),
                ) to true
            }
        }

    fun acknowledge(eventId: Long): Boolean =
        updateSnapshot { current ->
            if (current.events.none { it.id == eventId && !it.acknowledged }) {
                current to false
            } else {
                current.copy(
                    events = current.events.acknowledgeById(eventId),
                    bufferedWhileLoading = current.bufferedWhileLoading.acknowledgeById(eventId),
                ) to true
            }
        }

    internal suspend fun reload(): LoadResult<List<ActivityEvent>> {
        drainPendingJobs()
        var shouldPersistMerged = false
        val result =
            storeMutex.withLock {
                var warning: String? = null
                val loaded =
                    runCatchingCancellable { store.load() }
                        .onSuccess { readable.value = true }
                        .getOrElse { failure ->
                            readable.value = false
                            ZephyrLogger.warn("Unable to load the activity ledger.", failure)
                            warning = "Activity ledger could not be loaded: ${failureDetail(failure)}"
                            emptyList()
                        }
                val loadedById = loaded.associateBy(ActivityEvent::id)
                val (merged, hasUnpersistedBuffered) =
                    updateSnapshot { current ->
                        val mergedEvents = mergeActivityEvents(current.bufferedWhileLoading, loaded)
                        val unpersisted =
                            current.bufferedWhileLoading.any { buffered -> loadedById[buffered.id] != buffered }
                        current.copy(
                            events = mergedEvents,
                            bufferedWhileLoading = emptyList(),
                            loading = false,
                        ) to (mergedEvents to unpersisted)
                    }
                val nextId = (merged.maxOfOrNull(ActivityEvent::id) ?: 0L) + 1L
                nextActivityId.update { current -> maxOf(current, nextId) }
                shouldPersistMerged = readable.value && hasUnpersistedBuffered
                LoadResult(merged, warning)
            }
        if (shouldPersistMerged) {
            persistAsync()
        }
        return result
    }

    fun persistAsync() {
        if (!readable.value) return
        requestedRevision.update { it + 1L }
        val job =
            persistScope.launch(start = CoroutineStart.LAZY) {
                storeMutex.withLock {
                    if (!readable.value) return@withLock
                    saveLatestSnapshot()
                }
            }
        pendingPersistJobs.update { it + job }
        job.invokeOnCompletion { pendingPersistJobs.update { it - job } }
        job.start()
    }

    /** True only when the latest requested snapshot was saved, or the ledger is unreadable and never written. */
    suspend fun drainPersistence(budgetMillis: Long): Boolean {
        if (budgetMillis <= 0L) {
            return pendingPersistJobs.value.isEmpty() && !storeMutex.isLocked && isCaughtUp()
        }
        return withTimeoutOrNull(budgetMillis) {
            drainPendingJobs()
            persistLatestIfBehind()
            isCaughtUp()
        } ?: false
    }

    /**
     * Saves in the caller's coroutine, so a shutdown retry still persists the snapshot whose queued save was
     * cancelled with [persistScope] or failed.
     */
    private suspend fun persistLatestIfBehind() {
        storeMutex.withLock {
            if (readable.value && persistedRevision.value < requestedRevision.value) {
                saveLatestSnapshot()
            }
        }
    }

    /** Callers hold [storeMutex]. */
    private suspend fun saveLatestSnapshot() {
        // Read the revision before the events: every snapshot change precedes its revision bump.
        val target = requestedRevision.value
        val eventsToSave = snapshot.value.events
        runCatchingCancellable { store.save(eventsToSave) }
            .onSuccess { persistedRevision.update { current -> maxOf(current, target) } }
            .onFailure { ZephyrLogger.warn("Unable to persist the activity ledger.", it) }
    }

    private fun isCaughtUp(): Boolean = !readable.value || persistedRevision.value >= requestedRevision.value

    private suspend fun drainPendingJobs() {
        while (true) {
            val pending = pendingPersistJobs.value
            if (pending.isEmpty()) break
            pending.forEach { it.join() }
        }
    }

    private inline fun <R> updateSnapshot(transform: (Snapshot) -> Pair<Snapshot, R>): R {
        while (true) {
            val current = snapshot.value
            val (next, result) = transform(current)
            if (snapshot.compareAndSet(current, next)) return result
        }
    }
}

private fun List<ActivityEvent>.acknowledgeById(eventId: Long): List<ActivityEvent> =
    map { event ->
        if (event.id == eventId && !event.acknowledged) event.copy(acknowledged = true) else event
    }

private fun mergeActivityEvents(
    buffered: List<ActivityEvent>,
    loaded: List<ActivityEvent>,
): List<ActivityEvent> {
    if (buffered.isEmpty()) {
        return loaded
            .sortedByDescending(ActivityEvent::timestampEpochMillis)
            .take(MAX_ACTIVITY_EVENTS)
    }
    val seen = mutableSetOf<Long>()
    val combined =
        buildList(buffered.size + loaded.size) {
            for (event in buffered) {
                if (seen.add(event.id)) add(event)
            }
            for (event in loaded) {
                if (seen.add(event.id)) add(event)
            }
        }
    return combined
        .sortedWith(
            compareByDescending<ActivityEvent> { it.timestampEpochMillis }
                .thenByDescending { it.id },
        ).take(MAX_ACTIVITY_EVENTS)
}

private const val MAX_ACTIVITY_EVENTS = 100
private const val MAX_ACTIVITY_MESSAGE_LENGTH = 1_000
