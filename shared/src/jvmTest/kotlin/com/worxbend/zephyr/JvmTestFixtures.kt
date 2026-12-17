package com.worxbend.zephyr

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Scratch root shared by every JVM fixture. Gradle points `TMPDIR` and `java.io.tmpdir` at a task-owned
 * build directory; IDE and CI runs resolve the same `TMPDIR` -> `RUNNER_TEMP` -> `java.io.tmpdir` order.
 */
internal fun testScratchRoot(): Path =
    Path.of(
        listOf(System.getenv("TMPDIR"), System.getenv("RUNNER_TEMP")).firstOrNull { !it.isNullOrBlank() }
            ?: System.getProperty("java.io.tmpdir"),
    )

/** A fresh canonical directory under [testScratchRoot]; the caller deletes it. */
internal fun testScratchDirectory(prefix: String): Path = Files.createTempDirectory(testScratchRoot(), prefix).toRealPath()

/** Writes an executable `/bin/sh` fixture named [name] into [directory]. */
internal fun writeScratchExecutable(
    directory: Path,
    name: String,
    body: String,
): Path {
    val executable = directory.resolve(name)
    Files.writeString(executable, "#!/bin/sh\n$body\n")
    check(executable.toFile().setExecutable(true)) { "Fixture $name could not be made executable." }
    return executable
}

/**
 * Runs [test] with a scratch shell fixture. Even when the test fails, only processes the fixture recorded in
 * sibling `*.pid` or `*.child` files are terminated before the scratch directory is deleted.
 */
internal suspend fun withScratchExecutable(
    prefix: String,
    name: String,
    body: String,
    test: suspend (Path) -> Unit,
) {
    val directory = testScratchDirectory(prefix)
    try {
        test(writeScratchExecutable(directory, name, body))
    } finally {
        terminateRecordedFixtureProcesses(directory)
        directory.toFile().deleteRecursively()
    }
}

private fun terminateRecordedFixtureProcesses(directory: Path) {
    Files.newDirectoryStream(directory, "*.{pid,child}").use { pidFiles ->
        pidFiles.forEach { pidFile ->
            Files.readString(pidFile).trim().toLongOrNull()?.let { pid ->
                if (isProcessAlive(pid)) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }
    }
}

/** An in-memory process that has already exited successfully, so signal fixtures never spawn host binaries. */
internal class CompletedProcess : Process() {
    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getInputStream(): InputStream = InputStream.nullInputStream()

    override fun getErrorStream(): InputStream = InputStream.nullInputStream()

    override fun waitFor(): Int = 0

    override fun waitFor(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = true

    override fun exitValue(): Int = 0

    override fun destroy() = Unit

    override fun isAlive(): Boolean = false
}
