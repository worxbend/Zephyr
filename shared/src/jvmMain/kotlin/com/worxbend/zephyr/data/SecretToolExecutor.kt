package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface SecretToolResult {
    class Completed(
        val exitCode: Int,
        val stdout: String,
        val stderrPresent: Boolean,
        val backendUnavailable: Boolean,
    ) : SecretToolResult {
        override fun toString(): String = "Completed(exitCode=$exitCode, output=[redacted])"
    }

    data object Unavailable : SecretToolResult

    data object Failed : SecretToolResult
}

/** Owns launch, stdin, independent bounded stdout/stderr readers, deadline and cancellation cleanup. */
internal class SecretToolExecutor(
    private val timeoutMillis: Long = 3_000,
    private val cleanupMillis: Long = 300,
    private val outputLimit: Int = 65_536,
    private val launchProcess: (List<String>) -> Process = { ProcessBuilder(it).start() },
    private val signalLauncher: (ProcessBuilder) -> Process = ProcessBuilder::start,
    private val procRoot: Path = PROC_ROOT,
) {
    init {
        require(timeoutMillis > 0 && cleanupMillis > 0 && outputLimit > 0)
    }

    suspend fun execute(
        executable: File,
        arguments: List<String>,
        input: String? = null,
    ): SecretToolResult =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (!executable.canExecute()) return@withContext SecretToolResult.Unavailable
            if (input != null && input.toByteArray(StandardCharsets.UTF_8).size > outputLimit) return@withContext SecretToolResult.Failed
            val deadline = deadlineFromMillis(timeoutMillis)
            // An isolated session retains a killable group after a fast parent exit/orphaned pipe holder.
            val isolated = File("/usr/bin/setsid").canExecute() && File("/bin/kill").canExecute()
            // Refuse a weaker fallback that could abandon reparented children outside our ownership.
            if (!isolated) return@withContext SecretToolResult.Unavailable
            val command = listOf("/usr/bin/setsid", "--", executable.absolutePath) + arguments
            val launch = LaunchOwner()
            val started = CompletableFuture<Process>()
            daemon("zephyr-secret-launch") {
                if (launch.isAbandoned()) return@daemon
                try {
                    val child = launchProcess(command)
                    if (launch.publish(child)) {
                        started.complete(child)
                    } else {
                        kotlinx.coroutines.runBlocking { stop(child, emptyList(), isolated) }
                    }
                } catch (failure: Throwable) {
                    logSecretFailure("launch", failure)
                    started.completeExceptionally(
                        if (failure is Error) failure else IllegalStateException("Secret process launch failed."),
                    )
                    if (failure is Error) throw failure
                }
            }
            val descendants = mutableMapOf<Long, ProcessHandle>()
            var cleanCompletion = false
            try {
                // Launch may block in the OS. Caller cancellation/deadline never waits on that worker.
                while (!started.isDone) {
                    currentCoroutineContext().ensureActive()
                    if (deadline - System.nanoTime() <= 0L) return@withContext SecretToolResult.Failed
                    delay(5)
                }
                if (started.isCompletedExceptionally) {
                    rethrowIfError(started)
                    return@withContext SecretToolResult.Unavailable
                }
                val process = started.get()
                currentCoroutineContext().ensureActive()
                val overflow = AtomicBoolean(false)
                val stdout = drain(process.inputStream, overflow)
                val stderr = drain(process.errorStream, overflow)
                val stdin = CompletableFuture<Boolean>()
                daemon("zephyr-secret-stdin") {
                    try {
                        process.outputStream.use { stream ->
                            if (input != null) stream.write(input.toByteArray(StandardCharsets.UTF_8))
                        }
                        stdin.complete(true)
                    } catch (failure: Throwable) {
                        logSecretFailure("stdin", failure)
                        if (failure is Error) {
                            stdin.completeExceptionally(failure)
                            throw failure
                        }
                        stdin.complete(false)
                    }
                }
                while (process.isAlive || !stdout.isDone || !stderr.isDone || !stdin.isDone) {
                    currentCoroutineContext().ensureActive()
                    rethrowIfError(stdin)
                    rethrowIfError(stdout)
                    rethrowIfError(stderr)
                    process.descendants().use { handles -> handles.forEach { descendants[it.pid()] = it } }
                    if (overflow.get() || deadline - System.nanoTime() <= 0L) return@withContext SecretToolResult.Failed
                    delay(10)
                }
                process.descendants().use { handles -> handles.forEach { descendants[it.pid()] = it } }
                currentCoroutineContext().ensureActive()
                rethrowIfError(stdin)
                rethrowIfError(stdout)
                rethrowIfError(stderr)
                val timedOut = deadline - System.nanoTime() <= 0L
                cleanCompletion =
                    !timedOut &&
                    !process.isAlive &&
                    descendants.isEmpty() &&
                    stdout.isDone &&
                    stderr.isDone &&
                    stdin.isDone &&
                    !overflow.get() &&
                    !hasLiveSessionMembers(process.pid())
                if (overflow.get() || timedOut || stderr.isCompletedExceptionally) {
                    return@withContext SecretToolResult.Failed
                }
                val error = String(stderr.get(), StandardCharsets.UTF_8)
                // Only fixed categories escape this adapter; never expose raw stderr (which may echo input).
                val unavailable =
                    error.contains("Cannot autolaunch D-Bus", ignoreCase = true) ||
                        error.contains("org.freedesktop.secrets was not provided", ignoreCase = true) ||
                        error.contains("could not connect", ignoreCase = true)
                if (!stdin.get()) {
                    return@withContext if (unavailable) {
                        val output =
                            if (stdout.isCompletedExceptionally) {
                                ""
                            } else {
                                decodeStrictUtf8(stdout.get()) ?: ""
                            }
                        SecretToolResult.Completed(
                            process.exitValue(),
                            output,
                            error.isNotEmpty(),
                            backendUnavailable = true,
                        )
                    } else {
                        SecretToolResult.Failed
                    }
                }
                if (stdout.isCompletedExceptionally) {
                    return@withContext SecretToolResult.Failed
                }
                val decodedStdout =
                    decodeStrictUtf8(stdout.get())
                        ?: return@withContext SecretToolResult.Failed
                SecretToolResult.Completed(
                    process.exitValue(),
                    decodedStdout,
                    error.isNotEmpty(),
                    unavailable,
                )
            } finally {
                launch.abandon()?.let { process ->
                    withContext(NonCancellable) {
                        stop(process, descendants.values.toList(), isolated, cleanCompletion = cleanCompletion)
                    }
                }
            }
        }

    private class LaunchOwner {
        private var abandoned = false
        private var process: Process? = null

        @Synchronized fun isAbandoned(): Boolean = abandoned

        @Synchronized fun publish(child: Process): Boolean {
            if (abandoned) return false
            process = child
            return true
        }

        @Synchronized fun abandon(): Process? {
            abandoned = true
            return process.also { process = null }
        }
    }

    private fun drain(
        stream: InputStream,
        overflow: AtomicBoolean,
    ): CompletableFuture<ByteArray> {
        val result = CompletableFuture<ByteArray>()
        daemon("zephyr-secret-output") {
            try {
                stream.use {
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = it.read(buffer)
                        if (count < 0) break
                        if (count > outputLimit - output.size()) {
                            overflow.set(true)
                            break
                        }
                        output.write(buffer, 0, count)
                    }
                    result.complete(output.toByteArray())
                }
            } catch (failure: Throwable) {
                logSecretFailure("output-read", failure)
                result.completeExceptionally(
                    if (failure is Error) failure else IllegalStateException("Secret output read failed."),
                )
                if (failure is Error) throw failure
            }
        }
        return result
    }

    private suspend fun stop(
        process: Process,
        known: List<ProcessHandle>,
        isolated: Boolean,
        cleanCompletion: Boolean = false,
    ) {
        val handles = (known + process.descendants().use { it.toList() }).distinctBy { it.pid() }
        if (cleanCompletion && !process.isAlive && handles.isEmpty()) {
            closeStream("stdin", process.outputStream)
            closeStream("stdout", process.inputStream)
            closeStream("stderr", process.errorStream)
            return
        }
        val now = System.nanoTime()
        val cleanupNanos = TimeUnit.MILLISECONDS.toNanos(cleanupMillis.coerceAtMost(MAX_DEADLINE_MILLIS))
        val deadline = now + cleanupNanos
        val gracefulDeadline = now + (cleanupNanos / 2L)
        if (isolated) signalGroup(process.pid(), "TERM", deadline)
        handles.asReversed().forEach { if (it.isAlive) it.destroy() }
        if (process.isAlive) process.destroy()
        while ((process.isAlive || handles.any { it.isAlive }) && gracefulDeadline - System.nanoTime() > 0L) delay(5)
        // Signal the group even when the parent has already exited and descendants were reparented.
        if (isolated) signalGroup(process.pid(), "KILL", deadline)
        handles.asReversed().forEach { if (it.isAlive) it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
        while ((process.isAlive || handles.any { it.isAlive }) && deadline - System.nanoTime() > 0L) delay(5)
        // Closing Java pipe streams can contend with a reader lock: never join an unbounded reader/closer.
        daemon("zephyr-secret-close") {
            closeStream("stdin", process.outputStream)
            closeStream("stdout", process.inputStream)
            closeStream("stderr", process.errorStream)
        }
    }

    private fun closeStream(
        name: String,
        stream: Closeable,
    ) {
        try {
            stream.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logSecretFailure("close-$name", failure)
        }
    }

    private fun signalGroup(
        pid: Long,
        signal: String,
        deadline: Long,
    ) {
        if (pid <= 1L) return
        var killer: Process? = null
        try {
            killer =
                signalLauncher(
                    ProcessBuilder("/bin/kill", "-$signal", "--", "-$pid")
                        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD),
                )
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceIn(1L, 25L)
            if (!killer.waitFor(remaining, TimeUnit.MILLISECONDS)) {
                killer.destroyForcibly()
            }
        } catch (cancelled: CancellationException) {
            killer?.destroyForcibly()
            throw cancelled
        } catch (_: InterruptedException) {
            killer?.destroyForcibly()
            Thread.currentThread().interrupt()
            ZephyrLogger.warn("Secret tool signal-$signal interrupted (InterruptedException).")
        } catch (failure: Exception) {
            killer?.destroyForcibly()
            logSecretFailure("signal-$signal", failure)
        }
    }

    private fun rethrowIfError(future: CompletableFuture<*>) {
        if (!future.isCompletedExceptionally) return
        try {
            future.getNow(null)
        } catch (failure: CompletionException) {
            (failure.cause as? Error)?.let { throw it }
        }
    }

    private fun logSecretFailure(
        operation: String,
        failure: Throwable,
    ) {
        val exceptionType = failure::class.simpleName ?: failure.javaClass.name
        ZephyrLogger.warn("Secret tool $operation failed ($exceptionType).")
    }

    private fun hasLiveSessionMembers(leaderPid: Long): Boolean {
        if (leaderPid <= 1L) return false
        if (!Files.isDirectory(procRoot)) return true
        return try {
            Files.list(procRoot).use { entries ->
                entries.anyMatch { entry ->
                    val name = entry.fileName?.toString() ?: return@anyMatch false
                    if (name.isEmpty() || !name.all { it in '0'..'9' }) return@anyMatch false
                    val entryPid = name.toLongOrNull() ?: return@anyMatch false
                    if (entryPid == leaderPid || entryPid <= 1L) return@anyMatch false
                    isLiveMemberOfGroupOrSession(entry.resolve("stat"), leaderPid)
                }
            }
        } catch (_: IOException) {
            true
        }
    }

    private fun isLiveMemberOfGroupOrSession(
        statFile: Path,
        leaderPid: Long,
    ): Boolean {
        val stat =
            try {
                Files.readString(statFile, StandardCharsets.ISO_8859_1)
            } catch (_: IOException) {
                return false
            }
        val closeParen = stat.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= stat.length) return false
        val fields = stat.substring(closeParen + 2).split(' ')
        if (fields.size < 4) return false
        if (fields[0] == "Z") return false
        val pgrp = fields[2].toLongOrNull()
        val session = fields[3].toLongOrNull()
        return pgrp == leaderPid || session == leaderPid
    }

    private fun deadlineFromMillis(millis: Long): Long =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis.coerceAtMost(MAX_DEADLINE_MILLIS))

    private fun decodeStrictUtf8(bytes: ByteArray): String? =
        try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (failure: CharacterCodingException) {
            logSecretFailure("stdout-decode", failure)
            null
        }

    private fun daemon(
        name: String,
        action: () -> Unit,
    ) {
        Thread(action, name).apply {
            isDaemon = true
            start()
        }
    }
}

