package com.worxbend.zephyr.data

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JvmEnvironmentSnapshotServiceTest {
    @Test
    fun chooseAndWriteValidatesPayloadBeforeOpeningSaveDialog() =
        runBlocking {
            var saveDialogCalls = 0
            val dialogs =
                object : DocumentDialogs {
                    override fun chooseOpen(
                        title: String,
                        extension: String,
                    ): Path? = null

                    override fun chooseSave(
                        title: String,
                        suggestedName: String,
                        extension: String,
                    ): Path {
                        saveDialogCalls++
                        error("Save dialog must not open for invalid snapshots.")
                    }

                    override fun confirmOverwrite(path: Path): Boolean = false
                }
            val service = JvmEnvironmentSnapshotService(dialogs)
            val invalidSnapshot =
                EnvironmentSnapshot(
                    capturedAtEpochMillis = 42L,
                    candidates =
                        listOf(
                            SnapshotCandidate("java", "21-tem", listOf("17-tem")),
                        ),
                )

            assertFailsWith<IllegalArgumentException> { service.chooseAndWrite(invalidSnapshot) }
            assertEquals(0, saveDialogCalls)
        }

    @Test
    fun chooseAndWriteCountsDeduplicatedExportedVersions() =
        runBlocking {
            val root = operationTestDirectory("zephyr-snapshot-dedup-")
            try {
                val destination = root.resolve("environment.zephyr-snapshot")
                val dialogs =
                    object : DocumentDialogs {
                        override fun chooseOpen(
                            title: String,
                            extension: String,
                        ): Path? = null

                        override fun chooseSave(
                            title: String,
                            suggestedName: String,
                            extension: String,
                        ): Path = destination

                        override fun confirmOverwrite(path: Path): Boolean = true
                    }
                val service = JvmEnvironmentSnapshotService(dialogs)
                val snapshot =
                    EnvironmentSnapshot(
                        capturedAtEpochMillis = 42L,
                        candidates =
                            listOf(
                                SnapshotCandidate("java", "21-tem", listOf("21-tem", "21-tem", "17-tem")),
                                SnapshotCandidate("gradle", null, listOf("8.14", "8.14")),
                            ),
                    )

                val result = requireNotNull(service.chooseAndWrite(snapshot))
                assertEquals("environment.zephyr-snapshot", result.fileName)
                assertEquals(2, result.candidateCount)
                assertEquals(3, result.versionCount)

                val parsed = parseEnvironmentSnapshot(Files.readString(destination))
                assertEquals(3, parsed.candidates.sumOf { it.installedVersions.size })
            } finally {
                root.toFile().deleteRecursively()
            }
        }
}
