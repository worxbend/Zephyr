package com.worxbend.zephyr.data

import com.worxbend.zephyr.RecordingDispatcher
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.testScratchDirectory
import com.worxbend.zephyr.writeScratchExecutable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JvmTerminalLauncherTest {
    // Hermetic stand-in for terminal and bash binaries: executable, but never started because every
    // launcher below injects its process starter.
    private val fixtureDirectory = testScratchDirectory("zephyr-terminal-fixture-")
    private val executable: File = writeScratchExecutable(fixtureDirectory, "terminal-fixture", "exit 0").toFile()

    @AfterTest
    fun deleteExecutableFixture() {
        fixtureDirectory.toFile().deleteRecursively()
    }

    @Test
    fun activationValuesStayOutOfTheShellScript() {
        var started: ProcessBuilder? = null
        val launcher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(executable),
                bash = executable,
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
        assertEquals("/tmp/sdkman home", process.environment()["SDKMAN_DIR"])
        assertEquals("/tmp/sdkman home", process.environment()["ZEPHYR_SDKMAN_DIR"])
        assertEquals("java", process.environment()["ZEPHYR_SDKMAN_CANDIDATE"])
        assertEquals("21.0.5-tem", process.environment()["ZEPHYR_SDKMAN_VERSION"])
        assertDetachedStdio(process)
    }

    @Test
    fun rejectsControlCharactersBeforeStartingAProcess() {
        var started = false
        val launcher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(executable),
                bash = executable,
                processStarter = { started = true },
                sdkmanHomeValidator = { null },
            )

        val result = launcher.launch("/tmp/sdkman", "java\ninvalid", "21")

        assertFalse(result.launched)
        assertFalse(started)
    }

    @Test
    fun terminalFamiliesUseTheirSupportedCommandSeparator() {
        assertEquals("--", terminalCommand(File("/usr/bin/xdg-terminal-exec"), File("/bin/bash"))[1])
        assertEquals("--", workspaceTerminalCommand(File("/usr/bin/xdg-terminal-exec"), File("/bin/bash"))[1])
        assertEquals("--", terminalCommand(File("/usr/bin/gnome-terminal"), File("/bin/bash"))[1])
        assertEquals("--", workspaceTerminalCommand(File("/usr/bin/gnome-terminal"), File("/bin/bash"))[1])
        assertEquals("--", terminalCommand(File("/usr/bin/ptyxis"), File("/bin/bash"))[1])
        assertEquals("--", workspaceTerminalCommand(File("/usr/bin/ptyxis"), File("/bin/bash"))[1])
        assertEquals("-e", terminalCommand(File("/usr/bin/alacritty"), File("/bin/bash"))[1])
        assertEquals("-e", workspaceTerminalCommand(File("/usr/bin/alacritty"), File("/bin/bash"))[1])
        assertEquals("/bin/bash", terminalCommand(File("/usr/bin/kitty"), File("/bin/bash"))[1])
        assertEquals("/bin/bash", workspaceTerminalCommand(File("/usr/bin/kitty"), File("/bin/bash"))[1])
    }

    @Test
    fun workspaceTerminalUsesProjectDirectoryAndEnvironmentOnlyWithoutChangingDefaults() {
        val project = testScratchDirectory("zephyr-terminal-project-")
        try {
            var started: ProcessBuilder? = null
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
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
            assertEquals("/tmp/sdkman home", process.environment()["SDKMAN_DIR"])
            assertEquals("/tmp/sdkman home", process.environment()["ZEPHYR_SDKMAN_DIR"])
            assertEquals("2", process.environment()["ZEPHYR_SDKMAN_TARGET_COUNT"])
            assertEquals("java", process.environment()["ZEPHYR_SDKMAN_CANDIDATE_0"])
            assertEquals("21.0.5-tem", process.environment()["ZEPHYR_SDKMAN_VERSION_0"])
            assertEquals("gradle", process.environment()["ZEPHYR_SDKMAN_CANDIDATE_1"])
            val script = process.command().last()
            assertFalse(script.contains("21.0.5-tem"))
            assertFalse(script.contains("gradle"))
            assertFalse(script.contains("sdk default"))
            assertFalse(script.contains("sdkman-init.sh"))
            assertTrue(script.contains("_HOME="))
            assertTrue(script.contains("export PATH"))
            assertDetachedStdio(process)
        } finally {
            project.toFile().deleteRecursively()
        }
    }

    @Test
    fun workspaceTerminalRejectsSymlinkedProjectDirectory() {
        val root = testScratchDirectory("zephyr-terminal-link-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            val link = root.resolve("linked-project")
            Files.createSymbolicLink(link, project)
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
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
                terminalCandidates = listOf(executable),
                bash = executable,
                processStarter = { throw java.io.IOException("Failed in /home/alice/secret-project") },
                sdkmanHomeValidator = { null },
            )
        val result = failingLauncher.launch("/tmp/sdkman", "java", "21.0.5-tem")
        assertFalse(result.launched)
        assertFalse(result.message.contains("/home/alice"), result.message)
        assertTrue(result.message.contains("<redacted-path>"), result.message)

        val errorLauncher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(executable),
                bash = executable,
                processStarter = { throw AssertionError("fatal terminal error") },
                sdkmanHomeValidator = { null },
            )
        kotlin.test.assertFailsWith<AssertionError> {
            errorLauncher.launch("/tmp/sdkman", "java", "21.0.5-tem")
        }
    }

    @Test
    fun defaultValidatorRejectsUnvalidatedAndSymlinkedSdkmanHomesBeforeStartingProcess() {
        val root = testScratchDirectory("zephyr-terminal-sdkman-validation-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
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

            // Symlinked candidates directory inside SDKMAN home is rejected for both launch() and launchWorkspace().
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val outsideCandidates = Files.createDirectory(root.resolve("outside-candidates"))
            val candidatesLink = sdkmanHome.resolve("candidates")
            Files.createSymbolicLink(candidatesLink, outsideCandidates)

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

            // Valid standalone SDKMAN home with candidates/ but missing version directory is rejected.
            Files.delete(candidatesLink)
            Files.createDirectory(candidatesLink)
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

            // Valid standalone SDKMAN home with real candidate/version directories passes the default validator.
            Files.createDirectories(candidatesLink.resolve("java/21.0.5-tem/bin"))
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
    fun defaultValidatorRejectsSymlinkedCandidateVersionAndBinDirectoriesAndMissingVersions() {
        val root = testScratchDirectory("zephyr-terminal-target-validation-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            val outsideDir = Files.createDirectories(root.resolve("outside/21.0.5-tem/bin"))
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val candidatesDir = Files.createDirectory(sdkmanHome.resolve("candidates"))
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
                    processStarter = { started = true },
                )

            // Symlinked candidate directory is rejected.
            val linkedCandidate = candidatesDir.resolve("java")
            Files.createSymbolicLink(linkedCandidate, root.resolve("outside"))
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
            Files.delete(linkedCandidate)

            // Missing version directory is rejected even when candidate directory exists.
            val realCandidate = Files.createDirectory(linkedCandidate)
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

            // Symlinked version directory is rejected.
            val linkedVersion = realCandidate.resolve("21.0.5-tem")
            Files.createSymbolicLink(linkedVersion, root.resolve("outside/21.0.5-tem"))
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
            Files.delete(linkedVersion)

            // Symlinked bin entry inside a real version directory is rejected.
            val realVersion = Files.createDirectory(linkedVersion)
            val linkedBin = realVersion.resolve("bin")
            Files.createSymbolicLink(linkedBin, outsideDir)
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

            // Version directory without a bin subdirectory is accepted.
            Files.delete(linkedBin)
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
    fun activationScriptsHardenSymlinkChecksLocaleCasingAndDigitLeadingCandidateNames() {
        val realBash = File("/usr/bin/bash")
        assertTrue(realBash.canExecute(), "Expected /usr/bin/bash to be executable")
        val root = testScratchDirectory("zephyr-terminal-script-exec-")
        try {
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val candidatesDir = Files.createDirectory(sdkmanHome.resolve("candidates"))
            val digitVersionDir = Files.createDirectories(candidatesDir.resolve("7zip/24.09/bin"))
            val hyphenVersionDir = Files.createDirectories(candidatesDir.resolve("spring-boot/3.4.0/bin"))
            val envDumpShell =
                writeScratchExecutable(
                    root,
                    "dump-shell",
                    "printf 'PATH=%s\\n' \"\$PATH\"\nenv | grep '_HOME=' || true\n",
                ).toFile()

            // Single activation with digit-leading candidate name must succeed without exporting invalid identifier.
            val singleScript = terminalCommand(executable, realBash).last()
            assertFalse(singleScript.contains(" tr "), singleScript)
            assertTrue(singleScript.contains("LC_ALL=C; upper="), singleScript)
            assertTrue(singleScript.contains("[ ! -L \"\$SDKMAN_CANDIDATES_DIR/\$candidate\" ]"))
            assertTrue(singleScript.contains("[ ! -L \"\$candidate_dir/bin\" ] && [ -d \"\$candidate_dir/bin\" ]"))

            val singleProcess =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .apply {
                        environment()["SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "7zip"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "24.09"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val singleStdout = singleProcess.inputStream.bufferedReader().readText()
            val singleStderr = singleProcess.errorStream.bufferedReader().readText()
            assertEquals(0, singleProcess.waitFor(), "stderr=$singleStderr")
            assertTrue(singleStdout.contains("PATH=$digitVersionDir:"), singleStdout)
            assertFalse(singleStdout.contains("7ZIP_HOME="), singleStdout)
            assertFalse(singleStderr.contains("not a valid identifier"), singleStderr)

            // Workspace activation with both digit-leading and hyphenated candidates.
            val workspaceScript = workspaceTerminalCommand(executable, realBash).last()
            assertFalse(workspaceScript.contains(" tr "), workspaceScript)
            assertTrue(workspaceScript.contains("LC_ALL=C; upper="), workspaceScript)
            assertTrue(workspaceScript.contains("[ ! -L \"\$SDKMAN_CANDIDATES_DIR/\$candidate\" ]"))
            assertTrue(workspaceScript.contains("[ ! -L \"\$candidate_dir/bin\" ] && [ -d \"\$candidate_dir/bin\" ]"))

            val workspaceProcess =
                ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                    .apply {
                        environment()["SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "2"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "7zip"
                        environment()["ZEPHYR_SDKMAN_VERSION_0"] = "24.09"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_1"] = "spring-boot"
                        environment()["ZEPHYR_SDKMAN_VERSION_1"] = "3.4.0"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val workspaceStdout = workspaceProcess.inputStream.bufferedReader().readText()
            val workspaceStderr = workspaceProcess.errorStream.bufferedReader().readText()
            assertEquals(0, workspaceProcess.waitFor(), "stderr=$workspaceStderr")
            assertTrue(workspaceStdout.contains("$digitVersionDir:"), workspaceStdout)
            assertTrue(workspaceStdout.contains("$hyphenVersionDir:"), workspaceStdout)
            assertTrue(workspaceStdout.contains("SPRING_BOOT_HOME=${hyphenVersionDir.parent}"), workspaceStdout)
            assertFalse(workspaceStdout.contains("7ZIP_HOME="), workspaceStdout)
            assertFalse(workspaceStderr.contains("not a valid identifier"), workspaceStderr)

            // Runtime shell defense-in-depth rejects symlinked bin directory even if bypassed.
            val outsideBin = Files.createDirectory(root.resolve("outside-bin"))
            val symlinkTargetDir = Files.createDirectories(candidatesDir.resolve("java/21-tem"))
            Files.createSymbolicLink(symlinkTargetDir.resolve("bin"), outsideBin)
            val rejectedProcess =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .apply {
                        environment()["SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            assertEquals(1, rejectedProcess.waitFor())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun activationScriptsRestoreSdkmanDirAvoidEmptyPathTrailingColonValidateTargetCountAndUnsetHandoffVars() {
        val realBash = File("/usr/bin/bash")
        assertTrue(realBash.canExecute(), "Expected /usr/bin/bash to be executable")
        val root = testScratchDirectory("zephyr-terminal-hardening-")
        try {
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val javaBinDir = Files.createDirectories(sdkmanHome.resolve("candidates/java/21.0.5-tem/bin"))
            val gradleBinDir = Files.createDirectories(sdkmanHome.resolve("candidates/gradle/9.0/bin"))
            val poisonedHome = Files.createDirectory(root.resolve("poisoned-sdkman"))
            val linkedHome = Files.createSymbolicLink(root.resolve("linked-sdkman"), sdkmanHome)

            val envDumpShell =
                writeScratchExecutable(
                    root,
                    "dump-env",
                    "printf 'SDKMAN_DIR=%s\\n' \"\$SDKMAN_DIR\"\n" +
                        "printf 'PATH=%s\\n' \"\$PATH\"\n" +
                        "printf 'JAVA_HOME=%s\\n' \"\$JAVA_HOME\"\n" +
                        "printf 'GRADLE_HOME=%s\\n' \"\$GRADLE_HOME\"\n" +
                        "printf 'ZEPHYR_VARS=%s\\n' \"\${!ZEPHYR_SDKMAN_@}\"\n",
                ).toFile()

            val singleScript = terminalCommand(executable, realBash).last()
            val workspaceScript = workspaceTerminalCommand(executable, realBash).last()

            // Single activation restores SDKMAN_DIR from ZEPHYR_SDKMAN_DIR and unsets handoff vars.
            val singleRestored =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .apply {
                        environment()["SDKMAN_DIR"] = poisonedHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val singleOut = singleRestored.inputStream.bufferedReader().readText()
            assertEquals(0, singleRestored.waitFor())
            assertTrue(singleOut.contains("SDKMAN_DIR=$sdkmanHome\n"), singleOut)
            assertTrue(singleOut.contains("JAVA_HOME=${javaBinDir.parent}\n"), singleOut)
            assertTrue(singleOut.contains("ZEPHYR_VARS=\n"), singleOut)

            // Single activation with empty PATH never appends a trailing colon (CWD '.') and still exports JAVA_HOME.
            val singleEmptyPath =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .apply {
                        environment()["PATH"] = ""
                        environment()["SDKMAN_DIR"] = poisonedHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val singleEmptyPathOut = singleEmptyPath.inputStream.bufferedReader().readText()
            assertEquals(0, singleEmptyPath.waitFor())
            assertTrue(singleEmptyPathOut.contains("PATH=$javaBinDir\n"), singleEmptyPathOut)
            assertFalse(singleEmptyPathOut.contains("PATH=$javaBinDir:\n"), singleEmptyPathOut)
            assertTrue(singleEmptyPathOut.contains("JAVA_HOME=${javaBinDir.parent}\n"), singleEmptyPathOut)

            // Workspace activation restores SDKMAN_DIR, avoids trailing colon on empty PATH, exports *_HOME, and unsets handoff vars.
            val workspaceEmptyPath =
                ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                    .apply {
                        environment()["PATH"] = ""
                        environment()["SDKMAN_DIR"] = poisonedHome.toString()
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "2"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_1"] = "gradle"
                        environment()["ZEPHYR_SDKMAN_VERSION_1"] = "9.0"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val workspaceOut = workspaceEmptyPath.inputStream.bufferedReader().readText()
            assertEquals(0, workspaceEmptyPath.waitFor())
            assertTrue(workspaceOut.contains("SDKMAN_DIR=$sdkmanHome\n"), workspaceOut)
            assertTrue(workspaceOut.contains("PATH=$gradleBinDir:$javaBinDir\n"), workspaceOut)
            assertFalse(workspaceOut.contains("PATH=$gradleBinDir:$javaBinDir:\n"), workspaceOut)
            assertTrue(workspaceOut.contains("JAVA_HOME=${javaBinDir.parent}\n"), workspaceOut)
            assertTrue(workspaceOut.contains("GRADLE_HOME=${gradleBinDir.parent}\n"), workspaceOut)
            assertTrue(workspaceOut.contains("ZEPHYR_VARS=\n"), workspaceOut)

            // Both scripts reject empty and symlinked ZEPHYR_SDKMAN_DIR.
            for (badDir in listOf("", linkedHome.toString(), root.resolve("missing").toString())) {
                val badSingle =
                    ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                        .apply {
                            environment()["SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_DIR"] = badDir
                            environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                            environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badSingle.waitFor(), "Expected single script to reject ZEPHYR_SDKMAN_DIR='$badDir'")

                val badWorkspace =
                    ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                        .apply {
                            environment()["SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_DIR"] = badDir
                            environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                            environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                            environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badWorkspace.waitFor(), "Expected workspace script to reject ZEPHYR_SDKMAN_DIR='$badDir'")
            }

            // Workspace script rejects non-numeric, empty, zero, and negative target counts.
            for (badCount in listOf("", "0", "-1", "abc", "1; echo pwned")) {
                val badCountProcess =
                    ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = badCount
                            environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                            environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badCountProcess.waitFor(), "Expected workspace script to reject count='$badCount'")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun asyncLaunchMethodsUseInjectedIoDispatcher() =
        runTest {
            val project = testScratchDirectory("zephyr-terminal-async-")
            try {
                val ioDispatcher = RecordingDispatcher(StandardTestDispatcher(testScheduler))
                var starts = 0
                val launcher =
                    JvmTerminalLauncher(
                        terminalCandidates = listOf(executable),
                        bash = executable,
                        processStarter = { starts++ },
                        sdkmanHomeValidator = { null },
                        ioDispatcher = ioDispatcher,
                    )

                assertEquals(0, ioDispatcher.dispatchCount)
                val singleResult = launcher.launchAsync("/tmp/sdkman", "java", "21.0.5-tem")
                assertEquals(1, ioDispatcher.dispatchCount)
                val workspaceResult =
                    launcher.launchWorkspaceAsync(
                        sdkmanHome = "/tmp/sdkman",
                        workingDirectory = project.toString(),
                        targets = listOf(InstallTarget("java", "21.0.5-tem")),
                    )

                assertTrue(singleResult.launched)
                assertTrue(workspaceResult.launched)
                assertEquals(2, ioDispatcher.dispatchCount)
                assertEquals(2, starts)
            } finally {
                project.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsRelativeSdkmanHomeBeforeValidationAndExportsNormalizedAbsolutePath() {
        val project = testScratchDirectory("zephyr-terminal-relative-")
        try {
            var validatorCalled = false
            var started: ProcessBuilder? = null
            val rejectingLauncher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
                    processStarter = { started = it },
                    sdkmanHomeValidator = {
                        validatorCalled = true
                        null
                    },
                )

            val singleRelative = rejectingLauncher.launch("relative/sdkman", "java", "21.0.5-tem")
            assertFalse(singleRelative.launched)
            assertTrue(singleRelative.message.contains("absolute", ignoreCase = true), singleRelative.message)

            val workspaceRelative =
                rejectingLauncher.launchWorkspace(
                    sdkmanHome = "./.sdkman",
                    workingDirectory = project.toString(),
                    targets = listOf(InstallTarget("java", "21.0.5-tem")),
                )
            assertFalse(workspaceRelative.launched)
            assertTrue(workspaceRelative.message.contains("absolute", ignoreCase = true), workspaceRelative.message)
            assertFalse(validatorCalled, "Relative sdkmanHome must be rejected before calling validator")
            assertEquals(null, started)

            val validatedPaths = mutableListOf<String>()
            val startedProcesses = mutableListOf<ProcessBuilder>()
            val normalizingLauncher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
                    processStarter = { startedProcesses += it },
                    sdkmanHomeValidator = { path ->
                        validatedPaths += path
                        null
                    },
                )

            val singleNormalized = normalizingLauncher.launch("/tmp/zephyr-dir/../sdkman", "java", "21.0.5-tem")
            assertTrue(singleNormalized.launched)
            val workspaceNormalized =
                normalizingLauncher.launchWorkspace(
                    sdkmanHome = "/tmp/zephyr-dir/../sdkman",
                    workingDirectory = project.toString(),
                    targets = listOf(InstallTarget("java", "21.0.5-tem")),
                )
            assertTrue(workspaceNormalized.launched)

            assertEquals(listOf("/tmp/sdkman", "/tmp/sdkman"), validatedPaths)
            assertEquals(2, startedProcesses.size)
            assertEquals("/tmp/sdkman", startedProcesses[0].environment()["SDKMAN_DIR"])
            assertEquals("/tmp/sdkman", startedProcesses[0].environment()["ZEPHYR_SDKMAN_DIR"])
            assertEquals("/tmp/sdkman", startedProcesses[1].environment()["SDKMAN_DIR"])
            assertEquals("/tmp/sdkman", startedProcesses[1].environment()["ZEPHYR_SDKMAN_DIR"])
        } finally {
            project.toFile().deleteRecursively()
        }
    }

    @Test
    fun workspaceTerminalRejectsRelativeWorkingDirectoryBeforeStartingProcess() {
        var started = false
        val launcher =
            JvmTerminalLauncher(
                terminalCandidates = listOf(executable),
                bash = executable,
                processStarter = { started = true },
                sdkmanHomeValidator = { null },
            )

        listOf(".", "./", "relative/project").forEach { relativeDirectory ->
            val result =
                launcher.launchWorkspace(
                    sdkmanHome = "/tmp/sdkman",
                    workingDirectory = relativeDirectory,
                    targets = listOf(InstallTarget("java", "21-tem")),
                )
            assertFalse(result.launched, "Expected relative working directory '$relativeDirectory' to be rejected")
        }
        assertFalse(started)
    }

    /** Unread pipes would eventually block a chatty terminal emulator. */
    private fun assertDetachedStdio(process: ProcessBuilder) {
        assertEquals(ProcessBuilder.Redirect.from(File("/dev/null")), process.redirectInput())
        assertEquals(ProcessBuilder.Redirect.DISCARD, process.redirectOutput())
        assertEquals(ProcessBuilder.Redirect.DISCARD, process.redirectError())
    }

    @Test
    fun activationScriptsNeverExecuteDecoyTrFromPathAndRejectTraversalOrInvalidEnvVars() {
        val realBash = File("/usr/bin/bash")
        assertTrue(realBash.canExecute(), "Expected /usr/bin/bash to be executable")
        val root = testScratchDirectory("zephyr-terminal-decoy-tr-")
        try {
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val javaBinDir = Files.createDirectories(sdkmanHome.resolve("candidates/java/21.0.5-tem/bin"))
            val gradleBinDir = Files.createDirectories(sdkmanHome.resolve("candidates/gradle/9.0/bin"))
            val trMarker = workspace.resolve("tr-executed.marker")
            writeScratchExecutable(
                workspace,
                "tr",
                "printf 'executed' > \"$trMarker\"\nexit 42\n",
            )
            val envDumpShell =
                writeScratchExecutable(
                    root,
                    "dump-shell",
                    "printf 'JAVA_HOME=%s\\n' \"\$JAVA_HOME\"\nprintf 'GRADLE_HOME=%s\\n' \"\$GRADLE_HOME\"\n",
                ).toFile()

            val singleScript = terminalCommand(executable, realBash).last()
            val workspaceScript = workspaceTerminalCommand(executable, realBash).last()
            val poisonedPath = ".:/usr/bin:/bin"

            val singleProcess =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .directory(workspace.toFile())
                    .apply {
                        environment()["PATH"] = poisonedPath
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val singleOut = singleProcess.inputStream.bufferedReader().readText()
            assertEquals(0, singleProcess.waitFor())
            assertTrue(singleOut.contains("JAVA_HOME=${javaBinDir.parent}\n"), singleOut)
            assertFalse(Files.exists(trMarker), "Decoy ./tr must never be executed by single activation script")

            val workspaceProcess =
                ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                    .directory(workspace.toFile())
                    .apply {
                        environment()["PATH"] = poisonedPath
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "2"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_1"] = "gradle"
                        environment()["ZEPHYR_SDKMAN_VERSION_1"] = "9.0"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            val workspaceOut = workspaceProcess.inputStream.bufferedReader().readText()
            assertEquals(0, workspaceProcess.waitFor())
            assertTrue(workspaceOut.contains("JAVA_HOME=${javaBinDir.parent}\n"), workspaceOut)
            assertTrue(workspaceOut.contains("GRADLE_HOME=${gradleBinDir.parent}\n"), workspaceOut)
            assertFalse(Files.exists(trMarker), "Decoy ./tr must never be executed by workspace activation script")

            // Invalid/traversal candidate or version values must exit non-zero in both scripts.
            val invalidPairs =
                listOf(
                    "../java" to "21.0.5-tem",
                    "java/sub" to "21.0.5-tem",
                    "JAVA" to "21.0.5-tem",
                    "java_bad" to "21.0.5-tem",
                    "" to "21.0.5-tem",
                    "java" to "",
                    "java" to ".",
                    "java" to "..",
                    "java" to "../21.0.5-tem",
                    "java" to "21..5",
                    "java" to "21.0.5/bin",
                    "java" to "current",
                    "java" to "21;id",
                )
            invalidPairs.forEach { (badCandidate, badVersion) ->
                val badSingle =
                    ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_CANDIDATE"] = badCandidate
                            environment()["ZEPHYR_SDKMAN_VERSION"] = badVersion
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badSingle.waitFor(), "Expected single script to reject ($badCandidate, $badVersion)")

                val badWorkspace =
                    ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                            environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = badCandidate
                            environment()["ZEPHYR_SDKMAN_VERSION_0"] = badVersion
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badWorkspace.waitFor(), "Expected workspace script to reject ($badCandidate, $badVersion)")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun activationScriptsRejectRelativeSdkmanDirEdgeIdentifiersAndNonAsciiGlobRanges() {
        val realBash = File("/usr/bin/bash")
        assertTrue(realBash.canExecute(), "Expected /usr/bin/bash to be executable")
        val root = testScratchDirectory("zephyr-terminal-shell-validation-")
        try {
            val sdkmanHome = Files.createDirectory(root.resolve("sdkman"))
            val candidatesDir = Files.createDirectory(sdkmanHome.resolve("candidates"))
            // Create real directories on disk for every rejected identifier so exit 1 proves validation rejection.
            Files.createDirectories(candidatesDir.resolve("java/21.0.5-tem/bin"))
            Files.createDirectories(candidatesDir.resolve("java/CURRENT/bin"))
            Files.createDirectories(candidatesDir.resolve("java/21./bin"))
            Files.createDirectories(candidatesDir.resolve("java/.hidden/bin"))
            Files.createDirectories(candidatesDir.resolve("java/_leading/bin"))
            Files.createDirectories(candidatesDir.resolve("java/+leading/bin"))
            Files.createDirectories(candidatesDir.resolve("java/-leading/bin"))
            Files.createDirectories(candidatesDir.resolve("-java/21.0.5-tem/bin"))
            Files.createDirectories(candidatesDir.resolve("Java/21.0.5-tem/bin"))
            val envDumpShell = writeScratchExecutable(root, "dump-shell", "printf 'OK\\n'\n").toFile()

            val singleScript = terminalCommand(executable, realBash).last()
            val workspaceScript = workspaceTerminalCommand(executable, realBash).last()

            // Relative ZEPHYR_SDKMAN_DIR must be rejected even when the relative directory exists under CWD.
            val relativeSingle =
                ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                    .directory(root.toFile())
                    .apply {
                        environment()["ZEPHYR_SDKMAN_DIR"] = "sdkman"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            assertEquals(1, relativeSingle.waitFor(), "Expected single script to reject relative ZEPHYR_SDKMAN_DIR")

            val relativeWorkspace =
                ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                    .directory(root.toFile())
                    .apply {
                        environment()["ZEPHYR_SDKMAN_DIR"] = "sdkman"
                        environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                        environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            assertEquals(1, relativeWorkspace.waitFor(), "Expected workspace script to reject relative ZEPHYR_SDKMAN_DIR")

            val rejectedPairs =
                listOf(
                    "java" to "CURRENT",
                    "-java" to "21.0.5-tem",
                    "java" to "21.",
                    "java" to ".hidden",
                    "java" to "_leading",
                    "java" to "+leading",
                    "java" to "-leading",
                )
            rejectedPairs.forEach { (badCandidate, badVersion) ->
                val badSingle =
                    ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_CANDIDATE"] = badCandidate
                            environment()["ZEPHYR_SDKMAN_VERSION"] = badVersion
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badSingle.waitFor(), "Expected single script to reject ($badCandidate, $badVersion)")

                val badWorkspace =
                    ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                            environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                            environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = badCandidate
                            environment()["ZEPHYR_SDKMAN_VERSION_0"] = badVersion
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, badWorkspace.waitFor(), "Expected workspace script to reject ($badCandidate, $badVersion)")
            }

            // Even when caller disables globasciiranges under a UTF-8 collation locale, uppercase candidate must be rejected.
            val singleWithGlobRangesDisabled =
                ProcessBuilder(realBash.absolutePath, "-c", "shopt -u globasciiranges\n$singleScript")
                    .apply {
                        environment()["LC_ALL"] = "en_US.UTF-8"
                        environment()["LANG"] = "en_US.UTF-8"
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "Java"
                        environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            assertEquals(1, singleWithGlobRangesDisabled.waitFor(), "Expected single script to enforce ASCII glob ranges")

            val workspaceWithGlobRangesDisabled =
                ProcessBuilder(realBash.absolutePath, "-c", "shopt -u globasciiranges\n$workspaceScript")
                    .apply {
                        environment()["LC_ALL"] = "en_US.UTF-8"
                        environment()["LANG"] = "en_US.UTF-8"
                        environment()["ZEPHYR_SDKMAN_DIR"] = sdkmanHome.toString()
                        environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                        environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "Java"
                        environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                        environment()["SHELL"] = envDumpShell.absolutePath
                    }.start()
            assertEquals(1, workspaceWithGlobRangesDisabled.waitFor(), "Expected workspace script to enforce ASCII glob ranges")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsSdkmanHomeContainingColonsInUnitAndRealBash() {
        val realBash = File("/usr/bin/bash")
        assertTrue(realBash.canExecute(), "Expected /usr/bin/bash to be executable")
        val root = testScratchDirectory("zephyr-terminal-colon-")
        try {
            val project = Files.createDirectory(root.resolve("project"))
            var validatorCalled = false
            var started = false
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
                    processStarter = { started = true },
                    sdkmanHomeValidator = {
                        validatorCalled = true
                        null
                    },
                )

            for (colonHome in listOf("/tmp/sdkman:home", "/tmp/sdkman::home", "/tmp/:sdkman", "/tmp/sdkman:")) {
                val single = launcher.launch(colonHome, "java", "21.0.5-tem")
                assertFalse(single.launched, "Expected launch() to reject '$colonHome'")
                assertTrue(single.message.contains("colon", ignoreCase = true) || single.message.contains(':'), single.message)

                val workspace =
                    launcher.launchWorkspace(
                        sdkmanHome = colonHome,
                        workingDirectory = project.toString(),
                        targets = listOf(InstallTarget("java", "21.0.5-tem")),
                    )
                assertFalse(workspace.launched, "Expected launchWorkspace() to reject '$colonHome'")
                assertTrue(
                    workspace.message.contains("colon", ignoreCase = true) || workspace.message.contains(':'),
                    workspace.message,
                )
            }
            assertFalse(validatorCalled, "Colon-containing sdkmanHome must be rejected before calling validator")
            assertFalse(started, "Colon-containing sdkmanHome must be rejected before spawning any process")

            // Defense-in-depth real Bash check even when colon-named directories actually exist on disk.
            val envDumpShell = writeScratchExecutable(root, "dump-shell", "printf 'OK\\n'\n").toFile()
            val singleScript = terminalCommand(executable, realBash).last()
            val workspaceScript = workspaceTerminalCommand(executable, realBash).last()
            for (dirName in listOf("sdkman:single", "sdkman::double")) {
                val colonDir = Files.createDirectory(root.resolve(dirName))
                Files.createDirectories(colonDir.resolve("candidates/java/21.0.5-tem/bin"))

                val singleProcess =
                    ProcessBuilder(realBash.absolutePath, "-c", singleScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = colonDir.toString()
                            environment()["ZEPHYR_SDKMAN_CANDIDATE"] = "java"
                            environment()["ZEPHYR_SDKMAN_VERSION"] = "21.0.5-tem"
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, singleProcess.waitFor(), "Expected single script to reject '$colonDir'")

                val workspaceProcess =
                    ProcessBuilder(realBash.absolutePath, "-c", workspaceScript)
                        .apply {
                            environment()["ZEPHYR_SDKMAN_DIR"] = colonDir.toString()
                            environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = "1"
                            environment()["ZEPHYR_SDKMAN_CANDIDATE_0"] = "java"
                            environment()["ZEPHYR_SDKMAN_VERSION_0"] = "21.0.5-tem"
                            environment()["SHELL"] = envDumpShell.absolutePath
                        }.start()
                assertEquals(1, workspaceProcess.waitFor(), "Expected workspace script to reject '$colonDir'")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun workspaceTerminalAllowsAncestorSymlinkWhileRejectingSymlinkedProjectDirectory() {
        val root = testScratchDirectory("zephyr-terminal-ancestor-link-")
        try {
            val realHome = Files.createDirectories(root.resolve("var-home/alice"))
            val realProject = Files.createDirectory(realHome.resolve("project"))
            val linkedHome = root.resolve("home")
            Files.createSymbolicLink(linkedHome, root.resolve("var-home"))

            var started: ProcessBuilder? = null
            val launcher =
                JvmTerminalLauncher(
                    terminalCandidates = listOf(executable),
                    bash = executable,
                    processStarter = { started = it },
                    sdkmanHomeValidator = { null },
                )

            val viaAncestorSymlink =
                launcher.launchWorkspace(
                    sdkmanHome = "/tmp/sdkman",
                    workingDirectory = linkedHome.resolve("alice/project").toString(),
                    targets = listOf(InstallTarget("java", "21.0.5-tem")),
                )
            assertTrue(viaAncestorSymlink.launched, viaAncestorSymlink.message)
            assertEquals(realProject.toRealPath().toFile(), requireNotNull(started).directory())

            // Symlinked target project directory under the symlinked ancestor must still be rejected.
            val linkedProject = realHome.resolve("linked-project")
            Files.createSymbolicLink(linkedProject, realProject)
            started = null
            val rejected =
                launcher.launchWorkspace(
                    sdkmanHome = "/tmp/sdkman",
                    workingDirectory = linkedHome.resolve("alice/linked-project").toString(),
                    targets = listOf(InstallTarget("java", "21.0.5-tem")),
                )
            assertFalse(rejected.launched)
            assertEquals(null, started)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
