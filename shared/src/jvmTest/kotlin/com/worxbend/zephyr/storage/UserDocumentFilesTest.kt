package com.worxbend.zephyr.storage

import com.worxbend.zephyr.data.operationTestDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.nio.channels.Channels
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserDocumentFilesTest {
    @Test
    fun boundedReadDoesNotTrustASeparateFileSizeCheck() {
        val channel = Channels.newChannel(ByteArrayInputStream("x".repeat(32).toByteArray()))
        channel.use { assertFailsWith<IllegalStateException> { readBoundedUtf8(it, 16) } }
    }

    @Test
    fun readsExactByteLimitAndRejectsMalformedUtf8() {
        Channels.newChannel(ByteArrayInputStream("✓".toByteArray())).use {
            assertEquals("✓", readBoundedUtf8(it, 3))
        }
        Channels.newChannel(ByteArrayInputStream(byteArrayOf(0xc3.toByte()))).use {
            assertFailsWith<MalformedInputException> { readBoundedUtf8(it, 3) }
        }
    }

    @Test
    fun selectedDocumentsRejectLeafLinksButAllowLinkedUserDirectories() {
        val root = operationTestDirectory("zephyr-selected-read-")
        try {
            val directory = Files.createDirectory(root.resolve("documents"))
            val document = directory.resolve("snapshot")
            Files.writeString(document, "fixture")
            val directoryAlias = root.resolve("shortcut")
            Files.createSymbolicLink(directoryAlias, directory)
            assertEquals("fixture", UserDocumentFiles().read(directoryAlias.resolve("snapshot")))
            val leafAlias = root.resolve("leaf")
            Files.createSymbolicLink(leafAlias, document)
            assertFailsWith<IllegalStateException> { UserDocumentFiles().read(leafAlias) }
            assertFailsWith<IllegalStateException> { UserDocumentFiles(3).read(document) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun deniedOverwriteLeavesDocumentAndDirectoryPermissionsUntouched() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-denied-")
            try {
                val document = root.resolve("snapshot")
                Files.writeString(document, "previous")
                val permissions = Files.getPosixFilePermissions(root)
                assertFalse(UserDocumentFiles().write(document, "new") { false })
                assertEquals("previous", Files.readString(document))
                assertEquals(permissions, Files.getPosixFilePermissions(root))
                Files.list(root).use { assertEquals(listOf(document), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun overwriteKeepsTheReplacedDocumentsPermissions() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-permissions-")
            try {
                val document = root.resolve(".sdkmanrc")
                Files.writeString(document, "previous")
                for (mode in listOf("rw-r--r--", "rw-rw-r--", "rw-r-----")) {
                    val permissions = PosixFilePermissions.fromString(mode)
                    Files.setPosixFilePermissions(document, permissions)

                    assertTrue(UserDocumentFiles().write(document, "content $mode") { true })

                    assertEquals("content $mode", Files.readString(document))
                    assertEquals(permissions, Files.getPosixFilePermissions(document), "Overwrite changed $mode")
                }
                Files.list(root).use { assertEquals(listOf(document), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun overwriteSucceedsForReadOnlyFilesAndPreservesPosixPermissions() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-readonly-")
            try {
                val document = root.resolve(".sdkmanrc")
                Files.writeString(document, "initial")
                for (mode in listOf("r--r--r--", "r--------")) {
                    val permissions = PosixFilePermissions.fromString(mode)
                    Files.setPosixFilePermissions(document, permissions)

                    assertTrue(UserDocumentFiles().write(document, "updated $mode") { true })

                    assertEquals("updated $mode", Files.readString(document))
                    assertEquals(permissions, Files.getPosixFilePermissions(document), "Overwrite changed read-only mode $mode")
                }
                Files.list(root).use { assertEquals(listOf(document), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun newExportGetsTheDefaultPermissionsOfAnOrdinaryFile() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-new-permissions-")
            try {
                val reference = Files.createFile(root.resolve("reference"))
                val document = root.resolve("snapshot")

                assertTrue(UserDocumentFiles().write(document, "fresh") { error("A new file needs no overwrite confirmation") })

                assertEquals("fresh", Files.readString(document))
                assertEquals(Files.getPosixFilePermissions(reference), Files.getPosixFilePermissions(document))
                Files.list(root).use { assertEquals(setOf(reference, document), it.toList().toSet()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun failedAtomicMoveRetainsOldBytesAndCleansTemporaryFile() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-failure-")
            try {
                val document = root.resolve("snapshot")
                Files.writeString(document, "previous")
                val files = UserDocumentFiles(move = { _, _ -> throw java.io.IOException("fixture failure") })
                assertFailsWith<java.io.IOException> { files.write(document, "new") { true } }
                assertEquals("previous", Files.readString(document))
                Files.list(root).use { assertEquals(listOf(document), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun changedDestinationDuringConfirmationIsNotOverwritten() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-changed-")
            try {
                val document = root.resolve("snapshot")
                Files.writeString(document, "previous")
                assertFailsWith<IllegalStateException> {
                    UserDocumentFiles().write(document, "new") {
                        Files.writeString(document, "changed by another writer")
                        true
                    }
                }
                assertEquals("changed by another writer", Files.readString(document))
                Files.list(root).use { assertEquals(listOf(document), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancellationDuringConfirmationDoesNotWrite() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-cancelled-")
            try {
                val document = root.resolve("snapshot")
                Files.writeString(document, "previous")
                assertFailsWith<CancellationException> {
                    UserDocumentFiles().write(document, "new") { throw CancellationException("fixture cancellation") }
                }
                assertEquals("previous", Files.readString(document))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun alreadyCancelledWriteStopsBeforeConfirmOverwriteIsCalled() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-precancel-")
            try {
                val document = root.resolve("snapshot")
                Files.writeString(document, "previous")
                var confirmCalled = false
                var caughtCancellation = false
                val job =
                    launch {
                        currentCoroutineContext().cancel()
                        try {
                            UserDocumentFiles().write(document, "new") {
                                confirmCalled = true
                                true
                            }
                        } catch (cancelled: CancellationException) {
                            caughtCancellation = true
                            throw cancelled
                        }
                    }
                job.join()
                assertTrue(caughtCancellation, "Expected CancellationException before confirmOverwrite")
                assertFalse(confirmCalled, "confirmOverwrite must not run when coroutine is already cancelled")
                assertEquals("previous", Files.readString(document))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun exportRejectsLeafLinksWithoutChangingTheirTargets() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-write-link-")
            try {
                val external = root.resolve("external")
                Files.writeString(external, "external fixture")
                val link = root.resolve("snapshot")
                Files.createSymbolicLink(link, external)
                assertFailsWith<IllegalStateException> { UserDocumentFiles().write(link, "new") { true } }
                assertEquals("external fixture", Files.readString(external))
                Unit
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cleanupFailureDoesNotMaskPrimaryMoveExceptionOrCancellation() =
        runBlocking {
            val root = operationTestDirectory("zephyr-selected-cleanup-")
            try {
                val document = root.resolve("snapshot")
                val moveFailureFiles =
                    UserDocumentFiles(
                        move = { _, _ -> throw java.io.IOException("primary move failure") },
                        deleteTemporary = { throw java.io.IOException("cleanup failure") },
                    )
                val ioFailure = assertFailsWith<java.io.IOException> { moveFailureFiles.write(document, "new") { true } }
                assertEquals("primary move failure", ioFailure.message)
                assertEquals(listOf("cleanup failure"), ioFailure.suppressed.map { it.message })

                val cancelFailureFiles =
                    UserDocumentFiles(
                        move = { _, _ -> throw CancellationException("cancelled move") },
                        deleteTemporary = { throw java.io.IOException("cleanup failure") },
                    )
                val cancelFailure = assertFailsWith<CancellationException> { cancelFailureFiles.write(document, "new") { true } }
                assertEquals("cancelled move", cancelFailure.message)
                assertEquals(listOf("cleanup failure"), cancelFailure.suppressed.map { it.message })
            } finally {
                root.toFile().deleteRecursively()
            }
        }
}
