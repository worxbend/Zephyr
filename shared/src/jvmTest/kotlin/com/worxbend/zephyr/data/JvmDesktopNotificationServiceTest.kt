package com.worxbend.zephyr.data

import com.worxbend.zephyr.RecordingDispatcher
import com.worxbend.zephyr.awaitFile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class JvmDesktopNotificationServiceTest {
    @Test
    fun reportsUnsupportedWhenNotifierIsUnavailable() {
        val service = JvmDesktopNotificationService(File("/definitely/missing/notify-send"))

        assertFalse(service.show("Update", "One update is available"))
    }

    @Test
    fun passesArgumentsWithoutShellInterpolation() =
        runBlocking {
            val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
            val directory = Files.createTempDirectory(scratch, "zephyr-notify-shell-test-")
            try {
                val marker = directory.resolve("injected-marker")
                val title = "Update; touch ${marker.toAbsolutePath()}"
                val message = "\$(touch ${marker.toAbsolutePath()}) `touch ${marker.toAbsolutePath()}`"
                val args = captureNotifierArguments(directory, title, message)
                assertEquals(
                    listOf("--app-name=Zephyr", "--icon=dialog-information", "--", title, message),
                    args,
                )
                assertFalse(Files.exists(marker))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun insertsOptionTerminatorBeforeTitleAndMessage() =
        runBlocking {
            val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
            val directory = Files.createTempDirectory(scratch, "zephyr-notify-test-")
            try {
                val args = captureNotifierArguments(directory, "--urgency=critical", "--expire-time=0")
                assertEquals(
                    listOf("--app-name=Zephyr", "--icon=dialog-information", "--", "--urgency=critical", "--expire-time=0"),
                    args,
                )
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    private suspend fun captureNotifierArguments(
        directory: Path,
        title: String,
        message: String,
    ): List<String> {
        val argsFile = directory.resolve("args.txt")
        val argsTempFile = directory.resolve("args.txt.tmp")
        val notifier = directory.resolve("notify-send-fixture")
        Files.writeString(
            notifier,
            "#!/bin/sh\n" +
                "printf '%s\\n' \"\$@\" > \"${argsTempFile.toAbsolutePath()}\" && " +
                "mv \"${argsTempFile.toAbsolutePath()}\" \"${argsFile.toAbsolutePath()}\"\n",
        )
        check(notifier.toFile().setExecutable(true))

        val service = JvmDesktopNotificationService(notifier.toFile())
        assertTrue(service.show(title, message))
        awaitFile(argsFile, 5.seconds)
        return Files.readAllLines(argsFile)
    }

    @Test
    fun showAsyncDispatchesViaInjectedIoDispatcher() =
        runTest {
            val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
            val directory = Files.createTempDirectory(scratch, "zephyr-notify-async-test-")
            try {
                val notifier = directory.resolve("notify-send-fixture")
                Files.writeString(notifier, "#!/bin/sh\nexit 0\n")
                check(notifier.toFile().setExecutable(true))

                val ioDispatcher = RecordingDispatcher(StandardTestDispatcher(testScheduler))
                val service =
                    JvmDesktopNotificationService(
                        executable = notifier.toFile(),
                        ioDispatcher = ioDispatcher,
                    )

                assertEquals(0, ioDispatcher.dispatchCount)
                assertTrue(service.showAsync("Update", "Ready"))
                assertEquals(1, ioDispatcher.dispatchCount)
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
}
