package com.worxbend.zephyr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PlatformJvmTest {
    @Test
    fun readGsettingsIgnoresStderrAndNonZeroExitCodes() =
        runBlocking {
            withExecutable("printf 'dark\\n' >&2; exit 1") { executable ->
                assertNull(readGsettings("org.gnome.desktop.interface", "color-scheme", executable = executable.toFile()))
            }
            withExecutable("printf 'prefer-dark\\n' >&2; printf \"'default'\\n\"") { executable ->
                assertEquals(
                    "'default'",
                    readGsettings("org.gnome.desktop.interface", "color-scheme", executable = executable.toFile())?.trim(),
                )
            }
            assertNull(
                readGsettings(
                    "org.gnome.desktop.interface",
                    "color-scheme",
                    executable = File("/nonexistent/zephyr-gsettings"),
                ),
            )
        }

    @Test
    fun readGsettingsTerminatesTimedOutAndCancelledSubprocesses() =
        runBlocking {
            withExecutable("printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"; exec sleep 30") { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 500L,
                        )
                    }
                try {
                    val pidFile = Path.of("$executable.pid")
                    val pid = awaitPidFile(pidFile, 5.seconds)
                    assertNull(result.await())
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid))
                } finally {
                    result.cancelAndJoin()
                }
            }

            withExecutable("printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"; exec sleep 30") { executable ->
                val entered = CompletableDeferred<Unit>()
                val job =
                    launch {
                        entered.complete(Unit)
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 10_000L,
                        )
                        error("Cancellation was swallowed")
                    }
                try {
                    entered.await()
                    val pidFile = Path.of("$executable.pid")
                    val pid = awaitPidFile(pidFile, 5.seconds)
                    job.cancelAndJoin()
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid))
                } finally {
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun readGsettingsChecksCanExecuteOffCallerThread() =
        runBlocking {
            val callerThreadName = "zephyr-platform-caller-test"
            val callerDispatcher =
                Executors
                    .newSingleThreadExecutor { runnable -> Thread(runnable, callerThreadName) }
                    .asCoroutineDispatcher()
            try {
                val callerThread = AtomicReference<Thread>()
                val canExecuteThread = AtomicReference<Thread>()
                val probeExecutable =
                    object : File("/nonexistent/zephyr-gsettings-probe") {
                        override fun canExecute(): Boolean {
                            canExecuteThread.set(Thread.currentThread())
                            return false
                        }
                    }

                val result =
                    withContext(callerDispatcher) {
                        callerThread.set(Thread.currentThread())
                        assertTrue(Thread.currentThread().name.startsWith(callerThreadName))
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = probeExecutable,
                        )
                    }

                assertNull(result)
                assertNotNull(canExecuteThread.get())
                assertTrue(canExecuteThread.get() !== callerThread.get(), "executable.canExecute() must run on Dispatchers.IO")
            } finally {
                callerDispatcher.close()
            }
        }

    @Test
    fun readGsettingsCapsStdoutAtConfiguredByteLimit() =
        runBlocking {
            withExecutable("head -c 16384 /dev/zero | tr '\\0' 'a'") { executable ->
                val defaultCapped =
                    assertNotNull(
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                        ),
                    )
                assertEquals(4 * 1024, defaultCapped.toByteArray(StandardCharsets.UTF_8).size)
                assertEquals("a".repeat(4 * 1024), defaultCapped)

                val customCapped =
                    assertNotNull(
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            maxOutputBytes = 128,
                        ),
                    )
                assertEquals(128, customCapped.toByteArray(StandardCharsets.UTF_8).size)
                assertEquals("a".repeat(128), customCapped)
            }
        }

    @Test
    fun readGsettingsRejectsNonPositiveTimeoutAndMaxOutputBytes() =
        runBlocking {
            for (invalidTimeout in listOf(0L, -1L, -250L)) {
                val failure =
                    assertFailsWith<IllegalArgumentException> {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = File("/nonexistent/zephyr-gsettings"),
                            timeoutMillis = invalidTimeout,
                        )
                    }
                assertEquals("Timeout must be positive.", failure.message)
            }
            for (invalidLimit in listOf(0, -1, -128)) {
                assertFailsWith<IllegalArgumentException> {
                    readGsettings(
                        "org.gnome.desktop.interface",
                        "color-scheme",
                        executable = File("/nonexistent/zephyr-gsettings"),
                        maxOutputBytes = invalidLimit,
                    )
                }
            }
        }

    @Test
    fun readGsettingsTerminatesLingeringDescendantHoldingStdoutOpenWithinDeadline() =
        runBlocking {
            val body =
                "sleep 30 &\n" +
                    "child_pid=\$!\n" +
                    "printf '%s' \"\$child_pid\" > \"\$0.child.pid.tmp\" && mv \"\$0.child.pid.tmp\" \"\$0.child.pid\"\n" +
                    "printf \"'prefer-dark'\\n\"\n" +
                    "exit 0\n"
            withExecutable(body) { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 300L,
                        )
                    }
                try {
                    val childPid = awaitPidFile(Path.of("$executable.child.pid"), 5.seconds)
                    assertNull(result.await(), "Lingering descendant holding stdout open must time out and return null")
                    awaitProcessStopped(childPid, 5.seconds)
                    assertFalse(isProcessAlive(childPid), "Lingering descendant must be forcibly terminated")
                } finally {
                    result.cancelAndJoin()
                }
            }
        }

    @Test
    fun readGsettingsDrainsLargeOutputConcurrentlyWithoutDeadlockAndTerminatesOverflowingProcess() =
        runBlocking {
            val body =
                "printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"\n" +
                    "exec yes a\n"
            withExecutable(body) { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            maxOutputBytes = 256,
                        )
                    }
                try {
                    val pid = awaitPidFile(Path.of("$executable.pid"), 5.seconds)
                    val output = assertNotNull(result.await())
                    assertEquals(256, output.toByteArray(StandardCharsets.UTF_8).size)
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Overflowing process must be terminated once maxOutputBytes is reached")
                } finally {
                    result.cancelAndJoin()
                }
            }
        }

    @Test
    fun readGsettingsTreatsCleanlyExitedHelperChildAsNormalCompletionWithoutGroupKill() =
        runBlocking {
            val helper = ProcessBuilder("/usr/bin/true").start()
            assertTrue(helper.waitFor(5, TimeUnit.SECONDS))
            val exitedHandle = helper.toHandle()
            assertFalse(exitedHandle.isAlive)

            withExecutable("exit 0") { executable ->
                val signalCalls = mutableListOf<List<String>>()
                val output =
                    readGsettings(
                        schema = "org.gnome.desktop.interface",
                        key = "color-scheme",
                        executable = executable.toFile(),
                        timeoutMillis = 5_000L,
                        launchProcess = {
                            FakeGsettingsProcess(
                                stdout = ByteArrayInputStream("'prefer-dark'\n".toByteArray(StandardCharsets.UTF_8)),
                                descendantHandles = listOf(exitedHandle),
                            )
                        },
                        signalLauncher = { builder ->
                            synchronized(signalCalls) {
                                signalCalls += builder.command().toList()
                            }
                            CompletedProcess()
                        },
                    )
                assertEquals("'prefer-dark'", output?.trim())
                assertTrue(signalCalls.isEmpty(), "Cleanly exited helper child must not trigger process-group kill: $signalCalls")
            }
        }

    @Test
    fun readGsettingsInterruptsBlockedReaderAndOffloadsBlockingStreamCloseOnTimeout() =
        runBlocking {
            withExecutable("exit 0") { executable ->
                val readEntered = CountDownLatch(1)
                val readerInterrupted = CountDownLatch(1)
                val closeEntered = CountDownLatch(1)
                val releaseClose = CountDownLatch(1)
                val releaseRead = CountDownLatch(1)
                val closeCalledOnCallerThread = AtomicBoolean(false)
                val callerThread = Thread.currentThread()

                val blockingInput =
                    object : InputStream() {
                        override fun read(): Int {
                            readEntered.countDown()
                            try {
                                releaseRead.await(10, TimeUnit.SECONDS)
                            } catch (_: InterruptedException) {
                                readerInterrupted.countDown()
                                throw IOException("reader interrupted")
                            }
                            return -1
                        }

                        override fun read(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ): Int = read()

                        override fun close() {
                            if (Thread.currentThread() === callerThread) {
                                closeCalledOnCallerThread.set(true)
                            }
                            closeEntered.countDown()
                            releaseClose.await(10, TimeUnit.SECONDS)
                        }
                    }

                val fakeProcess = FakeGsettingsProcess(stdout = blockingInput, initiallyAlive = true)
                try {
                    val startedNanos = System.nanoTime()
                    val result =
                        readGsettings(
                            schema = "org.gnome.desktop.interface",
                            key = "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 50L,
                            launchProcess = { fakeProcess },
                            signalLauncher = { CompletedProcess() },
                        )
                    val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000
                    assertNull(result)
                    assertTrue(elapsedMillis < 3_000L, "Blocking stream close must be offloaded to daemon thread, took ${elapsedMillis}ms")
                    assertTrue(readEntered.await(5, TimeUnit.SECONDS))
                    assertTrue(readerInterrupted.await(5, TimeUnit.SECONDS), "Blocked reader thread must be interrupted on timeout")
                    assertTrue(closeEntered.await(5, TimeUnit.SECONDS), "Stream close daemon should run")
                    assertFalse(closeCalledOnCallerThread.get(), "Stream close must not block caller thread")
                } finally {
                    releaseRead.countDown()
                    releaseClose.countDown()
                    fakeProcess.destroyForcibly()
                }
            }
        }

    @Test
    fun readGsettingsSignalsProcessGroupBeforeForciblyDestroyingLeaderAndDescendants() =
        runBlocking {
            withExecutable("exit 0") { executable ->
                val events = mutableListOf<String>()
                val fakeDescendant =
                    object : ProcessHandle {
                        private val alive = AtomicBoolean(true)

                        override fun pid(): Long = 42_425L

                        override fun parent(): Optional<ProcessHandle> = Optional.empty()

                        override fun children(): Stream<ProcessHandle> = Stream.empty()

                        override fun descendants(): Stream<ProcessHandle> = Stream.empty()

                        override fun info(): ProcessHandle.Info = ProcessHandle.current().info()

                        override fun onExit(): CompletableFuture<ProcessHandle> = CompletableFuture.completedFuture(this)

                        override fun supportsNormalTermination(): Boolean = true

                        override fun destroy(): Boolean = destroyForcibly()

                        override fun destroyForcibly(): Boolean {
                            synchronized(events) { events += "destroy-descendant" }
                            alive.set(false)
                            return true
                        }

                        override fun isAlive(): Boolean = alive.get()

                        override fun compareTo(other: ProcessHandle): Int = pid().compareTo(other.pid())
                    }
                val fakeProcess =
                    FakeGsettingsProcess(
                        stdout = ByteArrayInputStream("x".repeat(64).toByteArray(StandardCharsets.UTF_8)),
                        descendantHandles = listOf(fakeDescendant),
                        initiallyAlive = true,
                        onDestroyForcibly = { synchronized(events) { events += "destroy-process" } },
                    )

                val result =
                    readGsettings(
                        schema = "org.gnome.desktop.interface",
                        key = "color-scheme",
                        executable = executable.toFile(),
                        timeoutMillis = 5_000L,
                        maxOutputBytes = 8,
                        launchProcess = { fakeProcess },
                        signalLauncher = { builder ->
                            synchronized(events) { events += "signal-group:${builder.command().last()}" }
                            CompletedProcess()
                        },
                    )

                assertEquals("x".repeat(8), result)
                val snapshot = synchronized(events) { events.toList() }
                assertEquals(
                    listOf("signal-group:-42424", "destroy-descendant", "destroy-process"),
                    snapshot,
                )
            }
        }

    @Test
    fun readGsettingsSkipsGroupKillWhenCappedOutputProcessAndDescendantsAlreadyExited() =
        runBlocking {
            val helper = ProcessBuilder("/usr/bin/true").start()
            assertTrue(helper.waitFor(5, TimeUnit.SECONDS))
            val exitedHandle = helper.toHandle()
            assertFalse(exitedHandle.isAlive)

            withExecutable("exit 0") { executable ->
                val signalCalls = mutableListOf<List<String>>()
                val output =
                    readGsettings(
                        schema = "org.gnome.desktop.interface",
                        key = "color-scheme",
                        executable = executable.toFile(),
                        timeoutMillis = 5_000L,
                        maxOutputBytes = 8,
                        launchProcess = {
                            FakeGsettingsProcess(
                                stdout = ByteArrayInputStream("abcdefghijkl".toByteArray(StandardCharsets.UTF_8)),
                                descendantHandles = listOf(exitedHandle),
                                initiallyAlive = false,
                                exitCode = 0,
                            )
                        },
                        signalLauncher = { builder ->
                            synchronized(signalCalls) { signalCalls += builder.command().toList() }
                            CompletedProcess()
                        },
                    )
                assertEquals("abcdefgh", output)
                assertTrue(signalCalls.isEmpty(), "Cleanly exited capped process must not trigger group kill: $signalCalls")

                val nonZeroSignals = mutableListOf<List<String>>()
                val nonZeroOutput =
                    readGsettings(
                        schema = "org.gnome.desktop.interface",
                        key = "color-scheme",
                        executable = executable.toFile(),
                        timeoutMillis = 5_000L,
                        maxOutputBytes = 8,
                        launchProcess = {
                            FakeGsettingsProcess(
                                stdout = ByteArrayInputStream("abcdefghijkl".toByteArray(StandardCharsets.UTF_8)),
                                descendantHandles = listOf(exitedHandle),
                                initiallyAlive = false,
                                exitCode = 1,
                            )
                        },
                        signalLauncher = { builder ->
                            synchronized(nonZeroSignals) { nonZeroSignals += builder.command().toList() }
                            CompletedProcess()
                        },
                    )
                assertNull(nonZeroOutput)
                assertTrue(nonZeroSignals.isEmpty(), "Exited non-zero capped process with no live descendants must not trigger group kill")
            }
        }

    @Test
    fun readGsettingsSkipsGroupKillAfterCleanLeaderExitOnReadErrorAndCancellationWhileStillKillingOrphans() =
        runBlocking {
            withExecutable("exit 0") { executable ->
                val procRoot = testScratchDirectory("zephyr-gsettings-proc-")
                try {
                    // Read error after clean leader exit with no live session members skips group kill.
                    val failingInput =
                        object : InputStream() {
                            override fun read(): Int = throw IOException("synthetic stdout read failure")

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int = throw IOException("synthetic stdout read failure")
                        }
                    val readErrorSignals = mutableListOf<List<String>>()
                    val readErrorResult =
                        readGsettings(
                            schema = "org.gnome.desktop.interface",
                            key = "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            launchProcess = { FakeGsettingsProcess(stdout = failingInput, initiallyAlive = false) },
                            signalLauncher = { builder ->
                                synchronized(readErrorSignals) { readErrorSignals += builder.command().toList() }
                                CompletedProcess()
                            },
                            procRoot = procRoot,
                        )
                    assertNull(readErrorResult)
                    assertTrue(
                        readErrorSignals.isEmpty(),
                        "Expected no group kill on read error after clean leader exit with no live members: $readErrorSignals",
                    )

                    // Cancellation after clean leader exit with no live session members skips group kill.
                    val readEntered = CompletableDeferred<Unit>()
                    val releaseRead = CountDownLatch(1)
                    val blockingInput =
                        object : InputStream() {
                            override fun read(): Int {
                                readEntered.complete(Unit)
                                try {
                                    releaseRead.await(10, TimeUnit.SECONDS)
                                } catch (_: InterruptedException) {
                                    throw IOException("interrupted")
                                }
                                return -1
                            }

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int = read()
                        }
                    val cancelSignals = mutableListOf<List<String>>()
                    val cancelJob =
                        launch {
                            readGsettings(
                                schema = "org.gnome.desktop.interface",
                                key = "color-scheme",
                                executable = executable.toFile(),
                                timeoutMillis = 5_000L,
                                launchProcess = { FakeGsettingsProcess(stdout = blockingInput, initiallyAlive = false) },
                                signalLauncher = { builder ->
                                    synchronized(cancelSignals) { cancelSignals += builder.command().toList() }
                                    CompletedProcess()
                                },
                                procRoot = procRoot,
                            )
                        }
                    try {
                        withTimeout(5.seconds) { readEntered.await() }
                        cancelJob.cancelAndJoin()
                    } finally {
                        releaseRead.countDown()
                        cancelJob.cancelAndJoin()
                    }
                    assertTrue(
                        cancelSignals.isEmpty(),
                        "Expected no group kill on cancellation after clean leader exit with no live members: $cancelSignals",
                    )

                    // Orphaned live session member (even with malformed UTF-8 comm) in /proc still triggers group kill.
                    val orphanDir = Files.createDirectory(procRoot.resolve("42425"))
                    val liveStat =
                        "42425 (trunc".toByteArray(StandardCharsets.ISO_8859_1) +
                            byteArrayOf(0xC3.toByte(), 0x28) +
                            ") S 1 42424 42424 0 -1 0\n".toByteArray(StandardCharsets.ISO_8859_1)
                    Files.write(orphanDir.resolve("stat"), liveStat)
                    val orphanSignals = mutableListOf<List<String>>()
                    assertNull(
                        readGsettings(
                            schema = "org.gnome.desktop.interface",
                            key = "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            launchProcess = { FakeGsettingsProcess(stdout = failingInput, initiallyAlive = false) },
                            signalLauncher = { builder ->
                                synchronized(orphanSignals) { orphanSignals += builder.command().toList() }
                                CompletedProcess()
                            },
                            procRoot = procRoot,
                        ),
                    )
                    assertEquals(listOf(listOf("/bin/kill", "-KILL", "--", "-42424")), orphanSignals)

                    // Zombie member in /proc does not trigger group kill.
                    val zombieStat =
                        "42425 (trunc".toByteArray(StandardCharsets.ISO_8859_1) +
                            byteArrayOf(0xC3.toByte(), 0x28) +
                            ") Z 1 42424 42424 0 -1 0\n".toByteArray(StandardCharsets.ISO_8859_1)
                    Files.write(orphanDir.resolve("stat"), zombieStat)
                    val zombieSignals = mutableListOf<List<String>>()
                    assertNull(
                        readGsettings(
                            schema = "org.gnome.desktop.interface",
                            key = "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            launchProcess = { FakeGsettingsProcess(stdout = failingInput, initiallyAlive = false) },
                            signalLauncher = { builder ->
                                synchronized(zombieSignals) { zombieSignals += builder.command().toList() }
                                CompletedProcess()
                            },
                            procRoot = procRoot,
                        ),
                    )
                    assertTrue(zombieSignals.isEmpty(), "Expected zombie member not to trigger group kill: $zombieSignals")

                    // Unavailable /proc falls back to signaling group kill.
                    val missingProcSignals = mutableListOf<List<String>>()
                    assertNull(
                        readGsettings(
                            schema = "org.gnome.desktop.interface",
                            key = "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            launchProcess = { FakeGsettingsProcess(stdout = failingInput, initiallyAlive = false) },
                            signalLauncher = { builder ->
                                synchronized(missingProcSignals) { missingProcSignals += builder.command().toList() }
                                CompletedProcess()
                            },
                            procRoot = procRoot.resolve("missing-proc"),
                        ),
                    )
                    assertEquals(listOf(listOf("/bin/kill", "-KILL", "--", "-42424")), missingProcSignals)
                } finally {
                    procRoot.toFile().deleteRecursively()
                }
            }

            // Real process: leader exits immediately while orphaned descendant stays alive; cancellation still kills orphan.
            val orphanBody =
                "sleep 30 &\n" +
                    "child_pid=\$!\n" +
                    "printf '%s' \"\$child_pid\" > \"\$0.child.pid.tmp\" && mv \"\$0.child.pid.tmp\" \"\$0.child.pid\"\n" +
                    "exit 0\n"
            withExecutable(orphanBody) { executable ->
                val job =
                    launch {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 10_000L,
                        )
                    }
                try {
                    val childPid = awaitPidFile(Path.of("$executable.child.pid"), 5.seconds)
                    job.cancelAndJoin()
                    awaitProcessStopped(childPid, 5.seconds)
                    assertFalse(isProcessAlive(childPid), "Orphaned descendant must still be killed on cancellation after leader exit")
                } finally {
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun readGsettingsSnapshotsExitStateOnceWhenOutputLimitIsReached() =
        runBlocking {
            withExecutable("exit 0") { executable ->
                val isAliveCalls = AtomicInteger(0)
                val racingProcess =
                    object : FakeGsettingsProcess(
                        stdout = ByteArrayInputStream("abcdefghijkl".toByteArray(StandardCharsets.UTF_8)),
                        initiallyAlive = true,
                        exitCode = 1,
                    ) {
                        override fun onExit(): CompletableFuture<Process> = CompletableFuture()

                        override fun isAlive(): Boolean =
                            if (isAliveCalls.incrementAndGet() == 1) {
                                true
                            } else {
                                super.destroy()
                                false
                            }
                    }

                val output =
                    readGsettings(
                        schema = "org.gnome.desktop.interface",
                        key = "color-scheme",
                        executable = executable.toFile(),
                        timeoutMillis = 5_000L,
                        maxOutputBytes = 8,
                        launchProcess = { racingProcess },
                        signalLauncher = { CompletedProcess() },
                    )
                assertEquals("abcdefgh", output)
            }
        }

    private open class FakeGsettingsProcess(
        private val stdout: InputStream,
        private val descendantHandles: List<ProcessHandle> = emptyList(),
        initiallyAlive: Boolean = false,
        private val exitCode: Int = 0,
        private val onDestroyForcibly: () -> Unit = {},
    ) : Process() {
        private val alive = AtomicBoolean(initiallyAlive)
        private val exited = CountDownLatch(if (initiallyAlive) 1 else 0)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            exited.await()
            return exitCode
        }

        override fun exitValue(): Int {
            if (alive.get()) throw IllegalThreadStateException("still alive")
            return exitCode
        }

        override fun destroy() {
            alive.set(false)
            exited.countDown()
        }

        override fun destroyForcibly(): Process {
            onDestroyForcibly()
            destroy()
            return this
        }

        override fun isAlive(): Boolean = alive.get()

        override fun pid(): Long = 42_424L

        override fun descendants(): Stream<ProcessHandle> = descendantHandles.stream()
    }

    private suspend fun withExecutable(
        body: String,
        test: suspend (Path) -> Unit,
    ) = withScratchExecutable("zephyr-gsettings-", "gsettings-fixture", body, test)
}
