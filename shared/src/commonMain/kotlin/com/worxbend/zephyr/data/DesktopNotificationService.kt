package com.worxbend.zephyr.data

interface DesktopNotificationService {
    fun show(
        title: String,
        message: String,
    ): Boolean

    suspend fun showAsync(
        title: String,
        message: String,
    ): Boolean = show(title, message)
}

expect fun createDesktopNotificationService(): DesktopNotificationService
