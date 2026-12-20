package com.worxbend.zephyr.data

import kotlinx.coroutines.CancellationException
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileFilter

/** Dialog seam for hermetic document workflow tests; filesystem IO stays off the EDT. */
internal interface DocumentDialogs {
    fun chooseOpen(
        title: String,
        extension: String,
    ): Path?

    fun chooseSave(
        title: String,
        suggestedName: String,
        extension: String,
    ): Path?

    fun confirmOverwrite(path: Path): Boolean
}

internal object SwingDocumentDialogs : DocumentDialogs {
    override fun chooseOpen(
        title: String,
        extension: String,
    ): Path? =
        onDocumentEdt {
            choosePathFromDialog(chooser(title, extension)) { it.showOpenDialog(null) }
        }

    override fun chooseSave(
        title: String,
        suggestedName: String,
        extension: String,
    ): Path? =
        onDocumentEdt {
            val chooser = chooser(title, extension).apply { selectedFile = File(suggestedName) }
            choosePathFromDialog(chooser) { it.showSaveDialog(null) }
        }

    override fun confirmOverwrite(path: Path): Boolean =
        onDocumentEdt {
            JOptionPane.showConfirmDialog(
                null,
                "${path.fileName} already exists. Replace it?",
                "Confirm overwrite",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
            ) == JOptionPane.YES_OPTION
        }

    internal fun chooser(
        title: String,
        extension: String,
    ): JFileChooser =
        JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.FILES_ONLY
            isFileHidingEnabled = false
            fileFilter = DocumentExtensionFileFilter(extension)
        }
}

internal class DocumentExtensionFileFilter(
    extension: String,
) : FileFilter() {
    private val normalizedExtension = extension.trim().removePrefix(".")
    private val suffix = ".$normalizedExtension"

    init {
        require(normalizedExtension.isNotEmpty()) { "Document extension must not be blank." }
    }

    override fun accept(file: File?): Boolean {
        if (file == null) return false
        if (file.isDirectory) return true
        val name = file.name
        return name.equals(suffix, ignoreCase = true) ||
            (name.length > suffix.length && name.endsWith(suffix, ignoreCase = true))
    }

    override fun getDescription(): String = "Documents ($suffix)"
}

internal fun choosePathFromDialog(
    chooser: JFileChooser,
    showDialog: (JFileChooser) -> Int,
): Path? = if (showDialog(chooser) == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.toPath() else null

internal fun <T> onDocumentEdt(
    isEdt: () -> Boolean = SwingUtilities::isEventDispatchThread,
    invokeAndWait: (Runnable) -> Unit = SwingUtilities::invokeAndWait,
    block: () -> T,
): T {
    if (isEdt()) return block()
    val result = AtomicReference<T>()
    try {
        invokeAndWait(Runnable { result.set(block()) })
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException("Document dialog was interrupted.", interrupted)
    }
    return result.get()
}
