package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

internal class JvmClipboardService(
    private val setContents: (String) -> Unit = ::setSystemClipboardText,
) : ClipboardService {
    override fun copy(text: String): Boolean =
        try {
            setContents(text)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to copy text to system clipboard.", failure)
            false
        }
}

private fun setSystemClipboardText(text: String) {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
}

actual fun createClipboardService(): ClipboardService = JvmClipboardService()
