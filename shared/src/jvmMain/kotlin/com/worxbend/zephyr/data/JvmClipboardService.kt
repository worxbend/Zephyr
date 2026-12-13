package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

internal class JvmClipboardService : ClipboardService {
    override fun copy(text: String): Boolean =
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to copy text to system clipboard.", failure)
            false
        }
}

actual fun createClipboardService(): ClipboardService = JvmClipboardService()
