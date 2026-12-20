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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal class ActivityLedgerController(
    private val store: ActivityStore,
    private val persistScope: CoroutineScope,
) {
    internal enum class DrainOutcome {
        Drained,
        PersistFailed,
        TimedOut,
    }

    private data class Snapshot(
        val events: List<ActivityEvent> = emptyList(),
        val bufferedWhileLoading: List<ActivityEvent> = emptyList(),
        val acknowledgedIdsWhileLoading: Set<Long> = emptySet(),
        val nextActivityId: Long = 1L,
        val loading: Boolean = true,
        val hydrated: Boolean = false,
    )

    private data class ReloadMergeOutcome(
        val mergedEvents: List<ActivityEvent>,
        val hasUnpersistedBuffered: Boolean,
        val hasUnpersistedAcks: Boolean,
    )

    private val storeMutex = Mutex()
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
        snapshot.update {
            it.copy(
                loading = false,
                bufferedWhileLoading = emptyList(),
                acknowledgedIdsWhileLoading = emptySet(),
            )
        }
    }

    fun record(
        message: String,
        severity: ActivitySeverity,
        timestampEpochMillis: Long,
        action: ActivityAction?,
    ): List<ActivityEvent>? {
        val normalized = message.trim().take(MAX_ACTIVITY_MESSAGE_LENGTH)
        if (normalized.isEmpty()) return null
        val updated =
            updateSnapshot { current ->
                val event =
                    ActivityEvent(
                        id = current.nextActivityId,
                        timestampEpochMillis = timestampEpochMillis,
                        severity = severity,
                        message = normalized,
                        action = action,
                    )
                val nextEvents = (listOf(event) + current.events).take(MAX_ACTIVITY_EVENTS)
                val nextBuffered =
                    if (current.loading) {
                        (listOf(event) + current.bufferedWhileLoading).take(MAX_ACTIVITY_EVENTS)
                    } else {
                        current.bufferedWhileLoading
                    }
                current.copy(
                    events = nextEvents,
                    bufferedWhileLoading = nextBuffered,
                    nextActivityId = current.nextActivityId + 1L,
                ) to nextEvents
            }
        persistAsync()
        return updated
    }

    fun acknowledgeFirstUnacknowledged(): Boolean {
        val changed =
            updateSnapshot { current ->
                val targetId = current.events.firstOrNull { !it.acknowledged }?.id
                if (targetId == null) {
                    current to false
                } else {
                    current.acknowledgeTarget(targetId) to true
                }
            }
        if (changed) {
            persistAsync()
        }
        return changed
    }

    fun acknowledge(eventId: Long): Boolean {
        val changed =
            updateSnapshot { current ->
                if (current.events.none { it.id == eventId && !it.acknowledged }) {
                    current to false
                } else {
                    current.acknowledgeTarget(eventId) to true
                }
            }
        if (changed) {
            persistAsync()
        }
        return changed
    }

    internal suspend fun reload(): LoadResult<List<ActivityEvent>> {
        drainPendingJobs()
        var shouldLaunchPersist = false
        val result =
            storeMutex.withLock {
                var warning: String? = null
                var loadSucceeded = false
                val loaded =
                    runCatchingCancellable { store.load() }
                        .onSuccess { loadSucceeded = true }
                        .getOrElse { failure ->
                            ZephyrLogger.warn("Unable to load the activity ledger.", failure)
                            warning = "Activity ledger could not be loaded: ${failureDetail(failure)}"
                            emptyList()
                        }
                readable.value = loadSucceeded
                val loadedById = loaded.associateBy(ActivityEvent::id)
                val loadedMaxId = loaded.maxOfOrNull(ActivityEvent::id)
                val revisionBeforeMerge = requestedRevision.value
                val mergeOutcome =
                    updateSnapshot { current ->
                        val ackedIds = current.acknowledgedIdsWhileLoading
                        val loadedWithAcks =
                            if (ackedIds.isEmpty()) {
                                loaded
                            } else {
                                loaded.map { event ->
                                    if (event.id in ackedIds && !event.acknowledged) {
                                        event.copy(acknowledged = true)
                                    } else {
                                        event
                                    }
                                }
                            }
                        val hasUnpersistedAcks =
                            loadedWithAcks.indices.any { index ->
                                loadedWithAcks[index].acknowledged != loaded[index].acknowledged
                            }
                        var nextId =
                            if (loadedMaxId != null) {
                                maxOf(loadedMaxId + 1L, current.nextActivityId)
                            } else {
                                current.nextActivityId
                            }
                        val remappedBuffered =
                            when {
                                current.bufferedWhileLoading.isEmpty() -> {
                                    emptyList()
                                }

                                !current.hydrated && loadedMaxId != null -> {
                                    current.bufferedWhileLoading
                                        .sortedBy(ActivityEvent::id)
                                        .map { event ->
                                            val assignedId = nextId
                                            nextId += 1L
                                            event.copy(id = assignedId)
                                        }.reversed()
                                }

                                else -> {
                                    current.bufferedWhileLoading.map { event ->
                                        val loadedMatch = loadedById[event.id]
                                        if (loadedMatch != null && !isSameEventContent(loadedMatch, event)) {
                                            val assignedId = nextId
                                            nextId += 1L
                                            event.copy(id = assignedId)
                                        } else {
                                            event
                                        }
                                    }
                                }
                            }
                        val mergedEvents = mergeActivityEvents(remappedBuffered, loadedWithAcks)
                        val loadedWithAcksById = loadedWithAcks.associateBy(ActivityEvent::id)
                        val hasUnpersistedBuffered =
                            remappedBuffered.any { buffered -> loadedWithAcksById[buffered.id] != buffered }
                        val finalNextId =
                            maxOf(
                                nextId,
                                (mergedEvents.maxOfOrNull(ActivityEvent::id) ?: 0L) + 1L,
                            )
                        current.copy(
                            events = mergedEvents,
                            bufferedWhileLoading = emptyList(),
                            acknowledgedIdsWhileLoading = emptySet(),
                            nextActivityId = finalNextId,
                            loading = false,
                            hydrated = current.hydrated || loadSucceeded,
                        ) to
                            ReloadMergeOutcome(
                                mergedEvents = mergedEvents,
                                hasUnpersistedBuffered = hasUnpersistedBuffered,
                                hasUnpersistedAcks = hasUnpersistedAcks,
                            )
                    }
                if (loadSucceeded) {
                    if (mergeOutcome.hasUnpersistedBuffered || mergeOutcome.hasUnpersistedAcks) {
                        requestedRevision.update { it + 1L }
                        shouldLaunchPersist = true
                    } else {
                        persistedRevision.update { current -> maxOf(current, revisionBeforeMerge) }
                    }
                }
                LoadResult(mergeOutcome.mergedEvents, warning)
            }
        if (shouldLaunchPersist) {
            launchPersistJob()
        }
        return result
    }

    fun persistAsync() {
        if (!readable.value) return
        requestedRevision.update { it + 1L }
        launchPersistJob()
    }

    private fun launchPersistJob() {
        if (!readable.value) return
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
    suspend fun drainPersistence(budgetMillis: Long): Boolean = drainPersistenceOutcome(budgetMillis) == DrainOutcome.Drained

    internal suspend fun drainPersistenceOutcome(budgetMillis: Long): DrainOutcome {
        if (budgetMillis <= 0L) {
            return if (pendingPersistJobs.value.isEmpty() && !storeMutex.isLocked && isCaughtUp()) {
                DrainOutcome.Drained
            } else {
                DrainOutcome.TimedOut
            }
        }
        return withTimeoutOrNull(budgetMillis) {
            drainPendingJobs()
            persistLatestIfBehind()
            if (isCaughtUp()) DrainOutcome.Drained else DrainOutcome.PersistFailed
        } ?: DrainOutcome.TimedOut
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
        if (persistedRevision.value >= target) return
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

    private fun Snapshot.acknowledgeTarget(targetId: Long): Snapshot {
        val isBuffered = bufferedWhileLoading.any { it.id == targetId }
        return copy(
            events = events.acknowledgeById(targetId),
            bufferedWhileLoading = bufferedWhileLoading.acknowledgeById(targetId),
            acknowledgedIdsWhileLoading =
                if (loading && !isBuffered) {
                    acknowledgedIdsWhileLoading + targetId
                } else {
                    acknowledgedIdsWhileLoading
                },
        )
    }

    private inline fun <R> updateSnapshot(transform: (Snapshot) -> Pair<Snapshot, R>): R {
        while (true) {
            val current = snapshot.value
            val (next, result) = transform(current)
            if (snapshot.compareAndSet(current, next)) return result
        }
    }
}

private fun isSameEventContent(
    first: ActivityEvent,
    second: ActivityEvent,
): Boolean =
    first.timestampEpochMillis == second.timestampEpochMillis &&
        first.severity == second.severity &&
        first.message == second.message &&
        first.action == second.action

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
