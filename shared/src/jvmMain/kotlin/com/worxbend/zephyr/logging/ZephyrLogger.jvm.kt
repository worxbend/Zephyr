package com.worxbend.zephyr.logging

import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicReference

private data class LogRedactorConfig(
    val generation: Long,
    val sensitivePathsProvider: (() -> List<String>)?,
)

private data class CachedLogRedactor(
    val generation: Long,
    val redactor: SensitiveTextRedactor,
)

private val logRedactorConfig = AtomicReference(LogRedactorConfig(generation = 0L, sensitivePathsProvider = null))
private val cachedLogRedactor = AtomicReference<CachedLogRedactor?>(null)

internal actual fun logWarning(
    message: String,
    throwable: Throwable?,
) {
    emitLog("WARN", message, throwable)
}

internal actual fun logError(
    message: String,
    throwable: Throwable?,
) {
    emitLog("ERROR", message, throwable)
}

/** Registers an optional leaf hook supplying additional sensitive paths (such as a configured SDKMAN home) for process logs. */
fun registerLogSensitivePathsProvider(provider: (() -> List<String>)?) {
    logRedactorConfig.updateAndGet { current -> LogRedactorConfig(current.generation + 1L, provider) }
    cachedLogRedactor.set(null)
}

/** Redacts sensitive paths, URL credentials, and authorization headers using the configured process [SensitiveTextRedactor]. */
fun redactSensitiveText(text: String): String = currentLogRedactor().redact(text)

internal fun currentLogRedactor(): SensitiveTextRedactor {
    val config = logRedactorConfig.get()
    cachedLogRedactor.get()?.takeIf { it.generation == config.generation }?.let { return it.redactor }
    val suppliedPaths = config.sensitivePathsProvider?.let(::readSensitivePathsOrEmpty).orEmpty()
    val created = SensitiveTextRedactor(defaultLogSensitivePaths() + suppliedPaths)
    val candidate = CachedLogRedactor(config.generation, created)
    while (true) {
        if (logRedactorConfig.get().generation != config.generation) {
            return created
        }
        val existing = cachedLogRedactor.get()
        if (existing != null) {
            if (existing.generation == config.generation) {
                return existing.redactor
            }
            if (existing.generation > config.generation) {
                return created
            }
        }
        if (cachedLogRedactor.compareAndSet(existing, candidate)) {
            return created
        }
    }
}

internal fun createLogRedactor(pathsProvider: () -> List<String>): SensitiveTextRedactor = SensitiveTextRedactor(pathsProvider())

internal fun invalidateLogRedactor() {
    logRedactorConfig.updateAndGet { current -> current.copy(generation = current.generation + 1L) }
    cachedLogRedactor.set(null)
}

internal fun emitLog(
    level: String,
    message: String,
    throwable: Throwable?,
    stream: PrintStream = System.err,
    redactor: SensitiveTextRedactor = currentLogRedactor(),
) {
    val redactedMessage = redactor.redact(message)
    if (throwable == null) {
        stream.println("[Zephyr][$level] $redactedMessage")
        return
    }
    val stackTrace =
        StringWriter()
            .also { buffer ->
                PrintWriter(buffer).use { writer ->
                    throwable.printStackTrace(writer)
                }
            }.toString()
    stream.println("[Zephyr][$level] $redactedMessage\n${redactor.redact(stackTrace).trimEnd()}")
}

private fun defaultLogSensitivePaths(): List<String> =
    listOfNotNull(
        readSensitivePathOrNull { System.getProperty("user.home") },
        readSensitivePathOrNull { System.getenv("SDKMAN_DIR") },
    ).filter(String::isNotBlank).distinct()

private inline fun readSensitivePathOrNull(provider: () -> String?): String? =
    try {
        provider()
    } catch (_: Exception) {
        null
    }

private fun readSensitivePathsOrEmpty(provider: () -> List<String>): List<String> =
    try {
        provider()
    } catch (_: Exception) {
        emptyList()
    }
