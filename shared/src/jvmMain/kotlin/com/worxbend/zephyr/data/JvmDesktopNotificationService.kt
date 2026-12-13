package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import java.io.File

internal class JvmDesktopNotificationService(
    private val executable: File = File("/usr/bin/notify-send"),
) : DesktopNotificationService {
    override fun show(
        title: String,
        message: String,
    ): Boolean {
        if (!executable.canExecute()) return false
        return try {
            ProcessBuilder(
                executable.absolutePath,
                "--app-name=Zephyr",
                "--icon=dialog-information",
                "--",
                title,
                message,
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to show desktop notification.", failure)
            false
        }
    }
}

actual fun createDesktopNotificationService(): DesktopNotificationService = JvmDesktopNotificationService()
