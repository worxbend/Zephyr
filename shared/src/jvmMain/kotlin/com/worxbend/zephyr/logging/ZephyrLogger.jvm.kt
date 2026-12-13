package com.worxbend.zephyr.logging

import com.worxbend.zephyr.data.SensitiveTextRedactor
import com.worxbend.zephyr.data.defaultSensitiveExportPaths
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicReference

private val cachedLogRedactor = AtomicReference<SensitiveTextRedactor?>(null)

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

internal fun currentLogRedactor(pathsProvider: () -> List<String> = ::defaultSensitiveExportPaths): SensitiveTextRedactor {
    cachedLogRedactor.get()?.let { return it }
    val created = SensitiveTextRedactor(pathsProvider())
    return if (cachedLogRedactor.compareAndSet(null, created)) {
        created
    } else {
        cachedLogRedactor.get() ?: created
    }
}

internal fun invalidateLogRedactor() {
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
