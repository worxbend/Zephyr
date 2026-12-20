package com.worxbend.zephyr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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

    @Test
    fun readGsettingsChecksCanExecuteOffCallerThread() =
        runBlocking {
            val callerThreadName = "zephyr-platform-caller-test"
            val callerDispatcher =
                Executors
                    .newSingleThreadExecutor { runnable -> Thread(runnable, callerThreadName) }
                    .asCoroutineDispatcher()
            try {
                val callerThread = AtomicReference<Thread>()
                val canExecuteThread = AtomicReference<Thread>()
                val probeExecutable =
                    object : File("/nonexistent/zephyr-gsettings-probe") {
                        override fun canExecute(): Boolean {
                            canExecuteThread.set(Thread.currentThread())
                            return false
                        }
                    }

                val result =
                    withContext(callerDispatcher) {
                        callerThread.set(Thread.currentThread())
                        assertTrue(Thread.currentThread().name.startsWith(callerThreadName))
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = probeExecutable,
                        )
                    }

                assertNull(result)
                assertNotNull(canExecuteThread.get())
                assertTrue(canExecuteThread.get() !== callerThread.get(), "executable.canExecute() must run on Dispatchers.IO")
            } finally {
                callerDispatcher.close()
            }
        }

    @Test
    fun readGsettingsCapsStdoutAtConfiguredByteLimit() =
        runBlocking {
            withExecutable("head -c 16384 /dev/zero | tr '\\0' 'a'") { executable ->
                val defaultCapped =
                    assertNotNull(
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                        ),
                    )
                assertEquals(4 * 1024, defaultCapped.toByteArray(StandardCharsets.UTF_8).size)
                assertEquals("a".repeat(4 * 1024), defaultCapped)

                val customCapped =
                    assertNotNull(
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            maxOutputBytes = 128,
                        ),
                    )
                assertEquals(128, customCapped.toByteArray(StandardCharsets.UTF_8).size)
                assertEquals("a".repeat(128), customCapped)
            }
        }

    @Test
    fun readGsettingsRejectsNonPositiveTimeoutAndMaxOutputBytes() =
        runBlocking {
            for (invalidTimeout in listOf(0L, -1L, -250L)) {
                val failure =
                    assertFailsWith<IllegalArgumentException> {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = File("/nonexistent/zephyr-gsettings"),
                            timeoutMillis = invalidTimeout,
                        )
                    }
                assertEquals("Timeout must be positive.", failure.message)
            }
            for (invalidLimit in listOf(0, -1, -128)) {
                assertFailsWith<IllegalArgumentException> {
                    readGsettings(
                        "org.gnome.desktop.interface",
                        "color-scheme",
                        executable = File("/nonexistent/zephyr-gsettings"),
                        maxOutputBytes = invalidLimit,
                    )
                }
            }
        }

    @Test
    fun readGsettingsTerminatesLingeringDescendantHoldingStdoutOpenWithinDeadline() =
        runBlocking {
            val body =
                "sleep 30 &\n" +
                    "child_pid=\$!\n" +
                    "printf '%s' \"\$child_pid\" > \"\$0.child.pid.tmp\" && mv \"\$0.child.pid.tmp\" \"\$0.child.pid\"\n" +
                    "printf \"'prefer-dark'\\n\"\n" +
                    "exit 0\n"
            withExecutable(body) { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 300L,
                        )
                    }
                try {
                    val childPid = awaitPidFile(Path.of("$executable.child.pid"), 5.seconds)
                    assertNull(result.await(), "Lingering descendant holding stdout open must time out and return null")
                    awaitProcessStopped(childPid, 5.seconds)
                    assertFalse(isProcessAlive(childPid), "Lingering descendant must be forcibly terminated")
                } finally {
                    result.cancelAndJoin()
                }
            }
        }

    @Test
    fun readGsettingsDrainsLargeOutputConcurrentlyWithoutDeadlockAndTerminatesOverflowingProcess() =
        runBlocking {
            val body =
                "printf '%s' \"\$\$\" > \"\$0.pid.tmp\" && mv \"\$0.pid.tmp\" \"\$0.pid\"\n" +
                    "exec yes a\n"
            withExecutable(body) { executable ->
                val result =
                    async {
                        readGsettings(
                            "org.gnome.desktop.interface",
                            "color-scheme",
                            executable = executable.toFile(),
                            timeoutMillis = 5_000L,
                            maxOutputBytes = 256,
                        )
                    }
                try {
                    val pid = awaitPidFile(Path.of("$executable.pid"), 5.seconds)
                    val output = assertNotNull(result.await())
                    assertEquals(256, output.toByteArray(StandardCharsets.UTF_8).size)
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Overflowing process must be terminated once maxOutputBytes is reached")
                } finally {
                    result.cancelAndJoin()
                }
            }
        }

    private suspend fun withExecutable(
        body: String,
        test: suspend (Path) -> Unit,
    ) = withScratchExecutable("zephyr-gsettings-", "gsettings-fixture", body, test)
}
