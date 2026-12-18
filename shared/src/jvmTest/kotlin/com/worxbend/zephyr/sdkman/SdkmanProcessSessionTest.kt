package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.CompletedProcess
import com.worxbend.zephyr.awaitPidFile
import com.worxbend.zephyr.awaitProcessStopped
import com.worxbend.zephyr.isProcessAlive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SdkmanProcessSessionTest {
    @Test
    fun cancellationBeforeExecutionNeverLaunches() =
        runBlocking {
            var launched = false
            val job =
                async(start = CoroutineStart.LAZY) {
                    SdkmanProcessSession {
                        launched = true
                        it.start()
                    }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 2.seconds)
                }
            job.cancelAndJoin()
            assertTrue(!launched)
        }

    @Test
    fun cancellationDuringBlockedLaunchDoesNotBlockAndKillsLateProcess() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val launched = CompletableDeferred<Process>()
            val session =
                SdkmanProcessSession { builder ->
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    builder.start().also { launched.complete(it) }
                }
            val job = async(Dispatchers.Default) { session.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 30.seconds) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                job.cancel()
                withTimeout(5.seconds) { job.join() }
                assertTrue(job.isCancelled)
                assertEquals(1L, release.count, "Cancellation must finish while launch latch is still held")
                assertFalse(launched.isCompleted, "Late process must not have launched before cancellation finished")
                release.countDown()
                val process = withTimeout(5.seconds) { launched.await() }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Late process must be terminated")
                assertFalse(process.isAlive)
            } finally {
                release.countDown()
                if (launched.isCompleted) {
                    launched.await().destroyForcibly()
                }
                job.cancelAndJoin()
            }
        }

    @Test
    fun deadlineIncludesBlockedLaunchAndLateProcessCleanup() =
        runBlocking {
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val launched = CompletableDeferred<Process>()
            try {
                val started = System.nanoTime()
                val result =
                    SdkmanProcessSession { builder ->
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                        builder.start().also { launched.complete(it) }
                    }.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 100.milliseconds)
                assertEquals(0L, entered.count)
                assertTrue(result.timedOut)
                assertEquals(1L, release.count, "Deadline must complete while launch latch is still held")
                assertFalse(launched.isCompleted)
                assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000, "Deadline exceeded its ceiling bound")
                release.countDown()
                val process = withTimeout(5.seconds) { launched.await() }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Late process must be terminated")
                assertFalse(process.isAlive)
            } finally {
                release.countDown()
                if (launched.isCompleted) {
                    launched.await().destroyForcibly()
                }
            }
        }

    @Test
    fun cancellationAndTimeoutTerminateTermIgnoringDescendants() =
        runBlocking {
            for (cancel in listOf(true, false)) {
                val root = sdkmanTestDirectory("sdkman-process-tree-")
                val pidFile = root.resolve("child.pid")
                val pidTempFile = root.resolve("child.pid.tmp")
                val child = AtomicReference<ProcessHandle?>()
                val job =
                    async(Dispatchers.Default) {
                        SdkmanProcessSession().execute(
                            listOf(
                                "/bin/bash",
                                "-c",
                                """
                                /bin/bash -c 'trap "" TERM; printf "%s" "${'$'}${'$'}" > "${'$'}1.tmp" && mv "${'$'}1.tmp" "${'$'}1"; while true; do sleep 1; done' _ '$pidFile' &
                                wait
                                """.trimIndent(),
                            ),
                            emptyMap(),
                            if (cancel) 30.seconds else 3.seconds,
                        )
                    }
                try {
                    val pid = awaitPidFile(pidFile, 5.seconds)
                    child.set(ProcessHandle.of(pid).orElse(null))
                    if (cancel) job.cancelAndJoin() else assertTrue(job.await().timedOut)
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Descendant must no longer execute")
                } finally {
                    job.cancelAndJoin()
                    child.get()?.destroyForcibly()
                    Files.deleteIfExists(pidTempFile)
                    Files.deleteIfExists(pidFile)
                    Files.delete(root)
                }
            }
        }

    @Test
    fun inheritedPipesCannotBlockCleanupEvenWhenAChildStartsANewSession() =
        runBlocking {
            // This specific escape fixture needs Linux setsid; the portable owner
            // has a separate, platform-independent Bash regression below.
            if (!Files.isExecutable(Path.of("/usr/bin/setsid"))) return@runBlocking
            val root = sdkmanTestDirectory("sdkman-detached-pipes-")
            val pidFile = root.resolve("detached.pid")
            val pidTempFile = root.resolve("detached.pid.tmp")
            val detachedScript = root.resolve("detached.sh")
            try {
                Files.writeString(
                    detachedScript,
                    "printf '%s' \"${'$'}${'$'}\" > '$pidTempFile' && mv '$pidTempFile' '$pidFile'\nexec sleep 30\n",
                )
                val started = System.nanoTime()
                val result =
                    SdkmanProcessSession().execute(
                        listOf(
                            "/bin/bash",
                            "-c",
                            """
                            /usr/bin/setsid /bin/bash -c '/bin/bash "$detachedScript" & exit 0' &
                            while [ ! -f '$pidFile' ]; do sleep 0.01; done
                            exit 0
                            """.trimIndent(),
                        ),
                        emptyMap(),
                        5.seconds,
                    )
                assertEquals(0, result.exitCode, result.stderr)
                assertFalse(result.timedOut)
                assertTrue(result.outputIncomplete, "Drain deadline overrun must flag outputIncomplete")
                assertTrue(Files.exists(pidFile), "Detached child must publish its PID before leader exits")
                assertTrue(
                    (System.nanoTime() - started) / 1_000_000 < 10_000,
                    "Process.destroy stream closing must not block the supervisor",
                )
            } finally {
                if (Files.exists(pidFile)) {
                    Files
                        .readString(pidFile)
                        .trim()
                        .toLongOrNull()
                        ?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
                }
                Files.deleteIfExists(pidTempFile)
                Files.deleteIfExists(pidFile)
                Files.deleteIfExists(detachedScript)
                Files.delete(root)
            }
        }

    @Test
    fun portableSessionKillsOrphansHoldingInheritedPipesAfterLeaderExit() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-portable-session-")
            val pidFile = root.resolve("orphan.pid")
            val pidTempFile = root.resolve("orphan.pid.tmp")
            var pid: Long? = null
            try {
                val result =
                    SdkmanProcessSession(isolatedGroup = false).execute(
                        listOf(
                            "/bin/bash",
                            "-c",
                            """
                            /bin/bash -c 'trap "" TERM; printf "%s" "${'$'}${'$'}" > "${'$'}1.tmp" && mv "${'$'}1.tmp" "${'$'}1"; while true; do sleep 1; done' _ '$pidFile' &
                            while [ ! -f '$pidFile' ]; do sleep 0.01; done
                            exit 0
                            """.trimIndent(),
                        ),
                        emptyMap(),
                        5.seconds,
                    )
                assertEquals(0, result.exitCode, result.stderr)
                val childPid = awaitPidFile(pidFile, 5.seconds)
                pid = childPid
                awaitProcessStopped(childPid, 5.seconds)
                assertFalse(isProcessAlive(childPid), "Orphan must no longer execute")
            } finally {
                pid?.let { ProcessHandle.of(it).ifPresent { handle -> handle.destroyForcibly() } }
                Files.deleteIfExists(pidTempFile)
                Files.deleteIfExists(pidFile)
                Files.delete(root)
            }
        }

    @Test
    fun unusedStandardInputIsClosedRatherThanLeavingCommandsWaitingForInput() =
        runBlocking {
            val result =
                SdkmanProcessSession().execute(
                    listOf("/bin/bash", "-c", "if read -r value; then exit 9; else echo eof; fi"),
                    emptyMap(),
                    5.seconds,
                )
            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("eof", result.stdout.trim())
        }

    @Test
    fun boundsOutputWhileDrainingBothStreams() =
        runBlocking {
            val result =
                SdkmanProcessSession().execute(
                    listOf("/bin/bash", "-c", "for ((i=0;i<20000;i++)); do printf '%0100d' 0; printf '%0100d' 0 >&2; done"),
                    emptyMap(),
                    5.seconds,
                )
            assertEquals(0, result.exitCode)
            assertEquals(1_048_576, result.stdout.length)
            assertTrue(result.outputIncomplete)
            assertTrue(result.stderr.contains("Command output was truncated."))
        }

    @Test
    fun fastExitDrainsStdoutToEofBeforeClosingPipes() =
        runBlocking {
            repeat(20) { iteration ->
                val expected = "fast-exit-payload-$iteration"
                val result =
                    SdkmanProcessSession().execute(
                        listOf("/bin/bash", "-c", "printf '%s' '$expected'"),
                        emptyMap(),
                        10.seconds,
                    )
                assertEquals(0, result.exitCode, result.stderr)
                assertEquals(expected, result.stdout, "Iteration $iteration lost stdout during fast exit")
            }

            val closedBeforeEof = AtomicBoolean(false)
            val reachedEof = AtomicBoolean(false)
            val result =
                SdkmanProcessSession { builder ->
                    val delegate = builder.start()
                    val delayedStdout =
                        object : FilterInputStream(delegate.inputStream) {
                            private var firstRead = true

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int {
                                if (firstRead) {
                                    firstRead = false
                                    assertTrue(delegate.waitFor(5, TimeUnit.SECONDS))
                                }
                                val count = super.read(b, off, len)
                                if (count < 0) reachedEof.set(true)
                                return count
                            }

                            override fun close() {
                                if (!reachedEof.get()) closedBeforeEof.set(true)
                                super.close()
                            }
                        }
                    SpyProcess(delegate, customInputStream = delayedStdout)
                }.execute(listOf("/bin/bash", "-c", "printf 'complete-output'"), emptyMap(), 10.seconds)

            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("complete-output", result.stdout)
            assertFalse(result.outputIncomplete)
            assertTrue(reachedEof.get(), "Stdout pump should reach natural EOF")
            assertFalse(closedBeforeEof.get(), "Stdout pipe must not be closed before pump drains to EOF")
        }

    @Test
    fun lateLaunchAbandonmentClosesStdoutAndStderrPipesAsynchronously() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stdoutClosed = CountDownLatch(1)
            val stderrClosed = CountDownLatch(1)
            val launched = CompletableDeferred<Process>()
            try {
                val result =
                    SdkmanProcessSession { builder ->
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                        val delegate = builder.start()
                        SpyProcess(
                            delegate = delegate,
                            customInputStream =
                                object : FilterInputStream(delegate.inputStream) {
                                    override fun close() {
                                        stdoutClosed.countDown()
                                        super.close()
                                    }
                                },
                            customErrorStream =
                                object : FilterInputStream(delegate.errorStream) {
                                    override fun close() {
                                        stderrClosed.countDown()
                                        super.close()
                                    }
                                },
                        ).also { launched.complete(it) }
                    }.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 100.milliseconds)

                assertEquals(0L, entered.count)
                assertTrue(result.timedOut)
                assertEquals(1L, release.count, "Deadline must complete while launch latch is still held")
                release.countDown()
                assertTrue(stdoutClosed.await(5, TimeUnit.SECONDS), "Late-launch stdout pipe must be closed")
                assertTrue(stderrClosed.await(5, TimeUnit.SECONDS), "Late-launch stderr pipe must be closed")
                val process = withTimeout(5.seconds) { launched.await() }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Late-launched process must be terminated")
                assertFalse(process.isAlive)
            } finally {
                release.countDown()
                if (launched.isCompleted) {
                    launched.await().destroyForcibly()
                }
            }
        }

    @Test
    fun propagatesNonExceptionThrowablesFromLaunch() =
        runBlocking {
            val error =
                assertFailsWith<AssertionError> {
                    SdkmanProcessSession {
                        throw AssertionError("fatal launch error")
                    }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 2.seconds)
                }
            assertEquals("fatal launch error", error.message)
        }

    @Test
    fun recordsUnexpectedStreamReadErrors() =
        runBlocking {
            val result =
                SdkmanProcessSession { builder ->
                    val delegate = builder.start()
                    val failingStdout =
                        object : InputStream() {
                            override fun read(): Int = throw IOException("simulated read error")

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int = throw IOException("simulated read error")
                        }
                    SpyProcess(delegate, customInputStream = failingStdout)
                }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 10.seconds)

            assertEquals(0, result.exitCode)
            assertTrue(result.outputIncomplete)
            assertTrue(result.stderr.contains("Command output could not be read completely."))
        }

    @Test
    fun marksOutputIncompleteWhenDrainExceedsCleanupDeadline() =
        runBlocking {
            val releaseRead = CountDownLatch(1)
            try {
                val result =
                    SdkmanProcessSession { builder ->
                        val delegate = builder.start()
                        val stalledStdout =
                            object : InputStream() {
                                override fun read(): Int {
                                    releaseRead.await(5, TimeUnit.SECONDS)
                                    return -1
                                }

                                override fun read(
                                    b: ByteArray,
                                    off: Int,
                                    len: Int,
                                ): Int {
                                    releaseRead.await(5, TimeUnit.SECONDS)
                                    return -1
                                }
                            }
                        SpyProcess(delegate, customInputStream = stalledStdout)
                    }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 10.seconds)

                assertEquals(0, result.exitCode)
                assertFalse(result.timedOut)
                assertTrue(result.outputIncomplete)
                assertTrue(result.stderr.contains("Command output draining exceeded its cleanup deadline."))
            } finally {
                releaseRead.countDown()
            }
        }

    @Test
    fun launchTransitionIsAtomicAcrossHealthyLaunchAndCheckedLaunchFailure() =
        runBlocking {
            repeat(50) { iteration ->
                val expected = "atomic-launch-$iteration"
                val result =
                    SdkmanProcessSession { builder ->
                        Thread.yield()
                        builder.start()
                    }.execute(listOf("/bin/bash", "-c", "printf '%s' '$expected'"), emptyMap(), 5.seconds)
                assertEquals(0, result.exitCode, "Iteration $iteration failed: ${result.stderr}")
                assertFalse(result.timedOut)
                assertEquals(expected, result.stdout)
            }

            // The command deadline exceeds the watchdog, so waiting for it instead of failing fast is detected.
            val started = System.nanoTime()
            val failureResult =
                SdkmanProcessSession {
                    throw IOException("simulated launch failure")
                }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 30.seconds)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000L

            assertEquals(-1, failureResult.exitCode)
            assertFalse(failureResult.timedOut)
            assertTrue(failureResult.stderr.contains("Command could not be launched or completed."))
            assertTrue(elapsedMillis < 10_000L, "Checked launch failure should complete promptly: $elapsedMillis ms")
        }

    @Test
    fun supervisorExclusivelyOwnsTerminationAndPreservesObservedDescendantsAfterPublish() =
        runBlocking {
            val enteredStdinClose = CountDownLatch(1)
            val releaseStdinClose = CountDownLatch(1)
            val stdinCloseFinished = CountDownLatch(1)
            val descendantObserved = CountDownLatch(1)
            val descendantDestroyed = CountDownLatch(1)
            val supervisorEnteredWait = CountDownLatch(1)
            val releaseSupervisorWait = CountDownLatch(1)
            val supervisorReleasingToFinally = AtomicBoolean(false)
            val leaderDestroyedBeforeSupervisorFinally = AtomicBoolean(false)
            val launched = AtomicReference<Process?>()

            val session =
                SdkmanProcessSession(isolatedGroup = false) { builder ->
                    val delegate = builder.start()
                    val firstStdinClose = AtomicBoolean(true)
                    val firstWaitFor = AtomicBoolean(true)
                    val trackedDescendant = TrackingDescendantHandle(delegate.toHandle(), descendantDestroyed)
                    val parentHandle =
                        OneShotDescendantProcessHandle(
                            delegate = delegate.toHandle(),
                            descendant = trackedDescendant,
                            descendantObserved = descendantObserved,
                            onDestroy = {
                                if (!supervisorReleasingToFinally.get()) {
                                    leaderDestroyedBeforeSupervisorFinally.set(true)
                                }
                            },
                        )
                    val gatedStdin =
                        object : OutputStream() {
                            override fun write(b: Int) = delegate.outputStream.write(b)

                            override fun close() {
                                if (firstStdinClose.compareAndSet(true, false)) {
                                    enteredStdinClose.countDown()
                                    check(releaseStdinClose.await(5, TimeUnit.SECONDS))
                                    try {
                                        delegate.outputStream.close()
                                    } finally {
                                        stdinCloseFinished.countDown()
                                    }
                                } else {
                                    delegate.outputStream.close()
                                }
                            }
                        }
                    SpyProcess(
                        delegate = delegate,
                        customOutputStream = gatedStdin,
                        customHandle = parentHandle,
                        onWaitFor = { timeout, unit ->
                            if (firstWaitFor.compareAndSet(true, false)) {
                                supervisorEnteredWait.countDown()
                                check(releaseSupervisorWait.await(5, TimeUnit.SECONDS))
                                false
                            } else {
                                delegate.waitFor(timeout, unit)
                            }
                        },
                    ).also { launched.set(it) }
                }

            val job =
                async(Dispatchers.Default) {
                    session.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 30.seconds)
                }
            try {
                assertTrue(enteredStdinClose.await(5, TimeUnit.SECONDS), "Launch thread must publish Active and reach stdin close")
                assertTrue(descendantObserved.await(5, TimeUnit.SECONDS), "Supervisor must snapshot descendants while active")
                assertTrue(supervisorEnteredWait.await(5, TimeUnit.SECONDS), "Supervisor must be active in wait loop")

                job.cancel()
                releaseStdinClose.countDown()
                assertTrue(stdinCloseFinished.await(5, TimeUnit.SECONDS), "Launch thread must finish stdin close after cancel")

                supervisorReleasingToFinally.set(true)
                releaseSupervisorWait.countDown()
                withTimeout(5.seconds) { job.join() }

                assertTrue(job.isCancelled)
                assertFalse(
                    leaderDestroyedBeforeSupervisorFinally.get(),
                    "Launch thread must not terminate an already-published Active process",
                )
                assertTrue(
                    descendantDestroyed.await(5, TimeUnit.SECONDS),
                    "Supervisor finally block must terminate observed descendants",
                )
            } finally {
                releaseStdinClose.countDown()
                releaseSupervisorWait.countDown()
                launched.get()?.destroyForcibly()
                job.cancelAndJoin()
            }
        }

    @Test
    fun interruptedSupervisorDuringDrainStillClosesStreamsAndResumes() =
        runBlocking {
            val releaseRead = CountDownLatch(1)
            val stdoutClosed = CountDownLatch(1)
            val stderrClosed = CountDownLatch(1)
            val launched = AtomicReference<Process?>()
            try {
                val result =
                    withTimeout(10.seconds) {
                        SdkmanProcessSession(isolatedGroup = false) { builder ->
                            val delegate = builder.start()
                            val stalledStdout =
                                object : InputStream() {
                                    override fun read(): Int {
                                        releaseRead.await(10, TimeUnit.SECONDS)
                                        return -1
                                    }

                                    override fun read(
                                        b: ByteArray,
                                        off: Int,
                                        len: Int,
                                    ): Int {
                                        releaseRead.await(10, TimeUnit.SECONDS)
                                        return -1
                                    }

                                    override fun close() {
                                        stdoutClosed.countDown()
                                        super.close()
                                    }
                                }
                            val trackedStderr =
                                object : FilterInputStream(delegate.errorStream) {
                                    override fun close() {
                                        stderrClosed.countDown()
                                        super.close()
                                    }
                                }
                            val interruptingHandle =
                                object : ProcessHandle by delegate.toHandle() {
                                    override fun destroy(): Boolean {
                                        Thread.currentThread().interrupt()
                                        return delegate.toHandle().destroy()
                                    }
                                }
                            SpyProcess(
                                delegate = delegate,
                                customInputStream = stalledStdout,
                                customErrorStream = trackedStderr,
                                customHandle = interruptingHandle,
                            ).also { launched.set(it) }
                        }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 5.seconds)
                    }

                assertEquals(0, result.exitCode)
                assertFalse(result.timedOut)
                assertTrue(result.outputIncomplete)
                assertTrue(result.stderr.contains("Command output draining exceeded its cleanup deadline."))
                assertTrue(stdoutClosed.await(5, TimeUnit.SECONDS), "Stdout pipe must be closed despite supervisor interrupt")
                assertTrue(stderrClosed.await(5, TimeUnit.SECONDS), "Stderr pipe must be closed despite supervisor interrupt")
            } finally {
                releaseRead.countDown()
                launched.get()?.destroyForcibly()
            }
        }

    @Test
    fun signalGroupSkipsNonPositiveAndInitPids() =
        runBlocking {
            for (unsafePid in listOf(-1L, 0L, 1L)) {
                val capturedSignals = mutableListOf<List<String>>()
                val result =
                    SdkmanProcessSession(
                        isolatedGroup = true,
                        signalLauncher = { builder ->
                            synchronized(capturedSignals) {
                                capturedSignals += builder.command().toList()
                            }
                            CompletedProcess()
                        },
                    ) { builder ->
                        SpyProcess(delegate = builder.start(), customPid = unsafePid)
                    }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 5.seconds)

                assertEquals(0, result.exitCode, result.stderr)
                assertTrue(capturedSignals.isEmpty(), "Expected no /bin/kill signal for pid=$unsafePid, got $capturedSignals")
            }

            val capturedValidSignals = mutableListOf<List<String>>()
            val validResult =
                SdkmanProcessSession(
                    isolatedGroup = true,
                    signalLauncher = { builder ->
                        synchronized(capturedValidSignals) {
                            capturedValidSignals += builder.command().toList()
                        }
                        CompletedProcess()
                    },
                ) { builder ->
                    SpyProcess(delegate = builder.start(), customPid = 4242L)
                }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 5.seconds)

            assertEquals(0, validResult.exitCode, validResult.stderr)
            assertEquals(
                listOf(
                    listOf("/bin/kill", "-TERM", "--", "-4242"),
                    listOf("/bin/kill", "-KILL", "--", "-4242"),
                ),
                capturedValidSignals,
            )
        }

    @Test
    fun escalatesFatalCleanupErrorWhenFailureAlreadyHoldsAnException() =
        runBlocking {
            class FatalCleanupError(
                message: String,
                @Suppress("unused") val marker: Int,
            ) : Error(message)

            val launched = AtomicReference<Process?>()
            val cleanupError = FatalCleanupError("fatal cleanup error", marker = 1)
            try {
                val error =
                    assertFailsWith<FatalCleanupError> {
                        SdkmanProcessSession(isolatedGroup = false) { builder ->
                            val delegate = builder.start()
                            val failingHandle =
                                object : ProcessHandle by delegate.toHandle() {
                                    override fun destroy(): Boolean = throw cleanupError
                                }
                            SpyProcess(
                                delegate = delegate,
                                customHandle = failingHandle,
                                onWaitFor = { _, _ -> throw IllegalStateException("supervisor wait failed") },
                            ).also { launched.set(it) }
                        }.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 5.seconds)
                    }
                assertEquals("fatal cleanup error", error.message)
                assertEquals(listOf("supervisor wait failed"), error.suppressed.map { it.message })
            } finally {
                launched.get()?.destroyForcibly()
            }
        }

    @Test
    fun reportsNonZeroExitCodeWhenSupervisorRecordsFailure() =
        runBlocking {
            val launched = AtomicReference<Process?>()
            try {
                val result =
                    SdkmanProcessSession(isolatedGroup = false) { builder ->
                        val delegate = builder.start()
                        SpyProcess(
                            delegate = delegate,
                            onWaitFor = { _, _ -> throw IllegalStateException("supervisor failure") },
                        ).also { launched.set(it) }
                    }.execute(listOf("/bin/bash", "-c", "sleep 30"), emptyMap(), 5.seconds)

                assertEquals(-1, result.exitCode)
                assertFalse(result.success)
                assertFalse(result.timedOut)
                assertTrue(result.stderr.contains("Command could not be launched or completed."))
            } finally {
                launched.get()?.destroyForcibly()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun alreadyCancelledCoroutineShortCircuitsBeforeLaunchingWithoutStalling() =
        runTest {
            val launched = AtomicBoolean(false)
            val job =
                launch {
                    currentCoroutineContext().cancel()
                    SdkmanProcessSession { builder ->
                        launched.set(true)
                        builder.start()
                    }.execute(listOf("/bin/bash", "-c", "exit 0"), emptyMap(), 2.seconds)
                }
            job.join()

            assertTrue(job.isCancelled)
            assertFalse(launched.get(), "Pre-cancelled execute must not launch a subprocess")
            // Virtual time, not the wall clock: waiting out the bounded cleanup join in finally would advance it.
            assertEquals(0L, currentTime, "Pre-cancelled execute must not stall in finally")
        }

    private class TrackingDescendantHandle(
        private val delegate: ProcessHandle,
        private val destroyed: CountDownLatch,
    ) : ProcessHandle by delegate {
        override fun isAlive(): Boolean = destroyed.count > 0L

        override fun destroy(): Boolean {
            destroyed.countDown()
            return true
        }

        override fun destroyForcibly(): Boolean {
            destroyed.countDown()
            return true
        }
    }

    private class OneShotDescendantProcessHandle(
        private val delegate: ProcessHandle,
        private val descendant: ProcessHandle,
        private val descendantObserved: CountDownLatch,
        private val onDestroy: () -> Unit,
    ) : ProcessHandle by delegate {
        private val firstSnapshot = AtomicBoolean(true)

        override fun descendants(): Stream<ProcessHandle> =
            if (firstSnapshot.compareAndSet(true, false)) {
                descendantObserved.countDown()
                Stream.of(descendant)
            } else {
                Stream.empty()
            }

        override fun destroy(): Boolean {
            onDestroy()
            return delegate.destroy()
        }

        override fun destroyForcibly(): Boolean {
            onDestroy()
            return delegate.destroyForcibly()
        }
    }

    private class SpyProcess(
        private val delegate: Process,
        private val customOutputStream: OutputStream = delegate.outputStream,
        private val customInputStream: InputStream = delegate.inputStream,
        private val customErrorStream: InputStream = delegate.errorStream,
        private val customHandle: ProcessHandle = delegate.toHandle(),
        private val customPid: Long? = null,
        private val onWaitFor: ((Long, TimeUnit) -> Boolean)? = null,
    ) : Process() {
        override fun getOutputStream(): OutputStream = customOutputStream

        override fun getInputStream(): InputStream = customInputStream

        override fun getErrorStream(): InputStream = customErrorStream

        override fun waitFor(): Int = delegate.waitFor()

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = onWaitFor?.invoke(timeout, unit) ?: delegate.waitFor(timeout, unit)

        override fun exitValue(): Int = delegate.exitValue()

        override fun destroy() = delegate.destroy()

        override fun destroyForcibly(): Process = delegate.destroyForcibly()

        override fun isAlive(): Boolean = delegate.isAlive

        override fun pid(): Long = customPid ?: delegate.pid()

        override fun toHandle(): ProcessHandle = customHandle
    }
}
