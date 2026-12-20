package com.worxbend.zephyr.data

import com.worxbend.zephyr.CompletedProcess
import com.worxbend.zephyr.awaitPidFile
import com.worxbend.zephyr.awaitProcessStopped
import com.worxbend.zephyr.isProcessAlive
import com.worxbend.zephyr.withScratchExecutable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SecretToolProxyStoreTest {
    private val binding = ProxyCredentialBinding(ProxyIdentity("proxy.example.com", 8080, "fixture-user"), "fixture-revision")

    @Test
    fun parsesOnlyStdoutAndPreservesPasswordWhitespace() =
        runBlocking {
            withExecutable("printf 'fixture-secret  \\n'; printf 'stderr-is-not-a-password' >&2") { executable ->
                val found = assertIs<ProxySecretLookup.Found>(SecretToolProxyStore(executable.toFile()).read(binding))
                assertEquals("fixture-secret  ", found.secret)
                assertFalse(found.toString().contains("fixture-secret"))
            }
        }

    @Test
    fun failedLookupIsNotMissingAndUnavailableBinaryIsDistinct() =
        runBlocking {
            withExecutable("printf 'synthetic backend failure' >&2; exit 1") {
                assertEquals(ProxySecretLookup.Failed, SecretToolProxyStore(it.toFile()).read(binding))
            }
            withExecutable("exit 0") {
                assertEquals(ProxySecretLookup.Failed, SecretToolProxyStore(it.toFile()).read(binding))
            }
            withExecutable("exit 1") {
                assertEquals(ProxySecretLookup.Missing, SecretToolProxyStore(it.toFile()).read(binding))
            }
            assertEquals(
                ProxySecretLookup.Unavailable,
                SecretToolProxyStore(Path.of("/nonexistent/zephyr-fixture-secret-tool").toFile()).read(binding),
            )
        }

    @Test
    fun hangingExecutableHasBoundedDeadlineAndKillsItsChild() =
        runBlocking {
            withExecutable(
                "sleep 30 &\nchild=\$!\nprintf '%s' \"\$child\" > \"\$0.child.tmp\" && mv \"\$0.child.tmp\" \"\$0.child\"\nwait",
            ) { executable ->
                val started = System.nanoTime()
                val readJob =
                    async {
                        SecretToolProxyStore(
                            executable.toFile(),
                            SecretToolExecutor(timeoutMillis = 600, cleanupMillis = 500),
                        ).read(binding)
                    }
                try {
                    val pid = awaitPidFile(Path.of("$executable.child"), 5.seconds)
                    val result = readJob.await()
                    assertEquals(ProxySecretLookup.Failed, result)
                    assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000, "Secret process exceeded total deadline budget")
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Scratch child survived deadline")
                } finally {
                    readJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun parentExitWithInheritedChildPipesStillHasBoundedCleanup() =
        runBlocking {
            withExecutable(
                "sleep 30 &\nprintf '%s' \"\$!\" > \"\$0.child.tmp\" && mv \"\$0.child.tmp\" \"\$0.child\"\nexit 0",
            ) { executable ->
                val started = System.nanoTime()
                val readJob =
                    async {
                        SecretToolProxyStore(
                            executable.toFile(),
                            SecretToolExecutor(timeoutMillis = 600, cleanupMillis = 500),
                        ).read(binding)
                    }
                try {
                    val pid = awaitPidFile(Path.of("$executable.child"), 5.seconds)
                    val result = readJob.await()
                    assertEquals(ProxySecretLookup.Failed, result)
                    assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Orphaned scratch child survived stream deadline")
                } finally {
                    readJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun excessOutputAndBlockedStdinAreBoundedFailures() =
        runBlocking {
            withExecutable("head -c 8192 /dev/zero") { executable ->
                assertEquals(
                    ProxySecretLookup.Failed,
                    SecretToolProxyStore(executable.toFile(), SecretToolExecutor(outputLimit = 1024)).read(binding),
                )
            }
            withExecutable("exec sleep 30") { executable ->
                val started = System.nanoTime()
                val store = SecretToolProxyStore(executable.toFile(), SecretToolExecutor(timeoutMillis = 300, cleanupMillis = 500))
                assertEquals(ProxySecretMutation.Failed, store.write(binding, "synthetic".repeat(7000)))
                assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
            }
        }

    @Test
    fun dbusUnavailableDoesNotMasqueradeAsMissing() =
        runBlocking {
            withExecutable("printf 'Cannot autolaunch D-Bus without X11 display' >&2; exit 1") {
                assertEquals(ProxySecretLookup.Unavailable, SecretToolProxyStore(it.toFile()).read(binding))
            }
        }

    @Test
    fun storeReportsUnavailableWhenDbusUnavailableBeforeReadingStdin() =
        runBlocking {
            withExecutable("exec <&-; printf 'Cannot autolaunch D-Bus without X11 display' >&2; exit 1") { executable ->
                assertEquals(
                    ProxySecretMutation.Unavailable,
                    SecretToolProxyStore(executable.toFile()).write(binding, "synthetic-password"),
                )
            }

            // Deterministic EPIPE on stdin write alongside D-Bus-unavailable stderr must return Unavailable.
            withExecutable("printf 'org.freedesktop.secrets was not provided by any .service files' >&2; exit 1") { executable ->
                val executor =
                    SecretToolExecutor(
                        launchProcess = { command -> BrokenStdinProcess(ProcessBuilder(command).start()) },
                    )
                assertEquals(
                    ProxySecretMutation.Unavailable,
                    SecretToolProxyStore(executable.toFile(), executor).write(binding, "synthetic-password"),
                )
            }

            // Broken stdin with a non-D-Bus error must still report Failed.
            withExecutable("printf 'unexpected keyring error' >&2; exit 1") { executable ->
                val executor =
                    SecretToolExecutor(
                        launchProcess = { command -> BrokenStdinProcess(ProcessBuilder(command).start()) },
                    )
                assertEquals(
                    ProxySecretMutation.Failed,
                    SecretToolProxyStore(executable.toFile(), executor).write(binding, "synthetic-password"),
                )
            }
        }

    @Test
    fun storeSendsPasswordOnStdinNotArguments() =
        runBlocking {
            withExecutable("printf '%s\\n' \"\$@\" > \"\$0.args\"\ncat > \"\$0.input\"") { executable ->
                val store = SecretToolProxyStore(executable.toFile())
                assertEquals(ProxySecretMutation.Succeeded, store.write(binding, "synthetic-stdin-only"))
                val arguments = Files.readString(Path.of("$executable.args"))
                assertFalse(arguments.contains("synthetic-stdin-only"))
                assertTrue(arguments.contains("proxy.example.com"))
                assertTrue(arguments.contains("8080"))
                assertTrue(arguments.contains("fixture-user"))
                assertEquals("synthetic-stdin-only", Files.readString(Path.of("$executable.input")))
            }
        }

    @Test
    fun insertsOptionTerminatorsForSetsidAndSecretToolAttributesIncludingOptionLikeValues() =
        runBlocking {
            withExecutable("printf '%s\\n' \"\$@\" > \"\$0.args\"\ncat > /dev/null\nprintf 'stored-secret\\n'") { executable ->
                val optionLikeBinding = ProxyCredentialBinding(ProxyIdentity("--help", 8080, "--help"), "rev-1")
                val capturedCommands = mutableListOf<List<String>>()
                val executor =
                    SecretToolExecutor(
                        launchProcess = { command ->
                            capturedCommands += command
                            ProcessBuilder(command).start()
                        },
                    )
                val store = SecretToolProxyStore(executable.toFile(), executor)

                val readResult = assertIs<ProxySecretLookup.Found>(store.read(optionLikeBinding))
                assertEquals("stored-secret", readResult.secret)
                val readArgs = Files.readAllLines(Path.of("$executable.args"))
                assertEquals(listOf("lookup", "--"), readArgs.take(2))
                assertEquals("--help", readArgs[readArgs.indexOf("host") + 1])
                assertEquals("--help", readArgs[readArgs.indexOf("username") + 1])

                assertEquals(ProxySecretMutation.Succeeded, store.write(optionLikeBinding, "secret-value"))
                val writeArgs = Files.readAllLines(Path.of("$executable.args"))
                assertEquals(listOf("store", "--label=Zephyr proxy password", "--"), writeArgs.take(3))

                assertEquals(ProxySecretMutation.Succeeded, store.clear(optionLikeBinding))
                val clearArgs = Files.readAllLines(Path.of("$executable.args"))
                assertEquals(listOf("clear", "--"), clearArgs.take(2))

                assertEquals(3, capturedCommands.size)
                capturedCommands.forEach { command ->
                    assertEquals(listOf("/usr/bin/setsid", "--", executable.toFile().absolutePath), command.take(3))
                }
            }
        }

    @Test
    fun deadlineAndCancellationDoNotWaitForBlockedLaunchAndLateChildIsStopped() =
        runBlocking {
            for (cancel in listOf(false, true)) {
                withExecutable("exec sleep 30") { executable ->
                    val entered = CompletableDeferred<Unit>()
                    val release = CountDownLatch(1)
                    val launched = CompletableDeferred<Process>()
                    val executor =
                        SecretToolExecutor(
                            timeoutMillis = if (cancel) 20_000 else 100,
                            cleanupMillis = 500,
                            launchProcess = { command ->
                                entered.complete(Unit)
                                check(release.await(30, TimeUnit.SECONDS))
                                ProcessBuilder(command).start().also { launched.complete(it) }
                            },
                        )
                    try {
                        val result = CompletableDeferred<SecretToolResult>()
                        val job = launch { result.complete(executor.execute(executable.toFile(), listOf("lookup"))) }
                        withTimeout(5.seconds) { entered.await() }
                        val started = System.nanoTime()
                        if (cancel) {
                            job.cancelAndJoin()
                        } else {
                            assertEquals(SecretToolResult.Failed, withTimeout(5.seconds) { result.await() })
                            job.join()
                        }
                        assertEquals(1L, release.count, "Blocked OS launch must still be held when caller completes")
                        assertFalse(launched.isCompleted, "Late child must not have started before caller completed")
                        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000, "Blocked OS launch delayed completion")
                        release.countDown()
                        val process = withTimeout(5.seconds) { launched.await() }
                        assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Child launched after cancellation/deadline survived")
                        assertFalse(process.isAlive, "Child launched after cancellation/deadline survived")
                    } finally {
                        release.countDown()
                        if (launched.isCompleted) {
                            launched.await().destroyForcibly()
                        }
                    }
                }
            }
        }

    @Test
    fun cancellationKillsLaunchedProcessWithoutWaitingForCommandDeadline() =
        runBlocking {
            withExecutable("printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"; exec sleep 30") { executable ->
                val store = SecretToolProxyStore(executable.toFile(), SecretToolExecutor(timeoutMillis = 20_000, cleanupMillis = 500))
                val job =
                    launch {
                        store.read(binding)
                        error("Cancellation was swallowed")
                    }
                try {
                    val pid = awaitPidFile(Path.of("$executable.pid"), 5.seconds)
                    val started = System.nanoTime()
                    job.cancelAndJoin()
                    assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Scratch process survived cancellation")
                } finally {
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun launchDaemonErrorCompletesFuturePromptlyAndPropagatesError() =
        runBlocking {
            withExecutable("exit 0") { executable ->
                // The command deadline exceeds the watchdog, so waiting for it instead of failing fast is detected.
                val executor =
                    SecretToolExecutor(
                        timeoutMillis = 30_000,
                        cleanupMillis = 500,
                        launchProcess = { throw AssertionError("synthetic fatal launch error") },
                    )
                val started = System.nanoTime()
                val error =
                    kotlin.test.assertFailsWith<AssertionError> {
                        executor.execute(executable.toFile(), listOf("lookup"))
                    }
                val elapsedMillis = (System.nanoTime() - started) / 1_000_000
                assertEquals("synthetic fatal launch error", error.message)
                assertTrue(elapsedMillis < 10_000, "Daemon Error should fail promptly, took ${elapsedMillis}ms")
            }
        }

    @Test
    fun cleanCompletionSkipsGroupSignaling() =
        runBlocking {
            withExecutable("printf 'ok\\n'") { executable ->
                val capturedSignals = mutableListOf<List<String>>()
                val executor =
                    SecretToolExecutor(
                        timeoutMillis = 5_000,
                        cleanupMillis = 200,
                        signalLauncher = { builder ->
                            synchronized(capturedSignals) {
                                capturedSignals += builder.command().toList()
                            }
                            CompletedProcess()
                        },
                    )
                val result = assertIs<SecretToolResult.Completed>(executor.execute(executable.toFile(), listOf("lookup")))
                assertEquals(0, result.exitCode)
                assertEquals("ok\n", result.stdout)
                assertTrue(capturedSignals.isEmpty(), "Expected no group signaling on clean completion, got $capturedSignals")
            }
        }

    @Test
    fun signalGroupSkipsNonPositiveAndInitPids() =
        runBlocking {
            withExecutable("exec sleep 30") { executable ->
                for (unsafePid in listOf(-1L, 0L, 1L)) {
                    val capturedSignals = mutableListOf<List<String>>()
                    val executor =
                        SecretToolExecutor(
                            timeoutMillis = 100,
                            cleanupMillis = 200,
                            launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), unsafePid) },
                            signalLauncher = { builder ->
                                synchronized(capturedSignals) {
                                    capturedSignals += builder.command().toList()
                                }
                                CompletedProcess()
                            },
                        )

                    assertEquals(SecretToolResult.Failed, executor.execute(executable.toFile(), listOf("lookup")))
                    assertTrue(capturedSignals.isEmpty(), "Expected no /bin/kill signal for pid=$unsafePid, got $capturedSignals")
                }

                val capturedValidSignals = mutableListOf<List<String>>()
                val capturedInputRedirects = mutableListOf<ProcessBuilder.Redirect>()
                val validExecutor =
                    SecretToolExecutor(
                        timeoutMillis = 100,
                        cleanupMillis = 200,
                        launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), 4242L) },
                        signalLauncher = { builder ->
                            synchronized(capturedValidSignals) {
                                capturedValidSignals += builder.command().toList()
                                capturedInputRedirects += builder.redirectInput()
                            }
                            CompletedProcess()
                        },
                    )
                assertEquals(SecretToolResult.Failed, validExecutor.execute(executable.toFile(), listOf("lookup")))
                assertEquals(
                    listOf(
                        listOf("/bin/kill", "-TERM", "--", "-4242"),
                        listOf("/bin/kill", "-KILL", "--", "-4242"),
                    ),
                    capturedValidSignals,
                )
                assertEquals(
                    listOf(
                        ProcessBuilder.Redirect.from(File("/dev/null")),
                        ProcessBuilder.Redirect.from(File("/dev/null")),
                    ),
                    capturedInputRedirects,
                )
            }
        }

    @Test
    fun missingOrUnreadableProcRootFailsSafeAndStillSignalsProcessGroup() =
        runBlocking {
            withExecutable("printf 'ok\\n'") { executable ->
                val scratch = operationTestDirectory("zephyr-secret-proc-")
                try {
                    val missingProc = scratch.resolve("missing-proc")
                    val missingSignals = mutableListOf<List<String>>()
                    val missingExecutor =
                        SecretToolExecutor(
                            timeoutMillis = 5_000,
                            cleanupMillis = 200,
                            signalLauncher = { builder ->
                                synchronized(missingSignals) {
                                    missingSignals += builder.command().toList()
                                }
                                CompletedProcess()
                            },
                            procRoot = missingProc,
                        )
                    val missingResult =
                        assertIs<SecretToolResult.Completed>(missingExecutor.execute(executable.toFile(), listOf("lookup")))
                    assertEquals(0, missingResult.exitCode)
                    assertEquals("ok\n", missingResult.stdout)
                    assertTrue(
                        missingSignals.any { it.contains("-TERM") } && missingSignals.any { it.contains("-KILL") },
                        "Expected fail-safe TERM/KILL signaling when procRoot is missing, got $missingSignals",
                    )

                    val unreadableProc = Files.createDirectory(scratch.resolve("unreadable-proc"))
                    val originalPermissions = Files.getPosixFilePermissions(unreadableProc)
                    Files.setPosixFilePermissions(unreadableProc, emptySet())
                    try {
                        val readable =
                            try {
                                Files.list(unreadableProc).use { it.count() }
                                true
                            } catch (_: IOException) {
                                false
                            }
                        assumeTrue("Directory read permissions are not enforced for this user.", !readable)

                        val unreadableSignals = mutableListOf<List<String>>()
                        val unreadableExecutor =
                            SecretToolExecutor(
                                timeoutMillis = 5_000,
                                cleanupMillis = 200,
                                signalLauncher = { builder ->
                                    synchronized(unreadableSignals) {
                                        unreadableSignals += builder.command().toList()
                                    }
                                    CompletedProcess()
                                },
                                procRoot = unreadableProc,
                            )
                        val unreadableResult =
                            assertIs<SecretToolResult.Completed>(unreadableExecutor.execute(executable.toFile(), listOf("lookup")))
                        assertEquals(0, unreadableResult.exitCode)
                        assertEquals("ok\n", unreadableResult.stdout)
                        assertTrue(
                            unreadableSignals.any { it.contains("-TERM") } && unreadableSignals.any { it.contains("-KILL") },
                            "Expected fail-safe TERM/KILL signaling when procRoot is unreadable, got $unreadableSignals",
                        )
                    } finally {
                        Files.setPosixFilePermissions(unreadableProc, originalPermissions)
                    }
                } finally {
                    scratch.toFile().deleteRecursively()
                }
            }
        }

    @Test
    fun rejectsMalformedUtf8StdoutAsFailedAndClampsLargeTimeoutsSafely() =
        runBlocking {
            withExecutable("printf '\\303\\050\\n'") { executable ->
                val executor = SecretToolExecutor(timeoutMillis = Long.MAX_VALUE, cleanupMillis = Long.MAX_VALUE)
                assertEquals(SecretToolResult.Failed, executor.execute(executable.toFile(), listOf("lookup")))
                assertEquals(ProxySecretLookup.Failed, SecretToolProxyStore(executable.toFile(), executor).read(binding))
            }

            withExecutable("printf 'valid-secret\\n'") { executable ->
                val executor = SecretToolExecutor(timeoutMillis = Long.MAX_VALUE, cleanupMillis = Long.MAX_VALUE)
                val found = assertIs<ProxySecretLookup.Found>(SecretToolProxyStore(executable.toFile(), executor).read(binding))
                assertEquals("valid-secret", found.secret)
            }
        }

    @Test
    fun detectsLiveSessionMemberWithMalformedUtf8CommInProcStat() =
        runBlocking {
            withExecutable("printf 'ok\\n'") { executable ->
                val procRoot = operationTestDirectory("zephyr-secret-proc-latin1-")
                try {
                    val memberDir = Files.createDirectory(procRoot.resolve("4243"))
                    val liveStatBytes =
                        "4243 (trunc".toByteArray(StandardCharsets.ISO_8859_1) +
                            byteArrayOf(0xC3.toByte(), 0x28) +
                            ") S 1 4242 4242 0 -1 0\n".toByteArray(StandardCharsets.ISO_8859_1)
                    Files.write(memberDir.resolve("stat"), liveStatBytes)

                    val liveSignals = mutableListOf<List<String>>()
                    val liveExecutor =
                        SecretToolExecutor(
                            timeoutMillis = 5_000,
                            cleanupMillis = 200,
                            launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), 4242L) },
                            signalLauncher = { builder ->
                                synchronized(liveSignals) {
                                    liveSignals += builder.command().toList()
                                }
                                CompletedProcess()
                            },
                            procRoot = procRoot,
                        )
                    val liveResult =
                        assertIs<SecretToolResult.Completed>(liveExecutor.execute(executable.toFile(), listOf("lookup")))
                    assertEquals(0, liveResult.exitCode)
                    assertTrue(
                        liveSignals.contains(listOf("/bin/kill", "-TERM", "--", "-4242")) &&
                            liveSignals.contains(listOf("/bin/kill", "-KILL", "--", "-4242")),
                        "Expected TERM/KILL signaling for live member with malformed UTF-8 comm, got $liveSignals",
                    )

                    val zombieStatBytes =
                        "4243 (trunc".toByteArray(StandardCharsets.ISO_8859_1) +
                            byteArrayOf(0xC3.toByte(), 0x28) +
                            ") Z 1 4242 4242 0 -1 0\n".toByteArray(StandardCharsets.ISO_8859_1)
                    Files.write(memberDir.resolve("stat"), zombieStatBytes)

                    val zombieSignals = mutableListOf<List<String>>()
                    val zombieExecutor =
                        SecretToolExecutor(
                            timeoutMillis = 5_000,
                            cleanupMillis = 200,
                            launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), 4242L) },
                            signalLauncher = { builder ->
                                synchronized(zombieSignals) {
                                    zombieSignals += builder.command().toList()
                                }
                                CompletedProcess()
                            },
                            procRoot = procRoot,
                        )
                    val zombieResult =
                        assertIs<SecretToolResult.Completed>(zombieExecutor.execute(executable.toFile(), listOf("lookup")))
                    assertEquals(0, zombieResult.exitCode)
                    assertTrue(
                        zombieSignals.isEmpty(),
                        "Expected zombie member with malformed UTF-8 comm to skip group signaling, got $zombieSignals",
                    )
                } finally {
                    procRoot.toFile().deleteRecursively()
                }
            }
        }

    @Test
    fun defaultSecretToolExecutableSelectsFlatpakBinaryOnlyInsideFlatpak() {
        val root = operationTestDirectory("zephyr-secret-flatpak-")
        try {
            val flatpakInfo = Files.writeString(root.resolve("flatpak-info"), "[Application]\nname=com.worxbend.Zephyr\n").toFile()
            val flatpakDirInfo = Files.createDirectory(root.resolve("flatpak-info-dir")).toFile()
            val missingInfo = root.resolve("missing-flatpak-info").toFile()
            val executableBinary =
                Files
                    .writeString(root.resolve("secret-tool-exec"), "#!/bin/sh\nexit 0\n")
                    .toFile()
                    .apply { setExecutable(true) }
            val nonExecutableBinary =
                Files
                    .writeString(root.resolve("secret-tool-nonexec"), "#!/bin/sh\nexit 0\n")
                    .toFile()
                    .apply { setExecutable(false) }
            val missingBinary = root.resolve("missing-secret-tool").toFile()
            val expectedSystem = File("/usr/bin/secret-tool")

            assertEquals(
                executableBinary,
                defaultSecretToolExecutable(flatpakInfo = flatpakInfo, flatpakExecutable = executableBinary),
            )
            assertEquals(
                expectedSystem,
                defaultSecretToolExecutable(flatpakInfo = missingInfo, flatpakExecutable = executableBinary),
            )
            assertEquals(
                expectedSystem,
                defaultSecretToolExecutable(flatpakInfo = flatpakDirInfo, flatpakExecutable = executableBinary),
            )
            assertEquals(
                expectedSystem,
                defaultSecretToolExecutable(flatpakInfo = flatpakInfo, flatpakExecutable = nonExecutableBinary),
            )
            assertEquals(
                expectedSystem,
                defaultSecretToolExecutable(flatpakInfo = flatpakInfo, flatpakExecutable = missingBinary),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private class BrokenStdinProcess(
        private val delegate: Process,
    ) : Process() {
        override fun getOutputStream(): OutputStream =
            object : OutputStream() {
                override fun write(b: Int): Unit = throw IOException("Broken pipe")

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Unit = throw IOException("Broken pipe")

                override fun close() {
                    delegate.outputStream.close()
                }
            }

        override fun getInputStream(): InputStream = delegate.inputStream

        override fun getErrorStream(): InputStream = delegate.errorStream

        override fun waitFor(): Int = delegate.waitFor()

        override fun exitValue(): Int = delegate.exitValue()

        override fun destroy() = delegate.destroy()

        override fun destroyForcibly(): Process = delegate.destroyForcibly()

        override fun isAlive(): Boolean = delegate.isAlive

        override fun pid(): Long = delegate.pid()

        override fun descendants(): Stream<ProcessHandle> = delegate.descendants()
    }

    private class PidOverrideProcess(
        private val delegate: Process,
        private val overriddenPid: Long,
    ) : Process() {
        override fun getOutputStream(): OutputStream = delegate.outputStream

        override fun getInputStream(): InputStream = delegate.inputStream

        override fun getErrorStream(): InputStream = delegate.errorStream

        override fun waitFor(): Int = delegate.waitFor()

        override fun exitValue(): Int = delegate.exitValue()

        override fun destroy() = delegate.destroy()

        override fun destroyForcibly(): Process = delegate.destroyForcibly()

        override fun isAlive(): Boolean = delegate.isAlive

        override fun pid(): Long = overriddenPid

        override fun descendants(): Stream<ProcessHandle> = delegate.descendants()
    }

    private suspend fun withExecutable(
        body: String,
        test: suspend (Path) -> Unit,
    ) = withScratchExecutable("zephyr-secret-tool-", "secret-tool-fixture", body, test)
}
