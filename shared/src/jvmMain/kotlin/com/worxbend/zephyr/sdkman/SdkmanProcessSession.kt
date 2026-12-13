package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration

/**
 * One launch, tree, output and cleanup owner. Cancellation only publishes a flag;
 * it never waits on ProcessBuilder.start or a stream-reader lock.
 * Linux uses a private session/process group, including children reparented after
 * Bash exits. A Bash job-control trampoline also owns the command's group on
 * platforms without setsid. Deliberately detached/new-session daemons are not
 * supported SDKMAN children; observed handles add a best-effort backstop.
 */
internal class SdkmanProcessSession(
    private val isolatedGroup: Boolean = Files.isExecutable(Path.of("/usr/bin/setsid")),
    private val signalLauncher: (ProcessBuilder) -> Process = ProcessBuilder::start,
    private val launch: (ProcessBuilder) -> Process = ProcessBuilder::start,
) {
    private val stopping = AtomicBoolean()
    private val cleanupStarted = AtomicBoolean()
    private val cleanupCompleted = CountDownLatch(1)
    private val streamsClosing = AtomicBoolean()
    private val processSlot = AtomicReference<ProcessSlot>(ProcessSlot.Pending)
    private val stopped = CompletableDeferred<Unit>()

    suspend fun execute(
        arguments: List<String>,
        environment: Map<String, String>,
        timeout: Duration,
    ): SdkmanCommandResult {
        require(timeout.isPositive() && timeout.isFinite()) { "Command timeout must be positive and finite." }
        val stdout = SessionOutput()
        val stderr = SessionOutput()
        val grouped = isolatedGroup
        val portableArguments = listOf("/bin/bash", "--noprofile", "--norc", "-c", PORTABLE_GROUP_WRAPPER, "zephyr-session") + arguments
        val builder = ProcessBuilder(if (grouped) listOf("/usr/bin/setsid", "--") + arguments else portableArguments)
        builder.environment().apply {
            clear()
            putAll(environment)
        }
        val started = System.nanoTime()
        try {
            return suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { stopping.set(true) }
                thread(name = "zephyr-process-session", isDaemon = true) {
                    var timedOut = false
                    var failure: Throwable? = null
                    var exitCode = -1
                    val descendants = linkedSetOf<ProcessHandle>()
                    val pumps = mutableListOf<Thread>()
                    try {
                        // Launch has its own worker: even a blocked native start cannot
                        // pin cancellation, the deadline, or the supervising thread.
                        thread(name = "zephyr-process-launch", isDaemon = true) {
                            try {
                                if (stopping.get()) {
                                    processSlot.compareAndSet(ProcessSlot.Pending, ProcessSlot.LaunchCancelled)
                                    return@thread
                                }
                                val launched = launch(builder)
                                val published =
                                    processSlot.compareAndSet(ProcessSlot.Pending, ProcessSlot.Active(launched))
                                if (published) {
                                    // Commands are non-interactive; preserve the former
                                    // stream handler's EOF behavior for SDKMAN prompts.
                                    // Once Active is published, the supervisor's finally block
                                    // exclusively owns termination with observed descendants.
                                    closeQuietly(launched.outputStream)
                                } else {
                                    try {
                                        closeQuietly(launched.outputStream)
                                        terminate(launched, grouped, emptySet())
                                    } finally {
                                        closeStreamsAsync(launched)
                                    }
                                }
                            } catch (throwable: Throwable) {
                                val publishedFailure =
                                    processSlot.compareAndSet(
                                        ProcessSlot.Pending,
                                        ProcessSlot.LaunchFailed(throwable),
                                    )
                                if (throwable is Error && (!publishedFailure || stopping.get())) {
                                    throw throwable
                                }
                            }
                        }
                        var pumping = false
                        var hasDescendantSnapshot = false
                        var lastDescendantSnapshotNanos = 0L
                        while (!stopping.get()) {
                            val remainingNanos = timeout.inWholeNanoseconds - (System.nanoTime() - started)
                            if (remainingNanos <= 0L) {
                                timedOut = true
                                stopping.set(true)
                                break
                            }
                            when (val slot = processSlot.get()) {
                                is ProcessSlot.Active -> {
                                    val running = slot.process
                                    if (!pumping) {
                                        pumps += pump(running.inputStream, stdout, "stdout")
                                        pumps += pump(running.errorStream, stderr, "stderr")
                                        pumping = true
                                    }
                                    val now = System.nanoTime()
                                    if (!hasDescendantSnapshot || now - lastDescendantSnapshotNanos >= DESCENDANT_SNAPSHOT_INTERVAL_NANOS) {
                                        runCatchingException {
                                            descendants.removeIf { !it.isAlive }
                                            running.toHandle().descendants().use { handles -> handles.forEach(descendants::add) }
                                        }
                                        hasDescendantSnapshot = true
                                        lastDescendantSnapshotNanos = now
                                    }
                                    if (!running.isAlive) {
                                        exitCode = running.exitValue()
                                        break
                                    }
                                    val waitMillis =
                                        TimeUnit.NANOSECONDS
                                            .toMillis(remainingNanos)
                                            .coerceAtLeast(1L)
                                            .coerceAtMost(SUPERVISOR_WAIT_POLL_MILLIS)
                                    if (running.waitFor(waitMillis, TimeUnit.MILLISECONDS)) {
                                        exitCode = running.exitValue()
                                        break
                                    }
                                }

                                is ProcessSlot.LaunchFailed -> {
                                    failure = slot.throwable
                                    break
                                }

                                ProcessSlot.LaunchCancelled,
                                ProcessSlot.Abandoned,
                                -> {
                                    break
                                }

                                ProcessSlot.Pending -> {
                                    val waitMillis =
                                        TimeUnit.NANOSECONDS
                                            .toMillis(remainingNanos)
                                            .coerceAtLeast(1L)
                                            .coerceAtMost(LAUNCH_POLL_MILLIS)
                                    Thread.sleep(waitMillis)
                                }
                            }
                        }
                    } catch (throwable: Throwable) {
                        failure = throwable
                    } finally {
                        stopping.set(true)
                        val running =
                            when (val previous = processSlot.getAndSet(ProcessSlot.Abandoned)) {
                                is ProcessSlot.Active -> {
                                    previous.process
                                }

                                is ProcessSlot.LaunchFailed -> {
                                    if (failure == null && !timedOut) {
                                        failure = previous.throwable
                                    }
                                    null
                                }

                                ProcessSlot.Pending,
                                ProcessSlot.LaunchCancelled,
                                ProcessSlot.Abandoned,
                                -> {
                                    null
                                }
                            }
                        val resumed = AtomicBoolean(false)
                        try {
                            if (running != null) {
                                runCatchingException { terminate(running, grouped, descendants) }
                            }
                            val drainDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_TIMEOUT_MILLIS)
                            for (reader in pumps) {
                                val remaining = drainDeadline - System.nanoTime()
                                if (remaining <= 0L) break
                                try {
                                    reader.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L))
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                        } catch (cleanupFailure: Throwable) {
                            if (failure == null) {
                                failure = cleanupFailure
                            }
                        } finally {
                            val drainExceeded = pumps.any(Thread::isAlive)
                            try {
                                if (running != null) {
                                    closeStreamsAsync(running)
                                }
                                failure?.let { error ->
                                    runCatchingException {
                                        ZephyrLogger.warn(
                                            "SDKMAN process session failed (${error::class.simpleName ?: "Throwable"}).",
                                        )
                                    }
                                }
                            } finally {
                                val messages =
                                    buildList {
                                        stderr.text().takeIf(String::isNotBlank)?.let(::add)
                                        if (timedOut) add("Command timed out after $timeout.")
                                        if (stdout.truncated || stderr.truncated) add("Command output was truncated.")
                                        if (drainExceeded) add("Command output draining exceeded its cleanup deadline.")
                                        if (stdout.readFailed || stderr.readFailed) {
                                            add("Command output could not be read completely.")
                                        }
                                        if (failure != null) add("Command could not be launched or completed.")
                                    }
                                val outputIncomplete =
                                    stdout.truncated ||
                                        stderr.truncated ||
                                        drainExceeded ||
                                        stdout.readFailed ||
                                        stderr.readFailed
                                stopped.complete(Unit)
                                if (resumed.compareAndSet(false, true)) {
                                    val fatalFailure = failure?.takeIf { it !is Exception }
                                    if (fatalFailure != null) {
                                        continuation.resumeWithException(fatalFailure)
                                    } else {
                                        continuation.resume(
                                            SdkmanCommandResult(
                                                exitCode = if (timedOut) -1 else exitCode,
                                                stdout = stdout.text(),
                                                stderr = messages.joinToString("\n"),
                                                timedOut = timedOut,
                                                outputIncomplete = outputIncomplete,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            // Preserve the caller's CancellationException, but give an owned live
            // process a bounded opportunity to finish tree cleanup before join.
            stopping.set(true)
            withContext(NonCancellable) { withTimeoutOrNull(750) { stopped.await() } }
        }
    }

    private fun terminate(
        running: Process,
        grouped: Boolean,
        observed: Set<ProcessHandle>,
    ) {
        if (!cleanupStarted.compareAndSet(false, true)) {
            try {
                cleanupCompleted.await(TERMINATE_WAIT_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return
        }
        try {
            val handles = observed.toMutableSet()
            runCatchingException { running.toHandle().descendants().use { it.forEach(handles::add) } }
            if (grouped) runCatchingException { signalGroup(running.pid(), GroupSignal.Term) }
            handles.forEach { runCatchingException { it.destroy() } }
            // Process.destroy may close pipes in the calling thread. ProcessHandle
            // signals only; pipe closing belongs to the separate bounded drain path.
            runCatchingException { running.toHandle().destroy() }
            // Fixed grace, not an unbounded waitFor()/stream-handler stop().
            waitBounded(running, TERMINATE_GRACE_MILLIS)
            if (grouped) runCatchingException { signalGroup(running.pid(), GroupSignal.Kill) }
            handles.forEach { runCatchingException { if (it.isAlive) it.destroyForcibly() } }
            runCatchingException { if (running.isAlive) running.toHandle().destroyForcibly() }
            waitBounded(running, TERMINATE_GRACE_MILLIS)
        } finally {
            cleanupCompleted.countDown()
        }
    }

    private fun waitBounded(
        running: Process,
        millis: Long,
    ) {
        try {
            running.waitFor(millis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun closeStreamsAsync(running: Process) {
        streamsClosing.set(true)
        // Closing a pipe may wait for its reader's monitor. Never
        // do that on the supervisor/cancellation thread.
        thread(name = "zephyr-process-close", isDaemon = true) {
            closeQuietly(running.inputStream)
            closeQuietly(running.errorStream)
            closeQuietly(running.outputStream)
        }
    }

    private fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (_: IOException) {
            // Expected when a pipe is already closed or the child exited.
        }
    }

    private fun signalGroup(
        pid: Long,
        signal: GroupSignal,
    ) {
        if (pid <= 1L) return
        val finished = CountDownLatch(1)
        thread(name = "zephyr-process-signal", isDaemon = true) {
            try {
                runCatchingException {
                    val builder =
                        ProcessBuilder("/bin/kill", "-${signal.killArgument}", "--", "-$pid")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                    if (DEV_NULL_FILE.canRead()) {
                        builder.redirectInput(DEV_NULL_FILE)
                    }
                    val kill = signalLauncher(builder)
                    try {
                        if (!kill.waitFor(SIGNAL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) kill.destroyForcibly()
                    } finally {
                        closeQuietly(kill.outputStream)
                    }
                }
            } finally {
                finished.countDown()
            }
        }
        try {
            finished.await(SIGNAL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun pump(
        input: InputStream,
        output: SessionOutput,
        streamName: String,
    ): Thread =
        thread(name = "zephyr-process-output", isDaemon = true) {
            try {
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.append(buffer, count)
                }
            } catch (exception: IOException) {
                if (!streamsClosing.get()) {
                    output.markReadFailed()
                    ZephyrLogger.warn(
                        "SDKMAN process $streamName stream read failed (${exception::class.simpleName ?: "IOException"}).",
                    )
                }
            }
        }
}

private enum class GroupSignal(
    val killArgument: String,
) {
    Term("TERM"),
    Kill("KILL"),
}

private sealed interface ProcessSlot {
    data object Pending : ProcessSlot

    data class Active(
        val process: Process,
    ) : ProcessSlot

    data class LaunchFailed(
        val throwable: Throwable,
    ) : ProcessSlot

    data object LaunchCancelled : ProcessSlot

    data object Abandoned : ProcessSlot
}

private inline fun runCatchingException(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // Best-effort process cleanup step.
    }
}

private const val DRAIN_TIMEOUT_MILLIS = 100L
private const val TERMINATE_GRACE_MILLIS = 75L
private const val TERMINATE_WAIT_MILLIS = 350L
private const val SIGNAL_TIMEOUT_MILLIS = 50L
private const val LAUNCH_POLL_MILLIS = 10L
private const val SUPERVISOR_WAIT_POLL_MILLIS = 50L
private val DESCENDANT_SNAPSHOT_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250L)
private val DEV_NULL_FILE = File("/dev/null")

// Bash's job control starts the command in its own group, so its EXIT trap
// cleans inherited-pipe holders even after the command leader has exited.
// kill is a Bash builtin: this fallback requires no native signal subprocess.
private val PORTABLE_GROUP_WRAPPER =
    """
    set -m
    child=''
    trap 'exit 143' TERM INT
    trap 'child=${'$'}{child:-${'$'}!}; if [ -n "${'$'}child" ]; then kill -TERM -- "-${'$'}child" 2>/dev/null; kill -KILL -- "-${'$'}child" 2>/dev/null; fi' EXIT
    "${'$'}@" &
    child=${'$'}!
    wait "${'$'}child"
    exit ${'$'}?
    """.trimIndent()

private class SessionOutput {
    private val bytes = ByteArrayOutputStream()

    @Volatile var truncated = false
        private set

    @Volatile var readFailed = false
        private set

    @Synchronized fun append(
        buffer: ByteArray,
        count: Int,
    ) {
        val writable = count.coerceAtMost((1_048_576 - bytes.size()).coerceAtLeast(0))
        bytes.write(buffer, 0, writable)
        if (writable < count) truncated = true
    }

    fun markReadFailed() {
        readFailed = true
    }

    @Synchronized fun text(): String = bytes.toString(Charsets.UTF_8.name())
}
