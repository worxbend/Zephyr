package com.worxbend.zephyr.data

import kotlinx.coroutines.CancellationException
import java.awt.HeadlessException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JvmClipboardServiceTest {
    @Test
    fun copyHandsTheExactTextToTheClipboardAndReportsSuccess() {
        val copied = mutableListOf<String>()

        assertTrue(JvmClipboardService(setContents = copied::add).copy("sdk install java 21.0.5-tem"))
        assertEquals(listOf("sdk install java 21.0.5-tem"), copied)
    }

    @Test
    fun unavailableClipboardExceptionsAreReportedAsFailedCopies() {
        listOf(IllegalStateException("Clipboard is currently unavailable"), HeadlessException()).forEach { failure ->
            assertFalse(JvmClipboardService(setContents = { throw failure }).copy("text"), failure::class.simpleName)
        }
    }

    @Test
    fun cancellationAndErrorsAreRethrownRatherThanReportedAsFailedCopies() {
        val cancellation = CancellationException("copy cancelled")
        assertSame(cancellation, assertFailsWith<CancellationException> { JvmClipboardService { throw cancellation }.copy("text") })

        val fatal = AssertionError("fatal clipboard error")
        assertSame(fatal, assertFailsWith<AssertionError> { JvmClipboardService { throw fatal }.copy("text") })
    }
}