private const val MAX_DEADLINE_MILLIS = Long.MAX_VALUE / 2 / 1_000_000L
private val PROC_ROOT: Path = Path.of("/proc")
private const val FLATPAK_INFO_PATH = "/.flatpak-info"
private const val FLATPAK_SECRET_TOOL_PATH = "/app/bin/secret-tool"
private const val SYSTEM_SECRET_TOOL_PATH = "/usr/bin/secret-tool"

internal fun defaultSecretToolExecutable(
    flatpakInfo: File = File(FLATPAK_INFO_PATH),
    flatpakExecutable: File = File(FLATPAK_SECRET_TOOL_PATH),
    systemExecutable: File = File(SYSTEM_SECRET_TOOL_PATH),
): File =
    if (flatpakInfo.isFile && flatpakExecutable.isFile && flatpakExecutable.canExecute()) {
        flatpakExecutable
    } else {
        systemExecutable
    }

internal class SecretToolProxyStore(
    private val executable: File = defaultSecretToolExecutable(),
    private val executor: SecretToolExecutor = SecretToolExecutor(),
) : ProxySecretStore {
    override suspend fun read(binding: ProxyCredentialBinding): ProxySecretLookup =
        when (val result = executor.execute(executable, listOf("lookup", "--") + attributes(binding))) {
            is SecretToolResult.Completed -> {
                when {
                    result.backendUnavailable -> {
                        ProxySecretLookup.Unavailable
                    }

                    result.exitCode == 0 && result.stdout.removeSuffix("\n").isNotEmpty() -> {
                        ProxySecretLookup.Found(result.stdout.removeSuffix("\n"))
                    }

                    result.exitCode == 1 && result.stdout.isEmpty() && !result.stderrPresent -> {
                        ProxySecretLookup.Missing
                    }

                    else -> {
                        ProxySecretLookup.Failed
                    }
                }
            }

            SecretToolResult.Unavailable -> {
                ProxySecretLookup.Unavailable
            }

            SecretToolResult.Failed -> {
                ProxySecretLookup.Failed
            }
        }

    override suspend fun write(
        binding: ProxyCredentialBinding,
        secret: String,
    ): ProxySecretMutation =
        mutation(executor.execute(executable, listOf("store", "--label=Zephyr proxy password", "--") + attributes(binding), secret))

    override suspend fun clear(binding: ProxyCredentialBinding): ProxySecretMutation =
        mutation(executor.execute(executable, listOf("clear", "--") + attributes(binding)))

    private fun mutation(result: SecretToolResult): ProxySecretMutation =
        when (result) {
            is SecretToolResult.Completed -> {
                when {
                    result.backendUnavailable -> ProxySecretMutation.Unavailable
                    result.exitCode == 0 -> ProxySecretMutation.Succeeded
                    else -> ProxySecretMutation.Failed
                }
            }

            SecretToolResult.Unavailable -> {
                ProxySecretMutation.Unavailable
            }

            SecretToolResult.Failed -> {
                ProxySecretMutation.Failed
            }
        }

    private fun attributes(binding: ProxyCredentialBinding): List<String> =
        if (binding == ProxyCredentialBinding.Legacy) {
            listOf("application", "zephyr", "kind", "proxy")
        } else {
            listOf(
                "application",
                "zephyr",
                "kind",
                "proxy-v2",
                "host",
                binding.identity.host,
                "port",
                binding.identity.port.toString(),
                "username",
                binding.identity.username,
                "revision",
                binding.revision,
            )
        }
}
