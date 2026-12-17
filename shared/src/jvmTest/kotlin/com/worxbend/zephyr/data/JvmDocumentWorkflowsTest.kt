package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.portablePreferences
import com.worxbend.zephyr.storage.UserDocumentFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmDocumentWorkflowsTest {
    private val snapshot =
        EnvironmentSnapshot(capturedAtEpochMillis = 42, candidates = listOf(SnapshotCandidate("java", "21-tem", listOf("21-tem"))))
    private val preferences = AppSettings().portablePreferences()
    private val targets = listOf(InstallTarget("java", "21-tem"))

    @Test
    fun allServicesRoundTripUsingInjectedDialogsAndRealFiles() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-roundtrip-")
            try {
                val path = root.resolve(".sdkmanrc")
                val dialogs = MemoryDialogs(path)
                val snapshotService = JvmEnvironmentSnapshotService(dialogs)
                assertEquals(path.fileName.toString(), snapshotService.chooseAndWrite(snapshot)?.fileName)
                assertEquals(snapshot, snapshotService.chooseAndRead())
                val preferencesService = JvmPortablePreferencesService(dialogs)
                assertEquals(path.fileName.toString(), preferencesService.chooseAndWrite(preferences))
                assertEquals(preferences, preferencesService.chooseAndRead())
                val projectService = JvmProjectToolchainService(dialogs)
                assertEquals(path.fileName.toString(), projectService.chooseAndWrite(targets)?.fileName)
                assertEquals(targets, projectService.chooseAndRead()?.targets)
                assertEquals(targets, projectService.chooseWorkspace()?.targets)
                assertEquals(2, dialogs.confirmations)
                Files.list(root).use { assertEquals(listOf(path), it.toList()) }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancelledChoosersReturnNullAndDoNotCreateDocuments() =
        runBlocking {
            val dialogs = MemoryDialogs(null)
            workflows(dialogs).forEach { workflow ->
                assertEquals(null, workflow.read(), workflow.name)
                assertEquals(null, workflow.write(), workflow.name)
            }
            assertEquals(null, JvmProjectToolchainService(dialogs).chooseWorkspace())
            assertEquals(0, dialogs.confirmations)
        }

    @Test
    fun allServicesRespectDeniedOverwrite() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-overwrite-")
            try {
                val path = root.resolve(".sdkmanrc")
                Files.writeString(path, "previous bytes")
                val dialogs = MemoryDialogs(path, approved = false)
                workflows(dialogs).forEach { workflow ->
                    assertEquals(null, workflow.write(), workflow.name)
                    assertEquals("previous bytes", Files.readString(path), workflow.name)
                }
                assertEquals(3, dialogs.confirmations)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun allServicesRejectOversizedImports() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-large-")
            try {
                val path = root.resolve(".sdkmanrc")
                Files.writeString(path, "\n".repeat(1_048_577))
                workflows(MemoryDialogs(path)).forEach { workflow ->
                    val failure = assertFailsWith<IllegalStateException> { workflow.read() }
                    assertTrue("safety limit" in failure.message.orEmpty(), workflow.name)
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun allServicesPropagateFailedAtomicExportsWithoutTruncation() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-export-failure-")
            try {
                val path = root.resolve(".sdkmanrc")
                Files.writeString(path, "previous bytes")
                val files = UserDocumentFiles(move = { _, _ -> throw java.io.IOException("fixture move failure") })
                workflows(MemoryDialogs(path), files).forEach { workflow ->
                    assertFailsWith<java.io.IOException> { workflow.write() }
                    assertEquals("previous bytes", Files.readString(path), workflow.name)
                    Files.list(root).use { assertEquals(listOf(path), it.toList()) }
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancellationDuringSaveDialogStopsBeforeOverwriteConfirmationOrWrite() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-cancel-save-")
            try {
                val path = root.resolve(".sdkmanrc")
                Files.writeString(path, "previous bytes")
                val services =
                    listOf<Pair<String, suspend (DocumentDialogs) -> Any?>>(
                        "snapshot" to { dialogs -> JvmEnvironmentSnapshotService(dialogs).chooseAndWrite(snapshot) },
                        "preferences" to { dialogs -> JvmPortablePreferencesService(dialogs).chooseAndWrite(preferences) },
                        "project" to { dialogs -> JvmProjectToolchainService(dialogs).chooseAndWrite(targets) },
                    )
                for ((name, writeAction) in services) {
                    val dialogs = BlockingDialogs(path)
                    val deferred = async { writeAction(dialogs) }
                    dialogs.entered.await()
                    deferred.cancel()
                    dialogs.release.complete(Unit)
                    assertFailsWith<CancellationException>(name) { deferred.await() }
                    assertEquals(0, dialogs.confirmations, "$name should not prompt overwrite after cancellation")
                    assertEquals("previous bytes", Files.readString(path), name)
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cancellationDuringOpenDialogStopsBeforeReadingTheSelection() =
        runBlocking {
            val root = operationTestDirectory("zephyr-document-cancel-open-")
            try {
                val path = root.resolve(".sdkmanrc")
                Files.writeString(path, "java=21-tem\n")
                val services =
                    listOf<Pair<String, suspend (DocumentDialogs) -> Any?>>(
                        "snapshot" to { dialogs -> JvmEnvironmentSnapshotService(dialogs).chooseAndRead() },
                        "preferences" to { dialogs -> JvmPortablePreferencesService(dialogs).chooseAndRead() },
                        "project" to { dialogs -> JvmProjectToolchainService(dialogs).chooseAndRead() },
                        "workspace" to { dialogs -> JvmProjectToolchainService(dialogs).chooseWorkspace() },
                    )
                for ((name, readAction) in services) {
                    val selection = WatchedSelection(path)
                    val dialogs = BlockingDialogs(selection)
                    val deferred = async { readAction(dialogs) }
                    dialogs.entered.await()
                    deferred.cancel()
                    dialogs.release.complete(Unit)
                    assertFailsWith<CancellationException>(name) { deferred.await() }
                    assertFalse(selection.used, "$name must not validate or read the selection after cancellation")
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    private fun workflows(
        dialogs: DocumentDialogs,
        files: UserDocumentFiles = UserDocumentFiles(),
    ): List<Workflow> {
        val snapshots = JvmEnvironmentSnapshotService(dialogs, files)
        val portable = JvmPortablePreferencesService(dialogs, files)
        val project = JvmProjectToolchainService(dialogs, files)
        return listOf(
            Workflow("snapshot", { snapshots.chooseAndRead() }, { snapshots.chooseAndWrite(snapshot) }),
            Workflow("preferences", { portable.chooseAndRead() }, { portable.chooseAndWrite(preferences) }),
            Workflow("project", { project.chooseAndRead() }, { project.chooseAndWrite(targets) }),
        )
    }

    private data class Workflow(
        val name: String,
        val read: suspend () -> Any?,
        val write: suspend () -> Any?,
    )

    /** Holds either dialog open until released, so cancellation lands after the user has chosen [selection]. */
    private class BlockingDialogs(
        private val selection: Path,
    ) : DocumentDialogs {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        @Volatile
        var confirmations = 0
            private set

        override fun chooseOpen(
            title: String,
            extension: String,
        ): Path = holdUntilReleased()

        override fun chooseSave(
            title: String,
            suggestedName: String,
            extension: String,
        ): Path = holdUntilReleased()

        override fun confirmOverwrite(path: Path): Boolean {
            confirmations++
            return true
        }

        private fun holdUntilReleased(): Path {
            entered.complete(Unit)
            runBlocking { release.await() }
            return selection
        }
    }

    /** Records whether a service starts resolving, validating or opening the chosen path. */
    private class WatchedSelection(
        private val delegate: Path,
    ) : Path by delegate {
        @Volatile
        var used = false
            private set

        override fun isAbsolute(): Boolean = delegate.isAbsolute.also { used = true }

        override fun toAbsolutePath(): Path = delegate.toAbsolutePath().also { used = true }

        override fun getFileSystem(): FileSystem = delegate.fileSystem.also { used = true }
    }

    private class MemoryDialogs(
        private val selected: Path?,
        private val approved: Boolean = true,
    ) : DocumentDialogs {
        var confirmations = 0

        override fun chooseOpen(
            title: String,
            extension: String,
        ) = selected

        override fun chooseSave(
            title: String,
            suggestedName: String,
            extension: String,
        ) = selected

        override fun confirmOverwrite(path: Path): Boolean {
            confirmations++
            return approved
        }
    }
}
