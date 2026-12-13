package com.worxbend.zephyr.data

import com.worxbend.zephyr.awaitFile
import kotlinx.coroutines.runBlocking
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
    fun passesArgumentsWithoutShellInterpolation() {
        val service = JvmDesktopNotificationService(File("/bin/true"))

        assertTrue(service.show("Update; ignored", "\$(touch /tmp/ignored)"))
    }

    @Test
    fun insertsOptionTerminatorBeforeTitleAndMessage() =
        runBlocking {
            val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
            val directory = Files.createTempDirectory(scratch, "zephyr-notify-test-")
            try {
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
                assertTrue(service.show("--urgency=critical", "--expire-time=0"))

                awaitFile(argsFile, 5.seconds)
                val args = Files.readAllLines(argsFile)
                assertEquals(
                    listOf("--app-name=Zephyr", "--icon=dialog-information", "--", "--urgency=critical", "--expire-time=0"),
                    args,
                )
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
}
