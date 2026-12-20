package com.worxbend.zephyr.data

import com.worxbend.zephyr.testScratchDirectory
import kotlinx.coroutines.CancellationException
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Path
import javax.swing.JFileChooser
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DocumentDialogsTest {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun swingDocumentChooserShowsHiddenFilesAndAcceptsDotfilesAndExtensionMatches() {
        val root = testScratchDirectory("zephyr-doc-filter-")
        try {
            val hiddenDir = root.resolve(".hidden-dir").createDirectories()
            val dotSdkmanrc = root.resolve(".sdkmanrc").createFile()
            val upperDotSdkmanrc = root.resolve(".SDKMANRC").createFile()
            val namedSdkmanrc = root.resolve("project.sdkmanrc").createFile()
            val upperNamedSdkmanrc = root.resolve("PROJECT.SDKMANRC").createFile()
            val bareName = root.resolve("sdkmanrc").createFile()
            val suffixWithoutDot = root.resolve("mysdkmanrc").createFile()
            val backupFile = root.resolve(".sdkmanrc.bak").createFile()
            val unrelatedFile = root.resolve("notes.txt").createFile()

            val chooser = SwingDocumentDialogs.chooser("Choose a project .sdkmanrc", "sdkmanrc")
            assertEquals("Choose a project .sdkmanrc", chooser.dialogTitle)
            assertEquals(JFileChooser.FILES_ONLY, chooser.fileSelectionMode)
            assertFalse(chooser.isFileHidingEnabled, "POSIX dotfiles must be visible in document chooser")

            val filter = assertIs<DocumentExtensionFileFilter>(chooser.fileFilter)
            assertEquals("Documents (.sdkmanrc)", filter.description)

            assertTrue(filter.accept(root.toFile()))
            assertTrue(filter.accept(hiddenDir.toFile()))
            assertTrue(filter.accept(dotSdkmanrc.toFile()))
            assertTrue(filter.accept(upperDotSdkmanrc.toFile()))
            assertTrue(filter.accept(namedSdkmanrc.toFile()))
            assertTrue(filter.accept(upperNamedSdkmanrc.toFile()))

            assertFalse(filter.accept(bareName.toFile()))
            assertFalse(filter.accept(suffixWithoutDot.toFile()))
            assertFalse(filter.accept(backupFile.toFile()))
            assertFalse(filter.accept(unrelatedFile.toFile()))
            assertFalse(filter.accept(null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun choosePathFromDialogHandlesNullSelectionAndCancellationSafely() {
        val emptyChooser = JFileChooser().apply { selectedFile = null }
        assertNull(choosePathFromDialog(emptyChooser) { JFileChooser.APPROVE_OPTION })
        assertNull(choosePathFromDialog(emptyChooser) { JFileChooser.CANCEL_OPTION })

        val expectedPath = Path.of("/tmp/.sdkmanrc")
        val selectedChooser = JFileChooser().apply { selectedFile = File(expectedPath.toString()) }
        assertEquals(expectedPath, choosePathFromDialog(selectedChooser) { JFileChooser.APPROVE_OPTION })
        assertNull(choosePathFromDialog(selectedChooser) { JFileChooser.CANCEL_OPTION })
    }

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
