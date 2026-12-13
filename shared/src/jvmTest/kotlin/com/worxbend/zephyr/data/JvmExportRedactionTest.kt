package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.emitLog
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun unclosedQuotedApostropheInputsCompleteInLinearTime() {
        val redactor = SensitiveTextRedactor(emptyList())
        val inputs =
            listOf(
                "\"/srv/" + "O'Reilly/".repeat(250),
                "'/srv/" + "O'Reilly/".repeat(250),
                "'/srv/" + "a' ".repeat(250) + "tail",
            )
        redactor.redact("\"/srv/O'Reilly/warm")
        inputs.forEach { input ->
            val started = System.nanoTime()
            val result = redactor.redact(input)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 10, "Expected <10ms, took ${elapsedMillis}ms")
            assertFalse(result.contains("Reilly"))
            assertTrue(result.contains("<redacted-path>"))
        }
    }

    @Test
    fun scrubsUrlCredentialsAndAuthHeadersWhileKeepingCredentialFreeUrls() {
        val redactor = SensitiveTextRedactor(listOf("/home/alice"))
        val redacted =
            redactor.redact(
                "Proxy http://alice:s3cr3t@proxy.example.com:8080/api " +
                    "docs https://example.test/docs/java " +
                    "Proxy-Authorization: Basic YWxpY2U6czNjcjN0",
            )
        assertTrue(redacted.contains("http://<redacted-credentials>@proxy.example.com:8080/api"), redacted)
        assertTrue(redacted.contains("https://example.test/docs/java"), redacted)
        assertTrue(redacted.contains("Proxy-Authorization: <redacted-credentials>"), redacted)
        assertFalse(redacted.contains("s3cr3t"), redacted)
        assertFalse(redacted.contains("YWxpY2U6czNjcjN0"), redacted)
        assertEquals(redacted, redactor.redact(redacted))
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
}
