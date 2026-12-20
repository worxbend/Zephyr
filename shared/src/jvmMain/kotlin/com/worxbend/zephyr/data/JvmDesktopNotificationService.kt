package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal class JvmDesktopNotificationService(
    private val executable: File = File("/usr/bin/notify-send"),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val processStarter: (ProcessBuilder) -> Unit = { it.start() },
) : DesktopNotificationService {
    override suspend fun showAsync(
        title: String,
        message: String,
    ): Boolean = withContext(ioDispatcher) { show(title, message) }

    override fun show(
        title: String,
        message: String,
    ): Boolean {
        if (!executable.canExecute()) return false
        return try {
            val process =
                ProcessBuilder(
                    executable.absolutePath,
                    "--app-name=Zephyr",
                    "--icon=dialog-information",
                    "--",
                    title,
                    message,
                ).redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
            processStarter(process)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to show desktop notification.", failure)
            false
        }
    }

    private companion object {
        const val NULL_DEVICE = "/dev/null"
    }
}

actual fun createDesktopNotificationService(): DesktopNotificationService = JvmDesktopNotificationService()
