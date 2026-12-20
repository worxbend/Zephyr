package com.worxbend.zephyr.storage

import com.worxbend.zephyr.data.operationTestDirectory
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AtomicDocumentStoreTest {
    @Test
    fun replacesCompleteDocumentWithOwnerOnlyPermissionsAndNoTemporaryResidue() {
        val directory = operationTestDirectory("zephyr-atomic-document-")
        try {
            val path = directory.resolve("journal")
            val store = AtomicDocumentStore(path)
            assertEquals(null, store.read())
            store.replace("first")
            store.replace("second")
            assertEquals("second", store.read())
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(path))
            Files.list(directory).use { assertEquals(listOf(path), it.toList()) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectedOversizeReplacementPreservesOldBytesAndCleansTemporaryFile() {
        val directory = operationTestDirectory("zephyr-rejected-document-")
        try {
            val path = directory.resolve("journal")
            val store = AtomicDocumentStore(path)
            store.replace("old evidence")
            val bytes = Files.readAllBytes(path)
            assertFailsWith<IllegalStateException> { store.replace("x".repeat(8 * 1_024 * 1_024 + 1)) }
            assertContentEquals(bytes, Files.readAllBytes(path))
            Files.list(directory).use { assertEquals(listOf(path), it.toList()) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun replacementReplacesLeafSymlinkWithoutFollowingItsTarget() {
        val directory = operationTestDirectory("zephyr-leaf-replacement-")
        try {
            val external = directory.resolve("external")
            Files.writeString(external, "external evidence")
            val path = directory.resolve("journal")
            Files.createSymbolicLink(path, external)
            val store = AtomicDocumentStore(path)
            assertFailsWith<IllegalStateException> { store.read() }
            store.replace("app document")
            assertFalse(Files.isSymbolicLink(path))
            assertEquals("app document", store.read())
            assertEquals("external evidence", Files.readString(external))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkDirectoryBeforeCreatingTemporaryFiles() {
        val directory = operationTestDirectory("zephyr-directory-replacement-")
        try {
            val external = directory.resolve("external")
            Files.createDirectory(external)
            val alias = directory.resolve("alias")
            Files.createSymbolicLink(alias, external)
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(alias.resolve("journal")).replace("new") }
            Files.list(external).use { assertTrue(it.toList().isEmpty()) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun readRejectsSymlinkParentDirectoryAndNestedMissingSubdirUnderSymlink() {
        val directory = operationTestDirectory("zephyr-read-symlink-parent-")
        try {
            val external = Files.createDirectory(directory.resolve("external"))
            Files.writeString(external.resolve("journal"), "external content")
            val alias = directory.resolve("alias")
            Files.createSymbolicLink(alias, external)

            assertFailsWith<IllegalStateException> { AtomicDocumentStore(alias.resolve("journal")).read() }
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(alias.resolve("missing")).read() }
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(alias.resolve("nested/state/journal")).read() }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun replaceRejectsNestedMissingSubdirUnderSymlinkWithoutMutatingTarget() {
        val directory = operationTestDirectory("zephyr-nested-symlink-parent-")
        try {
            val external = Files.createDirectory(directory.resolve("external"))
            val alias = directory.resolve("alias")
            Files.createSymbolicLink(alias, external)

            assertFailsWith<IllegalStateException> {
                AtomicDocumentStore(alias.resolve("nested/state/journal")).replace("new")
            }
            Files.list(external).use { assertTrue(it.toList().isEmpty()) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun readAndReplaceToleratePreExistingAncestorSymlink() {
        val directory = operationTestDirectory("zephyr-ancestor-symlink-")
        try {
            val realHome = Files.createDirectories(directory.resolve("var-home/alice"))
            val linkedHome = directory.resolve("home")
            Files.createSymbolicLink(linkedHome, directory.resolve("var-home"))

            val destination = linkedHome.resolve("alice/.local/state/zephyr/journal")
            val store = AtomicDocumentStore(destination)
            assertEquals(null, store.read())

            store.replace("persisted")
            assertEquals("persisted", store.read())
            assertEquals("persisted", Files.readString(realHome.resolve(".local/state/zephyr/journal")))
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                Files.getPosixFilePermissions(realHome.resolve(".local/state/zephyr")),
            )
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun oversizedReplacementFailsBeforeCreatingMissingParentDirectories() {
        val directory = operationTestDirectory("zephyr-oversize-nodir-")
        try {
            val missingParent = directory.resolve("nested/state")
            val store = AtomicDocumentStore(missingParent.resolve("journal"))
            assertFailsWith<IllegalStateException> { store.replace("x".repeat(8 * 1_024 * 1_024 + 1)) }
            assertFalse(Files.exists(directory.resolve("nested")))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun cleanupFailureIsAddedAsSuppressedAndDoesNotMaskPrimaryException() {
        val directory = operationTestDirectory("zephyr-cleanup-suppressed-")
        try {
            val path = directory.resolve("journal")
            val store =
                AtomicDocumentStore(
                    destination = path,
                    move = { _, _ -> throw IOException("primary move failure") },
                    deleteTemporary = { throw IOException("cleanup failure") },
                )
            val failure = assertFailsWith<IOException> { store.replace("payload") }
            assertEquals("primary move failure", failure.message)
            assertEquals(listOf("cleanup failure"), failure.suppressed.map { it.message })
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun prepareParentDirectoryReturnsCanonicalRealPathForExistingDirectoryUnderAncestorSymlink() {
        val directory = operationTestDirectory("zephyr-prepare-real-path-")
        try {
            val realDir = Files.createDirectories(directory.resolve("var-home/alice/existing"))
            val linkedHome = directory.resolve("home")
            Files.createSymbolicLink(linkedHome, directory.resolve("var-home"))

            val resolved = prepareParentDirectory(linkedHome.resolve("alice/existing"))
            assertEquals(realDir.toRealPath(), resolved)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun deleteTemporaryFileSafelySuppressesDistinctThrowableGuardsSelfSuppressionAndRethrowsFatalThrowable() {
        val directory = operationTestDirectory("zephyr-delete-temp-safely-")
        try {
            val temporary = directory.resolve("temp.tmp")

            val primary = IOException("primary failure")
            val cleanupError = AssertionError("cleanup error")
            deleteTemporaryFileSafely(temporary, primary) { throw cleanupError }
            assertEquals(listOf(cleanupError), primary.suppressed.toList())

            val shared = IOException("shared failure")
            deleteTemporaryFileSafely(temporary, shared) { throw shared }
            assertTrue(shared.suppressed.isEmpty())

            deleteTemporaryFileSafely(temporary, primaryFailure = null) { throw IOException("logged cleanup exception") }

            val fatalCleanup = AssertionError("fatal cleanup error")
            val thrownError =
                assertFailsWith<AssertionError> {
                    deleteTemporaryFileSafely(temporary, primaryFailure = null) { throw fatalCleanup }
                }
            assertSame(fatalCleanup, thrownError)

            val cancelledCleanup = CancellationException("cancelled cleanup")
            val thrownCancel =
                assertFailsWith<CancellationException> {
                    deleteTemporaryFileSafely(temporary, primaryFailure = null) { throw cancelledCleanup }
                }
            assertSame(cancelledCleanup, thrownCancel)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun successfulMoveDoesNotInvokeDeleteTemporary() {
        val directory = operationTestDirectory("zephyr-skip-delete-after-move-")
        try {
            val path = directory.resolve("journal")
            var deleteInvocations = 0
            val store =
                AtomicDocumentStore(
                    destination = path,
                    deleteTemporary = { temporary ->
                        deleteInvocations += 1
                        Files.deleteIfExists(temporary)
                    },
                )
            store.replace("committed payload")
            assertEquals("committed payload", store.read())
            assertEquals(0, deleteInvocations)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun readAndResolveRejectRegularFileParentAndRegularFileAncestor() {
        val directory = operationTestDirectory("zephyr-regular-file-parent-")
        try {
            val fileAsDir = directory.resolve("not-a-directory")
            Files.writeString(fileAsDir, "blocking regular file")

            assertFailsWith<IllegalStateException> { AtomicDocumentStore(fileAsDir.resolve("journal")).read() }
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(fileAsDir.resolve("journal")).replace("payload") }
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(fileAsDir.resolve("nested/state/journal")).read() }
            assertFailsWith<IllegalStateException> { AtomicDocumentStore(fileAsDir.resolve("nested/state/journal")).replace("payload") }
            assertFailsWith<IllegalStateException> {
                resolveValidatedParentDirectory(fileAsDir.resolve("nested/state"), create = false)
            }
            assertEquals("blocking regular file", Files.readString(fileAsDir))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun enforcesCustomMaxBytesCeilingOnReadAndReplaceAndValidatesRange() {
        val directory = operationTestDirectory("zephyr-atomic-max-bytes-")
        try {
            val path = directory.resolve("bounded.txt")
            assertFailsWith<IllegalArgumentException> { AtomicDocumentStore(path, maxBytes = 0L) }
            assertFailsWith<IllegalArgumentException> { AtomicDocumentStore(path, maxBytes = -1L) }
            assertFailsWith<IllegalArgumentException> { AtomicDocumentStore(path, maxBytes = MAX_DOCUMENT_BYTES + 1L) }

            val store = AtomicDocumentStore(path, maxBytes = 16L)
            store.replace("0123456789abcdef")
            assertEquals("0123456789abcdef", store.read())

            // Oversized replacement fails before mutating existing content.
            assertFailsWith<IllegalStateException> { store.replace("0123456789abcdefX") }
            assertEquals("0123456789abcdef", store.read())

            // Oversized existing file is rejected by read().
            Files.writeString(path, "0123456789abcdefX")
            assertFailsWith<IllegalStateException> { store.read() }

            // Multi-byte UTF-8 boundary is enforced by byte count, not char count.
            val utf8Store = AtomicDocumentStore(directory.resolve("utf8.txt"), maxBytes = 3L)
            utf8Store.replace("✓")
            assertEquals("✓", utf8Store.read())
            assertFailsWith<IllegalStateException> { utf8Store.replace("✓a") }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun resolveXdgDirectoryRejectsControlCharactersAndFallsBack() {
        val fallback = Path.of("/home/tester/.local/state")
        listOf(
            "/var/tmp/state\nnext",
            "/var/tmp/state\rnext",
            "/var/tmp/state\u007Fnext",
            "/var/tmp/state\u0000next",
            "/var/tmp/state\u0085next",
        ).forEach { configured ->
            assertEquals(fallback, resolveXdgDirectory(configured, fallback))
        }
        assertEquals(Path.of("/var/tmp/xdg-state"), resolveXdgDirectory("/var/tmp/a/../xdg-state", fallback))
    }
}
