package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.storage.AtomicDocumentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmOperationStoreTest {
    @Test
    fun roundTripsTypedStableUpdateActivation() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-update-task-store-")
            try {
                val destination = directory.resolve("tasks.ledger")
                val transaction =
                    SdkmanTransaction.UpdateActivation(
                        listOf(
                            UpdateActivationTarget("gradle", "8.14", true),
                            UpdateActivationTarget("kotlin", "2.2.0", false),
                        ),
                    )
                val entry = OperationJournalEntry(52, transaction, 400)

                JvmOperationStore(destination, sensitivePaths = { emptyList() }).also { store ->
                    store.save(listOf(entry))
                    assertEquals(entry, store.load().single())
                }
                Unit
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun roundTripsProfileActivationIdentityAndTypedPlan() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-profile-task-store-")
            try {
                val destination = directory.resolve("tasks.ledger")
                val transaction =
                    SdkmanTransaction.ToolchainActivation(
                        profileName = "Backend & APIs",
                        commands =
                            listOf(
                                PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                                PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                            ),
                    )
                val entry =
                    OperationJournalEntry(
                        id = 51,
                        transaction = transaction,
                        startedAtEpochMillis = 300,
                    )

                JvmOperationStore(destination, sensitivePaths = { emptyList() }).also { store ->
                    store.save(listOf(entry))
                    assertEquals(entry, store.load().single())
                }
                Unit
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun roundTripsTypedStepsAndStatuses() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-task-store-")
            try {
                val destination = directory.resolve("tasks.ledger")
                val transaction =
                    SdkmanTransaction.BatchInstall(
                        listOf(
                            InstallTarget("java", "21.0.5-tem"),
                            InstallTarget("gradle", "9.1.0"),
                        ),
                    )
                val entry =
                    OperationJournalEntry(
                        id = 41,
                        transaction = transaction,
                        startedAtEpochMillis = 100,
                        completedAtEpochMillis = 200,
                        status = OperationStatus.Interrupted,
                        outcome = "Restarted before completion.",
                        steps =
                            transaction.commands.mapIndexed { index, command ->
                                OperationStep(
                                    index = index,
                                    command = command,
                                    status = if (index == 0) OperationStepStatus.Succeeded else OperationStepStatus.Interrupted,
                                    completedAtEpochMillis = 150L.takeIf { index == 0 },
                                )
                            },
                    )
                val store = JvmOperationStore(destination, sensitivePaths = { emptyList() })

                store.save(listOf(entry))
                val restored = store.load().single()

                assertEquals(entry, restored)
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun redactsPathsAndBoundsRetention() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-task-store-")
            try {
                val destination = directory.resolve("tasks.ledger")
                val secretHome = "/private/example/sdkman"
                val entries =
                    (1L..4L).map { id ->
                        OperationJournalEntry(
                            id = id,
                            transaction = SdkmanTransaction.Install("java", "21.0.$id-tem"),
                            startedAtEpochMillis = id,
                            status = OperationStatus.Failed,
                            outcome = "Failure under $secretHome/candidates/java",
                        )
                    }
                val store =
                    JvmOperationStore(
                        destination = destination,
                        sensitivePaths = { listOf(secretHome) },
                        retentionLimit = 2,
                    )

                store.save(entries)

                val content = Files.readString(destination)
                assertFalse(content.contains(secretHome))
                assertFalse(content.contains("/candidates/java"))
                assertEquals(listOf(4L, 3L), store.load().map(OperationJournalEntry::id))
                assertTrue(store.load().all { "<redacted-path>" in it.outcome.orEmpty() })
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun malformedPendingRecordRejectsWholeLedgerAndPreservesOriginalOnSave() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-corrupt-ledger-")
            try {
                val destination = directory.resolve("tasks.ledger")
                val entry =
                    OperationJournalEntry(
                        1,
                        SdkmanTransaction.BatchInstall(listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0"))),
                        100,
                    )
                val damaged =
                    renderOperationLedger(listOf(entry))
                        .lineSequence()
                        .map { if (it.startsWith("S\t1\t1\t")) "S\t1\t1\tBROKEN" else it }
                        .joinToString("\n")
                Files.writeString(destination, damaged)
                val store = JvmOperationStore(destination, sensitivePaths = { emptyList() })
                kotlin.test.assertFailsWith<CorruptOperationLedgerException> { store.load() }
                kotlin.test.assertFailsWith<CorruptOperationLedgerException> { store.save(emptyList()) }
                assertEquals(damaged, Files.readString(destination))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun unsupportedLedgerBlocksEvenAFreshStoreSaveWithoutLoad() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-unsupported-")
            try {
                val path = directory.resolve("tasks.ledger")
                val original = "ZEPHYR_TASK_CENTER\t99\n"
                Files.writeString(path, original)
                val store = JvmOperationStore(path, sensitivePaths = { emptyList() })
                kotlin.test.assertFailsWith<UnsupportedOperationLedgerException> { store.save(emptyList()) }
                assertEquals(original, Files.readString(path))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun missingIsEmptyButDirectoryAndSymlinkAreReadFailures() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-read-failure-")
            try {
                val path = directory.resolve("tasks.ledger")
                assertEquals(emptyList(), JvmOperationStore(path).load())
                Files.createDirectory(path)
                val store = JvmOperationStore(path, sensitivePaths = { emptyList() })
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { store.load() }
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { store.save(emptyList()) }
                assertTrue(Files.isDirectory(path))
                Files.delete(path)
                val external = directory.resolve("external")
                Files.writeString(external, "external fixture")
                Files.createSymbolicLink(path, external)
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { JvmOperationStore(path).load() }
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { JvmOperationStore(path).save(emptyList()) }
                assertEquals("external fixture", Files.readString(external))
                assertTrue(Files.isSymbolicLink(path))
                val externalDir = Files.createDirectory(directory.resolve("external-dir"))
                val aliasDir = directory.resolve("alias-dir")
                Files.createSymbolicLink(aliasDir, externalDir)
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> {
                    JvmOperationStore(aliasDir.resolve("tasks.ledger")).load()
                }
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> {
                    JvmOperationStore(aliasDir.resolve("tasks.ledger")).save(emptyList())
                }
                Files.list(externalDir).use { assertTrue(it.toList().isEmpty()) }
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun revalidatesOriginalAfterLoadAndKeepsFailureSticky() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-revalidation-")
            try {
                val path = directory.resolve("tasks.ledger")
                val store = JvmOperationStore(path, sensitivePaths = { emptyList() })
                store.save(emptyList())
                assertEquals(emptyList(), store.load())
                Files.writeString(path, "broken original")
                kotlin.test.assertFailsWith<CorruptOperationLedgerException> { store.save(emptyList()) }
                assertEquals("broken original", Files.readString(path))
                Files.delete(path)
                kotlin.test.assertFailsWith<CorruptOperationLedgerException> { store.save(emptyList()) }
                assertFalse(Files.exists(path))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun transientReadFailureIsRetriedOnTheNextSaveInsteadOfPoisoningTheStore() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-transient-read-")
            try {
                val path = directory.resolve("tasks.ledger")
                val store = JvmOperationStore(path, sensitivePaths = { emptyList() })
                val first = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "9.0"), 100)
                val second = OperationJournalEntry(2, SdkmanTransaction.Install("maven", "3.9"), 200)
                store.save(listOf(first))
                val permissions = Files.getPosixFilePermissions(directory)
                Files.setPosixFilePermissions(directory, emptySet())
                try {
                    assumeTrue("Directory permissions are not enforced for this user.", !Files.isReadable(path))
                    kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { store.save(listOf(second, first)) }
                } finally {
                    Files.setPosixFilePermissions(directory, permissions)
                }
                assertEquals(listOf(first), JvmOperationStore(path, sensitivePaths = { emptyList() }).load())

                store.save(listOf(second, first))

                assertEquals(listOf(second, first), store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancellingABlockedSaveInterruptsItAndLeavesTheOriginalAndStoreUsable() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-interruptible-save-")
            try {
                val path = directory.resolve("tasks.ledger")
                val blockNextSave = AtomicBoolean(false)
                val entered = CompletableDeferred<Unit>()
                val interrupted = AtomicBoolean(false)
                val store =
                    JvmOperationStore(path, sensitivePaths = {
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
                val original = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "9.0"), 100)
                val updated = OperationJournalEntry(2, SdkmanTransaction.Install("maven", "3.9"), 200)
                store.save(listOf(original))
                blockNextSave.set(true)
                val save = launch { store.save(listOf(updated, original)) }
                entered.await()

                withTimeout(5_000) { save.cancelAndJoin() }

                assertTrue(interrupted.get())
                assertEquals(listOf(original), JvmOperationStore(path, sensitivePaths = { emptyList() }).load())
                store.save(listOf(updated, original))
                assertEquals(listOf(updated, original), store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun malformedUtf8IsAReadFailureAndBytesRemainIntact() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-invalid-utf8-")
            try {
                val path = directory.resolve("tasks.ledger")
                val bytes = byteArrayOf(0xc3.toByte(), 0x28)
                Files.write(path, bytes)
                val store = JvmOperationStore(path)
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { store.load() }
                kotlin.test.assertFailsWith<UnreadableOperationLedgerException> { store.save(emptyList()) }
                kotlin.test.assertContentEquals(bytes, Files.readAllBytes(path))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsUnknownLedgerVersions() {
        val failure = kotlin.test.assertFailsWith<UnsupportedOperationLedgerException> { parseOperationLedger("ZEPHYR_TASK_CENTER\t99\n") }
        assertEquals("99", failure.schemaVersion)
    }

    @Test
    fun defaultOperationStorePathFallsBackForRelativeOrInvalidXdgStateHome() {
        val fallback = Path.of("/home/tester", ".local", "state", "zephyr", "task-center-v1.ledger")
        assertEquals(fallback, defaultOperationStorePath(xdgStateHome = "relative/state", userHome = "/home/tester"))
        assertEquals(fallback, defaultOperationStorePath(xdgStateHome = "bad\u0000state", userHome = "/home/tester"))
        assertEquals(fallback, defaultOperationStorePath(xdgStateHome = "/var/tmp/state\nnext", userHome = "/home/tester"))
        assertEquals(fallback, defaultOperationStorePath(xdgStateHome = "/var/tmp/state\rnext", userHome = "/home/tester"))
        assertEquals(fallback, defaultOperationStorePath(xdgStateHome = "/var/tmp/state\u007Fnext", userHome = "/home/tester"))
        assertEquals(
            Path.of("/var/tmp/xdg-state/zephyr/task-center-v1.ledger"),
            defaultOperationStorePath(xdgStateHome = "/var/tmp/xdg-state", userHome = "/home/tester"),
        )
    }

    @Test
    fun closedByInterruptDuringLoadOrSaveRethrowsCancellationWithoutPoisoningStore() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-op-closed-by-interrupt-")
            try {
                val path = directory.resolve("tasks.ledger")
                val interruptRead = AtomicBoolean(false)
                val interruptWrite = AtomicBoolean(false)
                val document = AtomicDocumentStore(path)
                val store =
                    JvmOperationStore(
                        destination = path,
                        sensitivePaths = {
                            if (interruptWrite.getAndSet(false)) {
                                Thread.currentThread().interrupt()
                            }
                            emptyList()
                        },
                        readDocument = {
                            if (interruptRead.getAndSet(false)) {
                                Thread.currentThread().interrupt()
                            }
                            document.read()
                        },
                    )
                val first = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "9.0"), 100)
                val second = OperationJournalEntry(2, SdkmanTransaction.Install("maven", "3.9"), 200)
                store.save(listOf(first))

                interruptRead.set(true)
                val loadCancel = assertFailsWith<CancellationException> { store.load() }
                assertEquals("Storage I/O was interrupted.", loadCancel.message)
                assertTrue(generateSequence<Throwable>(loadCancel) { it.cause }.any { it is ClosedByInterruptException })
                assertFalse(Thread.currentThread().isInterrupted)
                assertEquals(listOf(first), store.load())

                interruptWrite.set(true)
                val saveCancel = assertFailsWith<CancellationException> { store.save(listOf(second, first)) }
                assertEquals("Storage I/O was interrupted.", saveCancel.message)
                assertTrue(generateSequence<Throwable>(saveCancel) { it.cause }.any { it is ClosedByInterruptException })
                assertFalse(Thread.currentThread().isInterrupted)
                assertEquals(listOf(first), store.load())

                store.save(listOf(second, first))
                assertEquals(listOf(second, first), store.load())
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
}
