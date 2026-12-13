package com.worxbend.zephyr

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal suspend fun awaitFile(
    path: Path,
    timeout: Duration = 5.seconds,
    pollInterval: Duration = 10.milliseconds,
) {
    withTimeout(timeout) {
        while (!Files.exists(path)) {
            delay(pollInterval)
        }
    }
}

internal suspend fun awaitPidFile(
    pidFile: Path,
    timeout: Duration = 5.seconds,
): Long {
    awaitFile(pidFile, timeout)
    return Files.readString(pidFile).trim().toLong()
}

internal suspend fun awaitProcessStopped(
    pid: Long,
    timeout: Duration = 5.seconds,
    pollInterval: Duration = 10.milliseconds,
) {
    withTimeout(timeout) {
        while (isProcessAlive(pid)) {
            delay(pollInterval)
        }
    }
}

internal fun isProcessAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && !isZombieProcess(pid)

private fun isZombieProcess(pid: Long): Boolean {
    val stat = Path.of("/proc/$pid/stat")
    if (!Files.exists(stat)) return false
    return runCatching {
        Files.readString(stat).substringAfterLast(") ").startsWith("Z ")
    }.getOrDefault(false)
}
