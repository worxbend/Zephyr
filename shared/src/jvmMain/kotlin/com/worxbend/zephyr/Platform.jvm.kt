package com.worxbend.zephyr

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

actual suspend fun isSystemDarkMode(): Boolean = detectSystemDarkMode()

actual suspend fun isSystemReducedMotion(): Boolean =
    readGsettings("org.gnome.desktop.interface", "enable-animations")
        ?.trim()
        ?.equals("false", ignoreCase = true)
        ?: false

private suspend fun detectSystemDarkMode(): Boolean {
    val gtkTheme = System.getenv("GTK_THEME")
    if (!gtkTheme.isNullOrBlank() && gtkTheme.contains(":dark", ignoreCase = true)) return true
    return readGsettings("org.gnome.desktop.interface", "color-scheme")
        ?.contains("dark", ignoreCase = true)
        ?: false
}

internal suspend fun readGsettings(
    schema: String,
    key: String,
    executable: File = File("/usr/bin/gsettings"),
    timeoutMillis: Long = GSETTINGS_TIMEOUT_MILLIS,
    maxOutputBytes: Int = GSETTINGS_MAX_OUTPUT_BYTES,
    launchProcess: (List<String>) -> Process = { command ->
        ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
    signalLauncher: (ProcessBuilder) -> Process = ProcessBuilder::start,
): String? {
    require(timeoutMillis > 0) { "Timeout must be positive." }
    require(maxOutputBytes > 0) { "Maximum output size must be positive." }

    return withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!executable.canExecute()) return@withContext null

        val startNanos = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtMost(MAX_TIMEOUT_MILLIS))
        val isolated = File(SETSID_PATH).canExecute() && File(KILL_PATH).canExecute()
        val command =
            if (isolated) {
                listOf(SETSID_PATH, "--", executable.absolutePath, "get", schema, key)
            } else {
                listOf(executable.absolutePath, "get", schema, key)
            }

        var process: Process? = null
        var readerThread: Thread? = null
        var completedNormally = false
        val knownDescendants = mutableMapOf<Long, ProcessHandle>()
        val wakeUp = Channel<Unit>(Channel.CONFLATED)

        try {
            val started = launchProcess(command)
            process = started

            val readResult = CompletableFuture<BoundedReadResult>()
            started.onExit().whenComplete { _, _ -> wakeUp.trySend(Unit) }
            readerThread =
                Thread(
                    {
                        try {
                            val output = readBoundedUtf8(started.inputStream, maxOutputBytes)
                            readResult.complete(output)
                        } catch (failure: Throwable) {
                            readResult.completeExceptionally(failure)
                            if (failure is Error) throw failure
                        } finally {
                            wakeUp.trySend(Unit)
                        }
                    },
                    "zephyr-gsettings-stdout",
                ).apply {
                    isDaemon = true
                    start()
                }

            var output: String? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                recordDescendants(started, knownDescendants)

                if (readResult.isDone) {
                    val outcome = unwrapReadResult(readResult) ?: break
                    if (outcome.limitReached) {
                        if (!started.isAlive) {
                            recordDescendants(started, knownDescendants)
                            completedNormally = knownDescendants.values.none(ProcessHandle::isAlive)
                        }
                        output =
                            if (!started.isAlive && started.exitValue() != 0) {
                                null
                            } else {
                                outcome.text
                            }
                        break
                    }
                    if (!started.isAlive) {
                        recordDescendants(started, knownDescendants)
                        completedNormally = knownDescendants.values.none(ProcessHandle::isAlive)
                        output = if (started.exitValue() == 0) outcome.text else null
                        break
                    }
                }

                val remainingNanos = timeoutNanos - (System.nanoTime() - startNanos)
                if (remainingNanos <= 0L) {
                    break
                }

                val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceIn(1L, GSETTINGS_POLL_MILLIS)
                withTimeoutOrNull(waitMillis) { wakeUp.receive() }
            }
            output
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Failed to read desktop setting $schema.$key (${failure::class.simpleName}).")
            null
        } finally {
            wakeUp.close()
            if (!completedNormally) {
                readerThread?.interrupt()
            }
            process?.let { active ->
                cleanupProcess(active, knownDescendants, isolated, completedNormally, signalLauncher)
            }
        }
    }
}

