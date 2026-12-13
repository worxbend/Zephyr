package com.worxbend.zephyr.logging

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ZephyrLoggerJvmTest {
    @Test
    fun staleGenerationNeverOverwritesNewerPublishedLogRedactor() {
        val enteredStaleProvider = CountDownLatch(1)
        val releaseStaleProvider = CountDownLatch(1)
        val staleResult = AtomicReference<SensitiveTextRedactor?>()
        val staleFailure = AtomicReference<Throwable?>()

        registerLogSensitivePathsProvider {
            enteredStaleProvider.countDown()
            check(releaseStaleProvider.await(10, TimeUnit.SECONDS))
            listOf("stale-generation-secret-home")
        }
        try {
            val staleWorker =
                thread(name = "zephyr-stale-log-redactor-test", isDaemon = true) {
                    try {
                        staleResult.set(currentLogRedactor())
                    } catch (failure: Throwable) {
                        staleFailure.set(failure)
                    }
                }
            assertTrue(enteredStaleProvider.await(5, TimeUnit.SECONDS), "Stale worker must enter provider")

            registerLogSensitivePathsProvider { listOf("newer-generation-secret-home") }
            val newerRedactor = currentLogRedactor()
            assertEquals("path <redacted-path>", newerRedactor.redact("path newer-generation-secret-home/bin"))

            releaseStaleProvider.countDown()
            staleWorker.join(5_000L)
            assertTrue(!staleWorker.isAlive, "Stale worker must complete promptly after release")
            assertEquals(null, staleFailure.get())

            val returnedStale = assertNotNull(staleResult.get())
            assertEquals("path <redacted-path>", returnedStale.redact("path stale-generation-secret-home/bin"))

            val cachedAfterRace = currentLogRedactor()
            assertSame(newerRedactor, cachedAfterRace, "Stale generation must not overwrite newer published cache entry")
            assertEquals("path <redacted-path>", cachedAfterRace.redact("path newer-generation-secret-home/bin"))
        } finally {
            releaseStaleProvider.countDown()
            registerLogSensitivePathsProvider(null)
        }
    }

    @Test
    fun concurrentInvalidationsConvergeToLatestGeneration() {
        val stopReaders = AtomicBoolean(false)
        val readerFailure = AtomicReference<Throwable?>()
        val readers =
            List(4) { index ->
                thread(name = "zephyr-log-redactor-reader-$index", isDaemon = true) {
                    try {
                        while (!stopReaders.get()) {
                            currentLogRedactor().redact("probe")
                        }
                    } catch (failure: Throwable) {
                        readerFailure.compareAndSet(null, failure)
                    }
                }
            }
        try {
            repeat(50) { generation ->
                registerLogSensitivePathsProvider { listOf("transient-generation-$generation-home") }
                invalidateLogRedactor()
            }
            registerLogSensitivePathsProvider { listOf("final-generation-secret-home") }
            stopReaders.set(true)
            readers.forEach { it.join(5_000L) }
            assertEquals(null, readerFailure.get())

            val finalRedactor = currentLogRedactor()
            assertSame(finalRedactor, currentLogRedactor())
            assertEquals("path <redacted-path>", finalRedactor.redact("path final-generation-secret-home/candidates"))
        } finally {
            stopReaders.set(true)
            readers.forEach { it.join(5_000L) }
            registerLogSensitivePathsProvider(null)
        }
    }
}
