package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.testScratchDirectory
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JvmProjectToolchainServiceTest {
    @Test
    fun reloadsPinnedSdkmanRcFromCanonicalProjectDirectory() =
        runBlocking {
            val root = testScratchDirectory("zephyr-workspace-")
            try {
                val project = Files.createDirectory(root.resolve("backend"))
                val sdkmanRc = project.resolve(".sdkmanrc")
                Files.writeString(sdkmanRc, "java=21-tem\ngradle=9.0\n")
                val reference = ProjectWorkspaceReference(sdkmanRc.toString(), "Backend")

                val document = JvmProjectToolchainService().readWorkspace(reference)

                assertEquals(project.toRealPath().toString(), document.projectDirectory)
                assertEquals(project.fileName.toString(), document.reference.displayName)
                assertEquals(
                    listOf(InstallTarget("java", "21-tem"), InstallTarget("gradle", "9.0")),
                    document.targets,
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsSymlinkedOrMisnamedWorkspaceFiles() =
        runBlocking {
            val root = testScratchDirectory("zephyr-workspace-unsafe-")
            try {
                val project = Files.createDirectory(root.resolve("project"))
                val real = project.resolve("toolchain")
                Files.writeString(real, "java=21-tem\n")
                val linked = project.resolve(".sdkmanrc")
                Files.createSymbolicLink(linked, real)
                val misnamed = project.resolve("sdkmanrc.txt")
                Files.writeString(misnamed, "java=21-tem\n")
                val service = JvmProjectToolchainService()

                assertFailsWith<IllegalArgumentException> {
                    service.readWorkspace(ProjectWorkspaceReference(linked.toString(), "Linked"))
                }
                assertFailsWith<IllegalArgumentException> {
                    service.readWorkspace(ProjectWorkspaceReference(misnamed.toString(), "Misnamed"))
                }
                Unit
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun convertsInvalidPathExceptionToIllegalArgumentException() =
        runBlocking {
            val service =
                JvmProjectToolchainService(
                    parsePath = { raw -> throw InvalidPathException(raw, "Illegal character") },
                )
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    service.readWorkspace(ProjectWorkspaceReference("invalid:path/.sdkmanrc", "Broken"))
                }
            assertEquals("Project workspace path is not a valid filesystem path.", failure.message)
        }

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
                        error("Save dialog must not open for invalid .sdkmanrc targets.")
                    }

                    override fun confirmOverwrite(path: Path): Boolean = false
                }
            val service = JvmProjectToolchainService(dialogs)

            assertFailsWith<IllegalArgumentException> {
                service.chooseAndWrite(listOf(InstallTarget("java", "invalid version!")))
            }
            assertEquals(0, saveDialogCalls)
        }

    @Test
    fun chooseAndWriteCountsDeduplicatedExportedTargets() =
        runBlocking {
            val root = testScratchDirectory("zephyr-sdkmanrc-dedup-")
            try {
                val destination = root.resolve(".sdkmanrc")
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
                val service = JvmProjectToolchainService(dialogs)
                val result =
                    requireNotNull(
                        service.chooseAndWrite(
                            listOf(
                                InstallTarget("java", "21-tem"),
                                InstallTarget("java", "17-tem"),
                                InstallTarget("gradle", "8.14"),
                            ),
                        ),
                    )
                assertEquals(".sdkmanrc", result.fileName)
                assertEquals(2, result.exportedTargets)
                assertEquals(
                    listOf(InstallTarget("gradle", "8.14"), InstallTarget("java", "21-tem")),
                    parseSdkmanRc(".sdkmanrc", Files.readString(destination)).targets,
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsRelativeWorkspacePathsBeforeNormalization() =
        runBlocking {
            val service = JvmProjectToolchainService()
            listOf(".sdkmanrc", "sub/.sdkmanrc", "../.sdkmanrc").forEach { relativePath ->
                val directFailure =
                    assertFailsWith<IllegalArgumentException> {
                        validateWorkspacePath(Path.of(relativePath))
                    }
                kotlin.test.assertTrue(
                    directFailure.message.orEmpty().contains("absolute", ignoreCase = true),
                    "Unexpected message for '$relativePath': ${directFailure.message}",
                )

                val serviceFailure =
                    assertFailsWith<IllegalArgumentException> {
                        service.readWorkspace(ProjectWorkspaceReference(relativePath, "Relative"))
                    }
                kotlin.test.assertTrue(
                    serviceFailure.message.orEmpty().contains("absolute", ignoreCase = true),
                    "Unexpected message for '$relativePath': ${serviceFailure.message}",
                )
            }
        }
}
