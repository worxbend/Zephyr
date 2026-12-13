package com.worxbend.zephyr.data

import kotlinx.coroutines.CancellationException
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DocumentDialogsTest {
    @Test
    fun onDocumentEdtUnwrapsInvocationTargetExceptionCause() {
        val checkedCause = IllegalArgumentException("dialog rejected input")
        val thrownException =
            assertFailsWith<IllegalArgumentException> {
                onDocumentEdt(
                    isEdt = { false },
                    invokeAndWait = { throw InvocationTargetException(checkedCause) },
                ) { "unreachable" }
            }
        assertSame(checkedCause, thrownException)

        val fatalCause = AssertionError("dialog assertion error")
        val thrownError =
            assertFailsWith<AssertionError> {
                onDocumentEdt(
                    isEdt = { false },
                    invokeAndWait = { throw InvocationTargetException(fatalCause) },
                ) { "unreachable" }
            }
        assertSame(fatalCause, thrownError)
    }

    @Test
    fun onDocumentEdtRethrowsInvocationTargetExceptionWhenCauseIsNull() {
        val wrapper = InvocationTargetException(null)
        val thrown =
            assertFailsWith<InvocationTargetException> {
                onDocumentEdt(
                    isEdt = { false },
                    invokeAndWait = { throw wrapper },
                ) { "unreachable" }
            }
        assertSame(wrapper, thrown)
    }

    @Test
    fun onDocumentEdtRestoresInterruptFlagAndThrowsCancellationExceptionOnInterrupt() {
        val interrupted = InterruptedException("wait interrupted")
        try {
            val thrown =
                assertFailsWith<CancellationException> {
                    onDocumentEdt(
                        isEdt = { false },
                        invokeAndWait = { throw interrupted },
                    ) { "unreachable" }
                }
            assertEquals("Document dialog was interrupted.", thrown.message)
            assertSame(interrupted, thrown.cause)
            assertTrue(Thread.currentThread().isInterrupted, "Expected thread interrupt flag to be restored")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun onDocumentEdtInvokesBlockDirectlyWhenAlreadyOnEdt() {
        var invokedOffThread = false
        val value =
            onDocumentEdt(
                isEdt = { true },
                invokeAndWait = { invokedOffThread = true },
            ) { "direct-result" }
        assertEquals("direct-result", value)
        assertFalse(invokedOffThread)
    }
}
