package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JvmTerminalLauncherTest {
    @Test
    fun activationValuesStayOutOfTheShellScript() {
        var started: ProcessBuilder? = null
        val launcher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(File("/bin/true")),
                bash = File("/bin/true"),
                processStarter = { started = it },
                sdkmanHomeValidator = { null },
            )

        val result =
            launcher.launch(
                sdkmanHome = "/tmp/sdkman home",
                candidate = "java",
                version = "21.0.5-tem",
            )

        assertTrue(result.launched)
        val process = requireNotNull(started)
        val command = process.command()
        assertFalse(command.last().contains("21.0.5-tem"))
        assertEquals("java", process.environment()["ZEPHYR_SDKMAN_CANDIDATE"])
        assertEquals("21.0.5-tem", process.environment()["ZEPHYR_SDKMAN_VERSION"])
    }

    @Test
    fun rejectsControlCharactersBeforeStartingAProcess() {
        var started = false
        val launcher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(File("/bin/true")),
                bash = File("/bin/true"),
                processStarter = { started = true },
                sdkmanHomeValidator = { null },
            )

        val result = launcher.launch("/tmp/sdkman", "java\ninvalid", "21")

        assertFalse(result.launched)
        assertFalse(started)
    }

    @Test
    fun terminalFamiliesUseTheirSupportedCommandSeparator() {
        assertEquals("--", terminalCommand(File("/usr/bin/ptyxis"), File("/bin/bash"))[1])
        assertEquals("-e", terminalCommand(File("/usr/bin/alacritty"), File("/bin/bash"))[1])
        assertEquals("/bin/bash", terminalCommand(File("/usr/bin/kitty"), File("/bin/bash"))[1])
    }

    @Test
    fun workspaceTerminalUsesProjectDirectoryAndEnvironmentOnlyWithoutChangingDefaults() {
        val project = Files.createTempDirectory("zephyr-terminal-project-")
        try {
            var started: ProcessBuilder? = null
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(File("/bin/true")),
                    bash = File("/bin/true"),
                    processStarter = { started = it },
                    sdkmanHomeValidator = { null },
                )

            val result =
                launcher.launchWorkspace(
                    sdkmanHome = "/tmp/sdkman home",
                    workingDirectory = project.toString(),
                    targets =
                        listOf(
                            InstallTarget("java", "21.0.5-tem"),
                            InstallTarget("gradle", "9.0"),
                        ),
                )

            assertTrue(result.launched)
            val process = requireNotNull(started)
            assertEquals(project.toRealPath().toFile(), process.directory())
            assertEquals("2", process.environment()["ZEPHYR_SDKMAN_TARGET_COUNT"])
            assertEquals("java", process.environment()["ZEPHYR_SDKMAN_CANDIDATE_0"])
            assertEquals("21.0.5-tem", process.environment()["ZEPHYR_SDKMAN_VERSION_0"])
            assertEquals("gradle", process.environment()["ZEPHYR_SDKMAN_CANDIDATE_1"])
            val script = process.command().last()
            assertFalse(script.contains("21.0.5-tem"))
            assertFalse(script.contains("gradle"))
            assertFalse(script.contains("sdk default"))
            assertTrue(script.contains("sdk use"))
        } finally {
            project.toFile().deleteRecursively()
        }
    }

    @Test
    fun workspaceTerminalRejectsSymlinkedProjectDirectory() {
        val root = Files.createTempDirectory("zephyr-terminal-link-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            val link = root.resolve("linked-project")
            Files.createSymbolicLink(link, project)
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(File("/bin/true")),
                    bash = File("/bin/true"),
                    processStarter = { started = true },
                )

            val result =
                launcher.launchWorkspace(
                    "/tmp/sdkman",
                    link.toString(),
                    listOf(InstallTarget("java", "21-tem")),
                )

            assertFalse(result.launched)
            assertFalse(started)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun launchRedactsPathsFromFailureMessagesAndDoesNotSwallowErrors() {
        val failingLauncher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(File("/bin/true")),
                bash = File("/bin/true"),
                processStarter = { throw java.io.IOException("Failed in /home/alice/secret-project") },
                sdkmanHomeValidator = { null },
            )
        val result = failingLauncher.launch("/tmp/sdkman", "java", "21.0.5-tem")
        assertFalse(result.launched)
        assertFalse(result.message.contains("/home/alice"), result.message)
        assertTrue(result.message.contains("<redacted-path>"), result.message)

        val errorLauncher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(File("/bin/true")),
                bash = File("/bin/true"),
                processStarter = { throw AssertionError("fatal terminal error") },
                sdkmanHomeValidator = { null },
            )
        kotlin.test.assertFailsWith<AssertionError> {
            errorLauncher.launch("/tmp/sdkman", "java", "21.0.5-tem")
        }
    }

    @Test
    fun defaultValidatorRejectsUnvalidatedAndSymlinkedSdkmanHomesBeforeStartingProcess() {
        val root = Files.createTempDirectory("zephyr-terminal-sdkman-validation-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(File("/bin/true")),
                    bash = File("/bin/true"),
                    processStarter = { started = true },
                )

            // Missing SDKMAN home is rejected for both launch() and launchWorkspace().
            val missingHome = root.resolve("missing-sdkman").toString()
            assertFalse(launcher.launch(missingHome, "java", "21.0.5-tem").launched)
            assertFalse(
                launcher
                    .launchWorkspace(
                        missingHome,
                        project.toString(),
                        listOf(InstallTarget("java", "21.0.5-tem")),
                    ).launched,
            )
            assertFalse(started)

            // Symlinked src/*.sh inside SDKMAN home is rejected for both launch() and launchWorkspace().
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            Files.createDirectory(sdkmanHome.resolve("bin"))
            Files.writeString(sdkmanHome.resolve("bin/sdkman-init.sh"), "# init\n")
            Files.createDirectory(sdkmanHome.resolve("src"))
            val outsideScript = Files.writeString(root.resolve("outside.sh"), "echo pwned\n")
            val srcLink = sdkmanHome.resolve("src/sdkman-main.sh")
            Files.createSymbolicLink(srcLink, outsideScript)

            assertFalse(launcher.launch(sdkmanHome.toString(), "java", "21.0.5-tem").launched)
            assertFalse(
                launcher
                    .launchWorkspace(
                        sdkmanHome.toString(),
                        project.toString(),
                        listOf(InstallTarget("java", "21.0.5-tem")),
                    ).launched,
            )
            assertFalse(started)

            // Valid SDKMAN home passes the default validator.
            Files.delete(srcLink)
            Files.writeString(srcLink, "# safe\n")
            assertTrue(launcher.launch(sdkmanHome.toString(), "java", "21.0.5-tem").launched)
            assertTrue(started)
            started = false
            assertTrue(
                launcher
                    .launchWorkspace(
                        sdkmanHome.toString(),
                        project.toString(),
                        listOf(InstallTarget("java", "21.0.5-tem")),
                    ).launched,
            )
            assertTrue(started)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun asyncLaunchMethodsUseInjectedIoDispatcher() =
        runTest {
            val project = Files.createTempDirectory("zephyr-terminal-async-")
            try {
                val ioDispatcher = StandardTestDispatcher(testScheduler)
                var starts = 0
                val launcher =
                    JvmTerminalLauncher(
                        terminalCandidates = listOf(File("/bin/true")),
                        bash = File("/bin/true"),
                        processStarter = { starts++ },
                        sdkmanHomeValidator = { null },
                        ioDispatcher = ioDispatcher,
                    )

                val singleResult = launcher.launchAsync("/tmp/sdkman", "java", "21.0.5-tem")
                val workspaceResult =
                    launcher.launchWorkspaceAsync(
                        sdkmanHome = "/tmp/sdkman",
                        workingDirectory = project.toString(),
                        targets = listOf(InstallTarget("java", "21.0.5-tem")),
                    )

                assertTrue(singleResult.launched)
                assertTrue(workspaceResult.launched)
                assertEquals(2, starts)
            } finally {
                project.toFile().deleteRecursively()
            }
        }
}
