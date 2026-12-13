package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.currentLogRedactor
import com.worxbend.zephyr.logging.emitLog
import com.worxbend.zephyr.logging.invalidateLogRedactor
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JvmExportRedactionTest {
    @Test
    fun sensitivePathsIncludePersistedCustomSdkmanHomeOutsideUserHome() {
        assertEquals(
            listOf("/home/alex", "/opt/environment-sdkman", "/srv/custom-sdkman"),
            defaultSensitiveExportPaths(
                userHome = "/home/alex",
                environmentSdkmanHome = "/opt/environment-sdkman",
                configuredSdkmanHome = "/srv/custom-sdkman",
            ),
        )
    }

    @Test
    fun duplicateAndBlankSensitivePathsAreRemoved() {
        assertEquals(
            listOf("/home/alex"),
            defaultSensitiveExportPaths("/home/alex", "", "/home/alex"),
        )
    }

    @Test
    fun loggerRedactsMessagesAndThrowableChainsBeforeEmitting() {
        val buffer = ByteArrayOutputStream()
        val stream = PrintStream(buffer, true, StandardCharsets.UTF_8)
        val redactor = SensitiveTextRedactor(listOf("/home/alice"))
        val failure =
            IllegalStateException(
                "Failed via http://alice:top-secret@proxy.example.com:8080 at /home/alice/.sdkman",
                RuntimeException("Authorization: Bearer secret-bearer-token"),
            )

        emitLog("ERROR", "Request to /home/alice/project with Proxy-Authorization: Basic dXNlcjpwYXNz", failure, stream, redactor)

        val logged = buffer.toString(StandardCharsets.UTF_8)
        assertFalse(logged.contains("top-secret"), logged)
        assertFalse(logged.contains("secret-bearer-token"), logged)
        assertFalse(logged.contains("dXNlcjpwYXNz"), logged)
        assertFalse(logged.contains("/home/alice"), logged)
        assertTrue(logged.contains("<redacted-credentials>"), logged)
        assertTrue(logged.contains("<redacted-path>"), logged)
    }

    @Test
    fun cachedLogRedactorReusesSnapshotUntilInvalidated() {
        invalidateLogRedactor()
        try {
            val invocations = AtomicInteger(0)
            val first =
                currentLogRedactor {
                    invocations.incrementAndGet()
                    listOf("/srv/first-home")
                }
            val second =
                currentLogRedactor {
                    invocations.incrementAndGet()
                    listOf("/srv/should-not-run")
                }
            assertSame(first, second)
            assertEquals(1, invocations.get())
            assertEquals("path <redacted-path>", first.redact("path /srv/first-home/bin"))

            invalidateLogRedactor()
            val refreshed =
                currentLogRedactor {
                    invocations.incrementAndGet()
                    listOf("custom-relative-home")
                }
            assertNotSame(first, refreshed)
            assertEquals(2, invocations.get())
            assertEquals("path <redacted-path>", refreshed.redact("path custom-relative-home/bin"))
        } finally {
            invalidateLogRedactor()
        }
    }
}
