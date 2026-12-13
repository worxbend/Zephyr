package com.worxbend.zephyr.data

import com.worxbend.zephyr.awaitPidFile
import com.worxbend.zephyr.awaitProcessStopped
import com.worxbend.zephyr.isProcessAlive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.io.OutputStream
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
                val executor =
                    SecretToolExecutor(
                        timeoutMillis = 10_000,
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
                assertTrue(elapsedMillis < 2_000, "Daemon Error should fail promptly, took ${elapsedMillis}ms")
            }
        }

    @Test
    fun signalGroupSkipsNonPositiveAndInitPids() =
        runBlocking {
            withExecutable("printf 'ok\\n'") { executable ->
                for (unsafePid in listOf(-1L, 0L, 1L)) {
                    val capturedSignals = mutableListOf<List<String>>()
                    val executor =
                        SecretToolExecutor(
                            timeoutMillis = 5_000,
                            cleanupMillis = 200,
                            launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), unsafePid) },
                            signalLauncher = { builder ->
                                synchronized(capturedSignals) {
                                    capturedSignals += builder.command().toList()
                                }
                                ProcessBuilder("/bin/true").start()
                            },
                        )

                    val result = assertIs<SecretToolResult.Completed>(executor.execute(executable.toFile(), listOf("lookup")))
                    assertEquals(0, result.exitCode)
                    assertTrue(capturedSignals.isEmpty(), "Expected no /bin/kill signal for pid=$unsafePid, got $capturedSignals")
                }

                val capturedValidSignals = mutableListOf<List<String>>()
                val validExecutor =
                    SecretToolExecutor(
                        timeoutMillis = 5_000,
                        cleanupMillis = 200,
                        launchProcess = { command -> PidOverrideProcess(ProcessBuilder(command).start(), 4242L) },
                        signalLauncher = { builder ->
                            synchronized(capturedValidSignals) {
                                capturedValidSignals += builder.command().toList()
                            }
                            ProcessBuilder("/bin/true").start()
                        },
                    )
                val validResult = assertIs<SecretToolResult.Completed>(validExecutor.execute(executable.toFile(), listOf("lookup")))
                assertEquals(0, validResult.exitCode)
                assertEquals(
                    listOf(
                        listOf("/bin/kill", "-TERM", "--", "-4242"),
                        listOf("/bin/kill", "-KILL", "--", "-4242"),
                    ),
                    capturedValidSignals,
                )
            }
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
    ) {
        val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
        val directory = Files.createTempDirectory(scratch, "zephyr-secret-tool-")
        val executable = directory.resolve("secret-tool-fixture")
        Files.writeString(executable, "#!/bin/sh\n$body\n")
        check(executable.toFile().setExecutable(true))
        try {
            test(executable)
        } finally {
            // Keep failing regressions hermetic too: terminate only PIDs recorded by this scratch fixture.
            Files.newDirectoryStream(directory).use { paths ->
                paths.filter { it.toString().endsWith(".pid") || it.toString().endsWith(".child") }.forEach { file ->
                    Files.readString(file).toLongOrNull()?.let { pid ->
                        if (isProcessAlive(pid)) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                    }
                }
            }
            directory.toFile().deleteRecursively()
        }
    }
}
