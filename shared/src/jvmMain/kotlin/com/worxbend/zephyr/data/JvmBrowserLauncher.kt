package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.net.URI

internal class JvmBrowserLauncher(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isDesktopSupported: () -> Boolean = Desktop::isDesktopSupported,
    private val browseUri: (URI) -> Boolean = ::browseWithSystemDesktop,
) : BrowserLauncher {
    override suspend fun openHttpsAsync(url: String): Boolean = withContext(ioDispatcher) { openHttps(url) }

    override fun openHttps(url: String): Boolean {
        if (!isValidHttpsUrl(url) || !isDesktopSupported()) return false
        return try {
            val uri = URI(url)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank())
            browseUri(uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to open URL in system browser.", failure)
            false
        }
    }
}

private fun browseWithSystemDesktop(uri: URI): Boolean {
    val desktop = Desktop.getDesktop()
    if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
    desktop.browse(uri)
    return true
}

actual fun createBrowserLauncher(): BrowserLauncher = JvmBrowserLauncher()
