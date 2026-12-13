package com.worxbend.zephyr.application

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Coordinates a single cancellable generation-fenced job slot using atomic CAS updates over
 * `(generation, job)` so cross-thread cancel/install races cannot leak an obsolete job.
 */
internal class GenerationJobSlot {
    private data class SlotState(
        val generation: Long = 0L,
        val job: Job? = null,
    )

    private val state = MutableStateFlow(SlotState())

    val currentGeneration: Long
        get() = state.value.generation

    fun isCurrent(generation: Long): Boolean = state.value.generation == generation

    fun nextGeneration(): Long {
        val previous = state.getAndUpdate { SlotState(generation = it.generation + 1L, job = null) }
        previous.job?.cancel()
        return previous.generation + 1L
    }

    fun cancel(): Long = nextGeneration()

    fun install(
        generation: Long,
        job: Job,
    ): Boolean {
        while (true) {
            val current = state.value
            if (current.generation != generation) {
                job.cancel()
                return false
            }
            val next = SlotState(generation = generation, job = job)
            if (state.compareAndSet(current, next)) {
                if (current.job !== job) {
                    current.job?.cancel()
                }
                job.invokeOnCompletion {
                    state.compareAndSet(next, SlotState(generation = generation, job = null))
                }
                return true
            }
        }
    }

    /**
     * Installs [job] for an externally coordinated monotonic [generation]. Refuses to overwrite
     * any newer generation (`> generation`) and cancels [job] immediately when obsolete.
     */
    fun installForGeneration(
        generation: Long,
        job: Job,
    ): Boolean {
        while (true) {
            val current = state.value
            if (generation < current.generation) {
                job.cancel()
                return false
            }
            val next = SlotState(generation = generation, job = job)
            if (state.compareAndSet(current, next)) {
                if (current.job !== job) {
                    current.job?.cancel()
                }
                job.invokeOnCompletion {
                    state.compareAndSet(next, SlotState(generation = generation, job = null))
                }
                return true
            }
        }
    }

    /**
     * Cancels any active job at or below [generation] and advances the slot fence to [generation].
     * Refuses to cancel or rewind any newer generation (`> generation`).
     */
    fun cancelUpTo(generation: Long): Boolean {
        while (true) {
            val current = state.value
            if (current.generation > generation) {
                return false
            }
            val next = SlotState(generation = generation, job = null)
            if (state.compareAndSet(current, next)) {
                current.job?.cancel()
                return true
            }
        }
    }
}
