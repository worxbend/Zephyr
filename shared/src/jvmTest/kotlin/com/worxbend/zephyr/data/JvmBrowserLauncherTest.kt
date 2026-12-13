package com.worxbend.zephyr.data

import com.worxbend.zephyr.RecordingDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmBrowserLauncherTest {
    @Test
    fun openHttpsRejectsInvalidUrlsWithoutInvokingDesktop() {
        var desktopChecked = false
        var browsedUri: URI? = null
        val launcher =
            JvmBrowserLauncher(
                isDesktopSupported = {
                    desktopChecked = true
                    true
                },
                browseUri = { uri ->
                    browsedUri = uri
                    true
                },
            )

        val invalidUrls =
            listOf(
                "",
                "http://example.com/releases",
                "file:///etc/passwd",
                "javascript:alert(1)",
                "https://user@example.com/releases",
                "https://example.com:8443/releases",
                "https://localhost/releases",
                "https://example.com/has space",
                "https://example.com/\nnewline",
                "https://example.com/\u0085c1control",
                "https://example.com/" + "a".repeat(2_029),
            )

        for (url in invalidUrls) {
            assertFalse(launcher.openHttps(url), "Expected rejection for: $url")
        }
        assertFalse(desktopChecked, "Desktop support check must not run for invalid URLs")
        assertEquals(null, browsedUri, "Desktop browse must not run for invalid URLs")
    }

    @Test
    fun openHttpsRejectsMalformedUriWithoutCallingBrowse() {
        var browsed = false
        val launcher =
            JvmBrowserLauncher(
                isDesktopSupported = { true },
                browseUri = {
                    browsed = true
                    true
                },
            )

        assertFalse(launcher.openHttps("https://example.com/[unencoded]"))
        assertFalse(browsed)
    }

    @Test
    fun openHttpsReturnsFalseWithoutCallingBrowseWhenDesktopIsUnsupported() {
        var browsed = false
        val launcher =
            JvmBrowserLauncher(
                isDesktopSupported = { false },
                browseUri = {
                    browsed = true
                    true
                },
            )

        assertFalse(launcher.openHttps("https://docs.gradle.org/8.14/release-notes.html"))
        assertFalse(browsed)
    }

    @Test
    fun openHttpsDelegatesValidatedUriHandlesExceptionsAndDispatchesAsyncOnInjectedIoDispatcher() =
        runTest {
            val ioDispatcher = RecordingDispatcher(StandardTestDispatcher(testScheduler))
            val browsed = mutableListOf<URI>()
            val launcher =
                JvmBrowserLauncher(
                    ioDispatcher = ioDispatcher,
                    isDesktopSupported = { true },
                    browseUri = { uri ->
                        browsed += uri
                        true
                    },
                )

            assertEquals(0, ioDispatcher.dispatchCount)
            assertTrue(launcher.openHttpsAsync("https://docs.gradle.org/8.14/release-notes.html"))
            assertEquals(1, ioDispatcher.dispatchCount)
            assertEquals(listOf(URI("https://docs.gradle.org/8.14/release-notes.html")), browsed)

            val failingLauncher =
                JvmBrowserLauncher(
                    isDesktopSupported = { true },
                    browseUri = { throw IOException("desktop browser failed") },
                )
            assertFalse(failingLauncher.openHttps("https://example.com/releases"))

            val fatalLauncher =
                JvmBrowserLauncher(
                    isDesktopSupported = { true },
                    browseUri = { throw AssertionError("fatal desktop error") },
                )
            assertFailsWith<AssertionError> {
                fatalLauncher.openHttps("https://example.com/releases")
            }
        }
}
