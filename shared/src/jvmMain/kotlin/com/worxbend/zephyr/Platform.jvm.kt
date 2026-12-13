package com.worxbend.zephyr

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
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
): String? {
    require(maxOutputBytes > 0) { "Maximum output size must be positive." }

    return runInterruptible(Dispatchers.IO) {
        var process: Process? = null
        var completedNormally = false
        try {
            if (!executable.canExecute()) return@runInterruptible null
            process =
                ProcessBuilder(executable.absolutePath, "get", schema, key)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                null
            } else if (process.exitValue() != 0) {
                null
            } else {
                val output = process.inputStream.use { stream -> readBoundedUtf8(stream, maxOutputBytes) }
                completedNormally = true
                output
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failure: Exception) {
            ZephyrLogger.warn("Failed to read desktop setting $schema.$key (${failure::class.simpleName}).")
            null
        } finally {
            process?.let { active ->
                if (!completedNormally || active.isAlive) {
                    active.destroyForcibly()
                }
                closeQuietly(active.outputStream)
                closeQuietly(active.inputStream)
                closeQuietly(active.errorStream)
            }
        }
    }
}

private fun readBoundedUtf8(
    input: InputStream,
    maxBytes: Int,
): String {
    val output = ByteArrayOutputStream(minOf(maxBytes, 256))
    val buffer = ByteArray(minOf(maxBytes, 1024))
    var remaining = maxBytes
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (count < 0) break
        output.write(buffer, 0, count)
        remaining -= count
    }
    return output.toString(StandardCharsets.UTF_8)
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