private data class BoundedReadResult(
    val text: String,
    val limitReached: Boolean,
)

private fun unwrapReadResult(future: CompletableFuture<BoundedReadResult>): BoundedReadResult? =
    try {
        future.get()
    } catch (failure: ExecutionException) {
        (failure.cause as? Error)?.let { throw it }
        null
    }

private fun recordDescendants(
    process: Process,
    knownDescendants: MutableMap<Long, ProcessHandle>,
) {
    try {
        process.descendants().use { handles ->
            handles.forEach { handle -> knownDescendants[handle.pid()] = handle }
        }
    } catch (_: UnsupportedOperationException) {
        // ProcessHandle descendants may be unsupported on non-standard JVMs.
    }
}

private fun cleanupProcess(
    process: Process,
    knownDescendants: MutableMap<Long, ProcessHandle>,
    isolated: Boolean,
    completedNormally: Boolean,
    signalLauncher: (ProcessBuilder) -> Process,
) {
    if (completedNormally) {
        closeQuietly(process.outputStream)
        closeQuietly(process.inputStream)
        closeQuietly(process.errorStream)
        return
    }
    recordDescendants(process, knownDescendants)
    if (isolated) {
        // Signal the process group before destroying the leader so the live leader pins PGID == process.pid().
        signalProcessGroupKill(process.pid(), signalLauncher)
    }
    knownDescendants.values.toList().asReversed().forEach { descendant ->
        if (descendant.isAlive) descendant.destroyForcibly()
    }
    if (process.isAlive) {
        process.destroyForcibly()
    }
    // Closing Java pipe streams can contend with a blocked reader lock: never join an unbounded reader/closer.
    Thread(
        {
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
        },
        "zephyr-gsettings-close",
    ).apply {
        isDaemon = true
        start()
    }
}

private fun signalProcessGroupKill(
    pid: Long,
    signalLauncher: (ProcessBuilder) -> Process,
) {
    if (pid <= 1L) return
    var killer: Process? = null
    try {
        killer =
            signalLauncher(
                ProcessBuilder(KILL_PATH, "-KILL", "--", "-$pid")
                    .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD),
            )
        if (!killer.waitFor(GROUP_KILL_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            killer.destroyForcibly()
        }
    } catch (_: InterruptedException) {
        killer?.destroyForcibly()
        Thread.currentThread().interrupt()
    } catch (_: Exception) {
        killer?.destroyForcibly()
    }
}

private fun readBoundedUtf8(
    input: InputStream,
    maxBytes: Int,
): BoundedReadResult {
    val output = ByteArrayOutputStream(minOf(maxBytes, 256))
    val buffer = ByteArray(minOf(maxBytes, 1024))
    var remaining = maxBytes
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (count < 0) {
            return BoundedReadResult(output.toString(StandardCharsets.UTF_8), limitReached = false)
        }
        output.write(buffer, 0, count)
        remaining -= count
    }
    val extraByte = input.read()
    return BoundedReadResult(output.toString(StandardCharsets.UTF_8), limitReached = extraByte >= 0)
}

private fun closeQuietly(closeable: Closeable) {
    try {
        closeable.close()
    } catch (_: IOException) {
        // Best-effort process stream cleanup.
    }
}

private const val GSETTINGS_TIMEOUT_MILLIS = 250L
private const val GSETTINGS_MAX_OUTPUT_BYTES = 4 * 1024
private const val GSETTINGS_POLL_MILLIS = 10L
private const val GROUP_KILL_WAIT_MILLIS = 50L
private const val MAX_TIMEOUT_MILLIS = Long.MAX_VALUE / 2 / 1_000_000L
private const val NULL_DEVICE = "/dev/null"
private const val SETSID_PATH = "/usr/bin/setsid"
private const val KILL_PATH = "/bin/kill"
