package com.worxbend.zephyr.data

import com.worxbend.zephyr.RecordingDispatcher
import com.worxbend.zephyr.awaitFile
import com.worxbend.zephyr.testScratchDirectory
import com.worxbend.zephyr.writeScratchExecutable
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
            val directory = testScratchDirectory("zephyr-notify-shell-test-")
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
            val directory = testScratchDirectory("zephyr-notify-test-")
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
        val notifier =
            writeScratchExecutable(
                directory,
                "notify-send-fixture",
                "printf '%s\\n' \"\$@\" > \"${argsTempFile.toAbsolutePath()}\" && " +
                    "mv \"${argsTempFile.toAbsolutePath()}\" \"${argsFile.toAbsolutePath()}\"",
            )

        val service = JvmDesktopNotificationService(notifier.toFile())
        assertTrue(service.show(title, message))
        awaitFile(argsFile, 5.seconds)
        return Files.readAllLines(argsFile)
    }

    @Test
    fun showAsyncDispatchesViaInjectedIoDispatcher() =
        runTest {
            val directory = testScratchDirectory("zephyr-notify-async-test-")
            try {
                val notifier = writeScratchExecutable(directory, "notify-send-fixture", "exit 0")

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

    @Test
    fun showDetachesStandardInputOutputAndErrorRedirects() {
        val directory = testScratchDirectory("zephyr-notify-stdio-test-")
        try {
            val notifier = writeScratchExecutable(directory, "notify-send-fixture", "exit 0")
            var captured: ProcessBuilder? = null
            val service =
                JvmDesktopNotificationService(
                    executable = notifier.toFile(),
                    processStarter = { captured = it },
                )

            assertTrue(service.show("Update", "Ready"))
            val process = requireNotNull(captured)
            assertEquals(ProcessBuilder.Redirect.from(File("/dev/null")), process.redirectInput())
            assertEquals(ProcessBuilder.Redirect.DISCARD, process.redirectOutput())
            assertEquals(ProcessBuilder.Redirect.DISCARD, process.redirectError())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun notifierReceivesImmediateEofOnStandardInput() =
        runBlocking {
            val directory = testScratchDirectory("zephyr-notify-eof-test-")
            try {
                val marker = directory.resolve("eof.done")
                val markerTmp = directory.resolve("eof.done.tmp")
                val notifier =
                    writeScratchExecutable(
                        directory,
                        "notify-send-eof-fixture",
                        "cat >/dev/null && printf 'eof' > \"${markerTmp.toAbsolutePath()}\" && " +
                            "mv \"${markerTmp.toAbsolutePath()}\" \"${marker.toAbsolutePath()}\"",
                    )

                val service = JvmDesktopNotificationService(notifier.toFile())
                assertTrue(service.show("Update", "Ready"))
                awaitFile(marker, 5.seconds)
                assertEquals("eof", Files.readString(marker))
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
}
