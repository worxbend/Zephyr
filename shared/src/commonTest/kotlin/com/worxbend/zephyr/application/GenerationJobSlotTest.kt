package com.worxbend.zephyr.application

import kotlinx.coroutines.Job
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerationJobSlotTest {
    @Test
    fun installCancelsObsoleteJobWhenGenerationHasAlreadyAdvanced() {
        val slot = GenerationJobSlot()
        val firstGeneration = slot.nextGeneration()
        val secondGeneration = slot.nextGeneration()
        assertEquals(2L, secondGeneration)
        assertFalse(slot.isCurrent(firstGeneration))
        assertTrue(slot.isCurrent(secondGeneration))

        val obsoleteJob = Job()
        assertFalse(slot.install(firstGeneration, obsoleteJob))
        assertTrue(obsoleteJob.isCancelled)
        assertEquals(secondGeneration, slot.currentGeneration)
    }

    @Test
    fun cancelCancelsInstalledJobAndAdvancesGeneration() {
        val slot = GenerationJobSlot()
        val generation = slot.nextGeneration()
        val activeJob = Job()
        assertTrue(slot.install(generation, activeJob))
        assertFalse(activeJob.isCancelled)

        val cancelledGeneration = slot.cancel()
        assertTrue(cancelledGeneration > generation)
        assertTrue(activeJob.isCancelled)
        assertFalse(slot.isCurrent(generation))
    }

    @Test
    fun installingReplacementJobForSameGenerationCancelsPreviousJob() {
        val slot = GenerationJobSlot()
        val generation = slot.nextGeneration()
        val firstJob = Job()
        val secondJob = Job()

        assertTrue(slot.install(generation, firstJob))
        assertTrue(slot.install(generation, secondJob))
        assertTrue(firstJob.isCancelled)
        assertFalse(secondJob.isCancelled)

        secondJob.complete()
        assertEquals(generation, slot.currentGeneration)
    }
}
