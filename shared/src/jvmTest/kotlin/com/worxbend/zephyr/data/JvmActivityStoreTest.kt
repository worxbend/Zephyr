package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JvmActivityStoreTest {
    @Test
    fun roundTripsAcknowledgementSeverityAndAllowlistedAction() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-store-")
            try {
                val destination = directory.resolve("activity.ledger")
                val events =
                    listOf(
                        ActivityEvent(
                            id = 7,
                            timestampEpochMillis = 123,
                            severity = ActivitySeverity.Warning,
                            message = "Review the interrupted task.",
                            action = ActivityAction.OpenTaskCenter,
                            acknowledged = true,
                        ),
                    )
                val store = JvmActivityStore(destination)

                store.save(events)

                assertEquals(events, store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun redactsPathsAndBoundsDurableRetention() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-store-")
            try {
                val destination = directory.resolve("activity.ledger")
                val secretHome = "/private/example/sdkman"
                val events =
                    (1L..4L).map { id ->
                        ActivityEvent(
                            id = id,
                            timestampEpochMillis = id,
                            severity = ActivitySeverity.Error,
                            message = "Failure under $secretHome/candidates/java",
                        )
                    }
                val store =
                    JvmActivityStore(
                        destination = destination,
                        sensitivePaths = { listOf(secretHome) },
                        retentionLimit = 2,
                    )

                store.save(events)

                val content = Files.readString(destination)
                assertFalse(content.contains(secretHome))
                assertEquals(listOf(4L, 3L), store.load().map(ActivityEvent::id))
                assertTrue(store.load().all { "<redacted-path>" in it.message })
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun persistedMessagesUseTheSamePathRedactionAsSupportExports() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-redaction-")
            try {
                val destination = directory.resolve("activity.ledger")
                val store = JvmActivityStore(destination, sensitivePaths = { emptyList() })
                val events =
                    sensitivePathBoundaryFixtures.mapIndexed { index, path ->
                        ActivityEvent(index.toLong(), index.toLong(), ActivitySeverity.Error, "Failure at $path; retry.")
                    } + ActivityEvent(100, 100, ActivitySeverity.Info, "See https://example.test/downloads/java; retry.")

                store.save(events)

                val messages = store.load().associate { it.id to it.message }
                sensitivePathBoundaryFixtures.indices.forEach { index ->
                    val message = requireNotNull(messages[index.toLong()])
                    assertFalse("customer-private" in message, message)
                    assertFalse("Reilly" in message, message)
                    assertTrue("<redacted-path>" in message, message)
                    assertTrue(message.endsWith("; retry."), message)
                }
                assertEquals(events.last().message, messages[100L])
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun loadRejectsLeafSymlinksRatherThanReadingExternalHistory() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-link-")
            try {
                val external = directory.resolve("external")
                val content = renderActivityLedger(emptyList())
                Files.writeString(external, content)
                val destination = directory.resolve("activity.ledger")
                Files.createSymbolicLink(destination, external)

                assertFailsWith<IllegalStateException> { JvmActivityStore(destination).load() }
                assertEquals(content, Files.readString(external))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun loadRejectsOversizedHistoryBeforeParsing() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-size-")
            try {
                val destination = directory.resolve("activity.ledger")
                Files.writeString(destination, renderActivityLedger(emptyList()) + "\n".repeat(8 * 1_024 * 1_024))
                assertFailsWith<IllegalStateException> { JvmActivityStore(destination).load() }
                Unit
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun saveRejectsLinkedDirectoryWithoutWritingExternalFiles() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-parent-")
            try {
                val external = Files.createDirectory(directory.resolve("external"))
                val alias = directory.resolve("alias")
                Files.createSymbolicLink(alias, external)

                assertFailsWith<IllegalStateException> { JvmActivityStore(alias.resolve("activity.ledger")).load() }
                assertFailsWith<IllegalStateException> { JvmActivityStore(alias.resolve("activity.ledger")).save(emptyList()) }
                Files.list(external).use { assertEquals(0L, it.count()) }
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsUnknownActivityLedgerVersions() {
        assertFailsWith<IllegalArgumentException> { parseActivityLedger("ZEPHYR_ACTIVITY_CENTER\t99\n") }
    }

    @Test
    fun rejectsMalformedRowsInsteadOfSilentlyDroppingThemAndPreservesOriginalOnSave() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-corrupt-")
            try {
                val destination = directory.resolve("activity.ledger")
                val valid =
                    renderActivityLedger(
                        listOf(ActivityEvent(1, 100, ActivitySeverity.Info, "Installed Java")),
                    )
                val damaged = valid + "2\t200\tUNKNOWN_SEVERITY\tfalse\t\tZm9v\n"
                Files.writeString(destination, damaged)

                val store = JvmActivityStore(destination, sensitivePaths = { emptyList() })
                assertFailsWith<IllegalArgumentException> { store.load() }
                assertFailsWith<IllegalArgumentException> { store.save(emptyList()) }
                assertEquals(damaged, Files.readString(destination))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun unsupportedAndUnreadableLedgersBlockFreshSaveAndStayPoisoned() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-activity-preserve-")
            try {
                val futurePath = directory.resolve("future.ledger")
                val futureContent = "ZEPHYR_ACTIVITY_CENTER\t99\n"
                Files.writeString(futurePath, futureContent)
                assertFailsWith<IllegalArgumentException> {
                    JvmActivityStore(futurePath, sensitivePaths = { emptyList() }).save(emptyList())
                }
                assertEquals(futureContent, Files.readString(futurePath))

                val invalidUtf8Path = directory.resolve("bad-utf8.ledger")
                val badBytes = byteArrayOf(0xc3.toByte(), 0x28)
                Files.write(invalidUtf8Path, badBytes)
                val poisoned = JvmActivityStore(invalidUtf8Path, sensitivePaths = { emptyList() })
                val readFailure = assertFailsWith<MalformedInputException> { poisoned.load() }
                assertSame(readFailure, assertFailsWith<MalformedInputException> { poisoned.save(emptyList()) })
                assertContentEquals(badBytes, Files.readAllBytes(invalidUtf8Path))
                Files.delete(invalidUtf8Path)
                assertSame(readFailure, assertFailsWith<MalformedInputException> { poisoned.save(emptyList()) })
                assertFalse(Files.exists(invalidUtf8Path))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun transientReadFailureIsRetriedOnTheNextSaveInsteadOfPoisoningTheStore() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-activity-transient-read-")
            try {
                val path = directory.resolve("activity.ledger")
                val store = JvmActivityStore(path, sensitivePaths = { emptyList() })
                val first = ActivityEvent(1, 100, ActivitySeverity.Info, "Installed Java")
                val second = ActivityEvent(2, 200, ActivitySeverity.Warning, "Task execution was interrupted")
                store.save(listOf(first))
                val permissions = Files.getPosixFilePermissions(directory)
                Files.setPosixFilePermissions(directory, emptySet())
                try {
                    assumeTrue("Directory permissions are not enforced for this user.", !Files.isReadable(path))
                    assertFailsWith<IOException> { store.save(listOf(second, first)) }
                } finally {
                    Files.setPosixFilePermissions(directory, permissions)
                }
                assertEquals(listOf(first), JvmActivityStore(path, sensitivePaths = { emptyList() }).load())

                store.save(listOf(second, first))

                assertEquals(listOf(second, first), store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancellingABlockedSaveInterruptsItAndLeavesTheOriginalAndStoreUsable() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-activity-interruptible-save-")
            try {
                val path = directory.resolve("activity.ledger")
                val blockNextSave = AtomicBoolean(false)
                val entered = CompletableDeferred<Unit>()
                val interrupted = AtomicBoolean(false)
                val store =
                    JvmActivityStore(path, sensitivePaths = {
                        if (blockNextSave.getAndSet(false)) {
                            entered.complete(Unit)
                            try {
                                CountDownLatch(1).await(10, TimeUnit.SECONDS)
                            } catch (failure: InterruptedException) {
                                interrupted.set(true)
                                throw failure
                            }
                        }
                        emptyList()
                    })
                val original = ActivityEvent(1, 100, ActivitySeverity.Info, "Installed Java")
                val updated = ActivityEvent(2, 200, ActivitySeverity.Warning, "Task execution was interrupted")
                store.save(listOf(original))
                blockNextSave.set(true)
                val save = launch { store.save(listOf(updated, original)) }
                entered.await()

                withTimeout(5_000) { save.cancelAndJoin() }

                assertTrue(interrupted.get())
                assertEquals(listOf(original), JvmActivityStore(path, sensitivePaths = { emptyList() }).load())
                store.save(listOf(updated, original))
                assertEquals(listOf(updated, original), store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun defaultActivityStorePathFallsBackForRelativeOrInvalidXdgStateHome() {
        val fallback = Path.of("/home/tester", ".local", "state", "zephyr", "activity-center-v1.ledger")
        assertEquals(fallback, defaultActivityStorePath(xdgStateHome = "relative/state", userHome = "/home/tester"))
        assertEquals(fallback, defaultActivityStorePath(xdgStateHome = "bad\u0000state", userHome = "/home/tester"))
        assertEquals(fallback, defaultActivityStorePath(xdgStateHome = "   ", userHome = "/home/tester"))
        assertEquals(
            Path.of("/var/tmp/xdg-state/zephyr/activity-center-v1.ledger"),
            defaultActivityStorePath(xdgStateHome = "/var/tmp/xdg-state", userHome = "/home/tester"),
        )
    }
}
