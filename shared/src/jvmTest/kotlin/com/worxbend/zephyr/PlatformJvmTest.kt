package com.worxbend.zephyr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class PlatformJvmTest {
    @Test
    fun readGsettingsIgnoresStderrAndNonZeroExitCodes() =
        runBlocking {
            withExecutable("printf 'dark\\n' >&2; exit 1") { executable ->
                assertNull(readGsettings("org.gnome.desktop.interface", "color-scheme", executable = executable.toFile()))
            }
            withExecutable("printf 'prefer-dark\\n' >&2; printf \"'default'\\n\"") { executable ->
                assertEquals(
                    "'default'",
                    readGsettings("org.gnome.desktop.interface", "color-scheme", executable = executable.toFile())?.trim(),
                )
            }
            assertNull(
                readGsettings(
                    "org.gnome.desktop.interface",
                    "color-scheme",
                    executable = File("/nonexistent/zephyr-gsettings"),
                ),
            )
        }

    @Test
    fun readGsettingsTerminatesTimedOutAndCancelledSubprocesses() =
        runBlocking {
            withExecutable("printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"; exec sleep 30") { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 500L,
                        )
                    }
                try {
                    val pidFile = Path.of("$executable.pid")
                    val pid = awaitPidFile(pidFile, 5.seconds)
                    assertNull(result.await())
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid))
                } finally {
                    result.cancelAndJoin()
                }
            }

            withExecutable("printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"; exec sleep 30") { executable ->
                val entered = CompletableDeferred<Unit>()
                val job =
                    launch {
                        entered.complete(Unit)
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 10_000L,
                        )
                        error("Cancellation was swallowed")
                    }
                try {
                    entered.await()
                    val pidFile = Path.of("$executable.pid")
                    val pid = awaitPidFile(pidFile, 5.seconds)
                    job.cancelAndJoin()
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid))
                } finally {
                    job.cancelAndJoin()
                }
            }
        }

    private suspend fun withExecutable(
        body: String,
        test: suspend (Path) -> Unit,
    ) {
        val scratch = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
        val directory = Files.createTempDirectory(scratch, "zephyr-gsettings-")
        val executable = directory.resolve("gsettings-fixture")
        Files.writeString(executable, "#!/bin/sh\n$body\n")
        check(executable.toFile().setExecutable(true))
        try {
            test(executable)
        } finally {
            val pidFile = Path.of("$executable.pid")
            if (Files.exists(pidFile)) {
                Files.readString(pidFile).trim().toLongOrNull()?.let { pid ->
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                }
            }
            directory.toFile().deleteRecursively()
        }
    }
}
