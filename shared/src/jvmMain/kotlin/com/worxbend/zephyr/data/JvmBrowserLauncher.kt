package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import java.awt.Desktop
import java.net.URI

internal class JvmBrowserLauncher : BrowserLauncher {
    override fun openHttps(url: String): Boolean {
        if (!isValidHttpsUrl(url) || !Desktop.isDesktopSupported()) return false
        return try {
            val uri = URI(url)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank())
            val desktop = Desktop.getDesktop()
            if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
            desktop.browse(uri)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to open URL in system browser.", failure)
            false
        }
    }
}

actual fun createBrowserLauncher(): BrowserLauncher = JvmBrowserLauncher()
