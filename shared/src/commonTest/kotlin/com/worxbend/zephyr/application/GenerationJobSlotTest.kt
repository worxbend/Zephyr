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

    @Test
    fun installForGenerationRefusesToOverwriteNewerGenerationAndCancelsObsoleteJob() {
        val slot = GenerationJobSlot()
        val newerJob = Job()
        assertTrue(slot.installForGeneration(5L, newerJob))
        assertEquals(5L, slot.currentGeneration)

        val obsoleteJob = Job()
        assertFalse(slot.installForGeneration(4L, obsoleteJob))
        assertTrue(obsoleteJob.isCancelled)
        assertFalse(newerJob.isCancelled)
        assertEquals(5L, slot.currentGeneration)
    }

    @Test
    fun cancelUpToCancelsActiveJobAtOrBelowTargetAndRefusesToCancelNewerGeneration() {
        val slot = GenerationJobSlot()
        val job2 = Job()
        assertTrue(slot.installForGeneration(2L, job2))
        assertTrue(slot.cancelUpTo(3L))
        assertTrue(job2.isCancelled)
        assertEquals(3L, slot.currentGeneration)

        val job4 = Job()
        assertTrue(slot.installForGeneration(4L, job4))
        assertFalse(slot.cancelUpTo(3L))
        assertFalse(job4.isCancelled)
        assertEquals(4L, slot.currentGeneration)

        assertTrue(slot.cancelUpTo(4L))
        assertTrue(job4.isCancelled)
        assertEquals(4L, slot.currentGeneration)
    }
}
