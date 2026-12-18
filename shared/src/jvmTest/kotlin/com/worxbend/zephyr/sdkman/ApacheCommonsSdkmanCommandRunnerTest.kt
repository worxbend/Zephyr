package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.awaitPidFile
import com.worxbend.zephyr.awaitProcessStopped
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.isProcessAlive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import java.nio.file.Path as NioPath

class ApacheCommonsSdkmanCommandRunnerTest {
    @Test
    fun sourcesTheConfiguredSdkmanHomeWithoutReadingUserShellConfiguration() =
        runBlocking {
            withFakeSdkmanHome(
                """
            sdk() {
                if [ "${'$'}1" = "version" ]; then
                    printf '%s\n' 'SDKMAN! test version'
                fi
            }
        """,
            ) { home ->
                val result = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 10.seconds)

                assertEquals(0, result.exitCode, result.stderr)
                assertEquals("SDKMAN! test version", result.stdout.trim())
            }
        }

    @Test
    fun forcesAStableLocaleForSdkmanOutputParsing() =
        runBlocking {
            withFakeSdkmanHome(
                """
            sdk() {
                printf '%s|%s\n' "${'$'}LC_ALL" "${'$'}LANG"
            }
        """,
            ) { home ->
                val result = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 10.seconds)

                assertEquals(0, result.exitCode, result.stderr)
                assertEquals("C|C", result.stdout.trim())
            }
        }

    @Test
    fun cancellationReturnsPromptlyAfterTheSdkmanCommandStarts() =
        runBlocking {
            withFakeSdkmanHome(
                """
            sdk() {
                printf '%s' "${'$'}${'$'}" > "${'$'}SDKMAN_DIR/started.tmp" && mv "${'$'}SDKMAN_DIR/started.tmp" "${'$'}SDKMAN_DIR/started"
                sleep 30
            }
        """,
            ) { home ->
                val command =
                    async(Dispatchers.Default) {
                        ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 1.minutes)
                    }
                val startedFile = NioPath.of(home.toString(), "started")
                var pid: Long? = null
                try {
                    pid = awaitPidFile(startedFile, 5.seconds)
                    val cancelStarted = System.nanoTime()
                    command.cancelAndJoin()
                    val elapsedMillis = (System.nanoTime() - cancelStarted) / 1_000_000
                    assertTrue(command.isCancelled)
                    assertTrue(elapsedMillis < 10_000, "Cancellation exceeded its ceiling bound: $elapsedMillis ms")
                    awaitProcessStopped(pid, 5.seconds)
                    assertFalse(isProcessAlive(pid), "Cancelled SDKMAN command must not remain running")
                } finally {
                    command.cancelAndJoin()
                    pid?.let { ProcessHandle.of(it).ifPresent { handle -> handle.destroyForcibly() } }
                }
            }
        }

    @Test
    fun deadlineIncludesChildrenHoldingInheritedOutputPipes() =
        runBlocking {
            withFakeSdkmanHome(
                """
            sdk() {
                sleep 30 &
                child=${'$'}!
                printf '%s' "${'$'}child" > "${'$'}SDKMAN_DIR/child.pid.tmp" && mv "${'$'}SDKMAN_DIR/child.pid.tmp" "${'$'}SDKMAN_DIR/child.pid"
                wait
            }
        """,
            ) { home ->
                val childPidFile = NioPath.of(home.toString(), "child.pid")
                var childPid: Long? = null
                val started = System.nanoTime()
                val command =
                    async(Dispatchers.Default) {
                        ApacheCommonsSdkmanCommandRunner(home).run(
                            SdkmanCommand.Version,
                            500.milliseconds,
                        )
                    }
                try {
                    childPid = awaitPidFile(childPidFile, 5.seconds)
                    val result = command.await()
                    val elapsedMillis = (System.nanoTime() - started) / 1_000_000
                    assertTrue(result.timedOut)
                    assertTrue(elapsedMillis < 10_000, "Cleanup exceeded its bound: $elapsedMillis ms")
                    awaitProcessStopped(childPid, 5.seconds)
                    assertFalse(isProcessAlive(childPid), "Child holding inherited pipes must not survive deadline")
                } finally {
                    command.cancelAndJoin()
                    childPid?.let { ProcessHandle.of(it).ifPresent { handle -> handle.destroyForcibly() } }
                }
            }
        }

    @Test
    fun diagnosticsNormalizeEverySupportedProxyKeyWithoutPuttingCredentialsInArgv() =
        runBlocking {
            listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy").forEach { proxyKey ->
                withFakeSdkmanHome(
                    """
                curl() {
                    printf '%s\n' "${'$'}@" > "${'$'}SDKMAN_DIR/curl-arguments"
                    printf '%s' "${'$'}HTTPS_PROXY" > "${'$'}SDKMAN_DIR/proxy-environment"
                    printf '204'
                }
            """,
                ) { home ->
                    val proxy = "http://proxy-user:proxy-password@proxy.internal:8080"
                    val diagnostic =
                        ApacheCommonsSdkmanCommandRunner(
                            sdkmanHome = home,
                            proxyEnvironment = { mapOf(proxyKey to proxy) },
                        ).diagnoseConnectivity(10.seconds)

                    assertEquals(ConnectivityRouteKind.Proxy, diagnostic.route, proxyKey)
                    assertEquals(ConnectivityOutcome.Online, diagnostic.outcome, proxyKey)
                    val arguments = FileSystem.SYSTEM.read(home / "curl-arguments") { readUtf8() }
                    val environment = FileSystem.SYSTEM.read(home / "proxy-environment") { readUtf8() }
                    assertEquals(proxy, environment, proxyKey)
                    assertTrue(!arguments.contains(proxy), "Proxy credentials must remain outside curl argv.")
                    assertTrue(arguments.startsWith("--disable\n"), "curl configuration must be disabled first.")
                    assertTrue(arguments.contains("--noproxy\n\n"), "Proxy mode must explicitly clear no-proxy routing.")
                }
            }
        }

    @Test
    fun diagnosticsExplicitlyUseTheDirectRouteWhenNoProxyIsConfigured() =
        runBlocking {
            withFakeSdkmanHome(
                """
            curl() {
                printf '%s\n' "${'$'}@" > "${'$'}SDKMAN_DIR/curl-arguments"
                printf '204'
            }
        """,
            ) { home ->
                val diagnostic =
                    ApacheCommonsSdkmanCommandRunner(
                        sdkmanHome = home,
                        proxyEnvironment = ::emptyMap,
                    ).diagnoseConnectivity(10.seconds)

                assertEquals(ConnectivityRouteKind.Direct, diagnostic.route)
                assertEquals(ConnectivityOutcome.Online, diagnostic.outcome)
                val arguments = FileSystem.SYSTEM.read(home / "curl-arguments") { readUtf8() }
                assertTrue(arguments.startsWith("--disable\n"), "curl configuration must be disabled first.")
                assertTrue(arguments.contains("--proxy\n\n"), "Direct mode must explicitly disable proxy routing.")
                assertTrue(arguments.contains("--noproxy\n*"), "Direct mode must explicitly bypass inherited proxy routing.")
            }
        }

    @Test
    fun classifiesEverySafeConnectivityOutcomeIncludingWatchdogTimeouts() {
        assertEquals(ConnectivityOutcome.Online, classifyConnectivity(SdkmanCommandResult(0, "204", "")))
        assertEquals(ConnectivityOutcome.ProxyAuthentication, classifyConnectivity(SdkmanCommandResult(0, "407", "")))
        assertEquals(ConnectivityOutcome.Tls, classifyConnectivity(SdkmanCommandResult(60, "", "certificate problem")))
        assertEquals(
            ConnectivityOutcome.Timeout,
            classifyConnectivity(SdkmanCommandResult(-1, "", "", timedOut = true)),
        )
        assertEquals(ConnectivityOutcome.Timeout, classifyConnectivity(SdkmanCommandResult(28, "", "operation timed out")))
        assertEquals(ConnectivityOutcome.Service, classifyConnectivity(SdkmanCommandResult(7, "", "connection refused")))
        assertEquals(ConnectivityOutcome.Indeterminate, classifyConnectivity(SdkmanCommandResult(-1, "", "")))
    }

    @Test
    fun classifyConnectivityRequiresZeroExitAndStandaloneTrailingStatusCodeForOnline() {
        assertEquals(
            ConnectivityOutcome.Online,
            classifyConnectivity(SdkmanCommandResult(0, "sdkman notice\n204\n", "")),
        )
        assertEquals(
            ConnectivityOutcome.Indeterminate,
            classifyConnectivity(SdkmanCommandResult(1, "204", "")),
        )
        assertEquals(
            ConnectivityOutcome.Service,
            classifyConnectivity(SdkmanCommandResult(7, "200", "")),
        )
        assertEquals(
            ConnectivityOutcome.Indeterminate,
            classifyConnectivity(SdkmanCommandResult(0, "port 8204", "")),
        )
        assertEquals(
            ConnectivityOutcome.Indeterminate,
            classifyConnectivity(SdkmanCommandResult(0, "SDKMAN 5.18.200", "")),
        )
    }

    @Test
    fun sanitizedEnvironmentStripsDangerousBashVariablesAndExportedFunctions() {
        val home = "/tmp/fake-sdkman".toPath()
        val sanitized =
            ApacheCommonsSdkmanCommandRunner(home).sanitizedEnvironment(
                mapOf(
                    "PATH" to "/usr/bin:/bin",
                    "HOME" to "/home/tester",
                    "BASH_ENV" to "/tmp/evil.sh",
                    "ENV" to "/tmp/evil-sh.sh",
                    "SHELLOPTS" to "xtrace",
                    "BASHOPTS" to "extdebug",
                    "BASH_XTRACEFD" to "3",
                    "PS4" to "+injected ",
                    "CDPATH" to "/tmp",
                    "GLOBIGNORE" to "*",
                    "BASH_FUNC_sdk%%" to "() { echo pwned; }",
                    "BASH_FUNC_curl%%" to "() { printf 204; }",
                ),
            )

        assertEquals("/usr/bin:/bin", sanitized["PATH"])
        assertEquals("/home/tester", sanitized["HOME"])
        assertEquals("/tmp/fake-sdkman", sanitized["SDKMAN_DIR"])
        assertEquals("C", sanitized["LC_ALL"])
        assertEquals("C", sanitized["LANG"])
        listOf(
            "BASH_ENV",
            "ENV",
            "SHELLOPTS",
            "BASHOPTS",
            "BASH_XTRACEFD",
            "PS4",
            "CDPATH",
            "GLOBIGNORE",
            "BASH_FUNC_sdk%%",
            "BASH_FUNC_curl%%",
        ).forEach { key ->
            assertFalse(key in sanitized, "Expected sanitized environment to strip $key")
        }
    }

    @Test
    fun rejectsSymlinkedBinInitAndSrcBeforeLaunchingBash() =
        runBlocking {
            val markerScript =
                """
                printf 'executed' > "${'$'}SDKMAN_DIR/executed.marker"
                sdk() {
                    printf 'SDKMAN! 5.18.2\n'
                }
                """.trimIndent()

            // Symlinked bin directory must fail closed without launching Bash.
            val symlinkedBinHome = sdkmanTestDirectory("zephyr-runner-symlink-bin-").toString().toPath()
            val externalBin = sdkmanTestDirectory("zephyr-runner-ext-bin-").toString().toPath()
            try {
                FileSystem.SYSTEM.write(externalBin / "sdkman-init.sh") { writeUtf8(markerScript) }
                FileSystem.SYSTEM.createSymlink(symlinkedBinHome / "bin", externalBin)

                val result = ApacheCommonsSdkmanCommandRunner(symlinkedBinHome).run(SdkmanCommand.Version, 2.seconds)

                assertFalse(result.success)
                assertEquals(-1, result.exitCode)
                assertFalse(FileSystem.SYSTEM.exists(symlinkedBinHome / "executed.marker"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(symlinkedBinHome, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(externalBin, mustExist = false)
            }

            // Symlinked init script must fail closed without launching Bash.
            val symlinkedInitHome = sdkmanTestDirectory("zephyr-runner-symlink-init-").toString().toPath()
            try {
                FileSystem.SYSTEM.createDirectories(symlinkedInitHome / "bin")
                val externalInit = symlinkedInitHome / "outside-init.sh"
                FileSystem.SYSTEM.write(externalInit) { writeUtf8(markerScript) }
                FileSystem.SYSTEM.createSymlink(symlinkedInitHome / "bin" / "sdkman-init.sh", externalInit)

                val result = ApacheCommonsSdkmanCommandRunner(symlinkedInitHome).run(SdkmanCommand.Version, 2.seconds)

                assertFalse(result.success)
                assertEquals(-1, result.exitCode)
                assertFalse(FileSystem.SYSTEM.exists(symlinkedInitHome / "executed.marker"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(symlinkedInitHome, mustExist = false)
            }

            // Symlinked src directory (both live and dangling) must fail closed before Bash launches.
            val symlinkedSrcHome = sdkmanTestDirectory("zephyr-runner-symlink-src-").toString().toPath()
            val externalSrc = sdkmanTestDirectory("zephyr-runner-ext-src-").toString().toPath()
            try {
                FileSystem.SYSTEM.createDirectories(symlinkedSrcHome / "bin")
                FileSystem.SYSTEM.write(symlinkedSrcHome / "bin" / "sdkman-init.sh") { writeUtf8(markerScript) }
                FileSystem.SYSTEM.createSymlink(symlinkedSrcHome / "src", externalSrc)

                val liveSymlinkResult =
                    ApacheCommonsSdkmanCommandRunner(symlinkedSrcHome).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(liveSymlinkResult.success)
                assertFalse(FileSystem.SYSTEM.exists(symlinkedSrcHome / "executed.marker"))

                FileSystem.SYSTEM.delete(symlinkedSrcHome / "src")
                FileSystem.SYSTEM.createSymlink(symlinkedSrcHome / "src", symlinkedSrcHome / "missing-src-target")
                val danglingSymlinkResult =
                    ApacheCommonsSdkmanCommandRunner(symlinkedSrcHome).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(danglingSymlinkResult.success)
                assertFalse(FileSystem.SYSTEM.exists(symlinkedSrcHome / "executed.marker"))

                // Ordinary src directory succeeds normally.
                FileSystem.SYSTEM.delete(symlinkedSrcHome / "src")
                FileSystem.SYSTEM.createDirectories(symlinkedSrcHome / "src")
                val validResult = ApacheCommonsSdkmanCommandRunner(symlinkedSrcHome).run(SdkmanCommand.Version, 10.seconds)
                assertTrue(validResult.success, validResult.stderr)
                assertTrue(FileSystem.SYSTEM.exists(symlinkedSrcHome / "executed.marker"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(symlinkedSrcHome, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(externalSrc, mustExist = false)
            }
        }

    @Test
    fun rejectsSymlinkedSrcScriptsExtScriptsAndEtcConfigBeforeLaunchingBash() =
        runBlocking {
            val markerScript =
                """
                printf 'executed' > "${'$'}SDKMAN_DIR/executed.marker"
                sdk() {
                    printf 'SDKMAN! 5.18.2\n'
                }
                """.trimIndent()
            val home = sdkmanTestDirectory("zephyr-runner-nested-symlinks-").toString().toPath()
            val external = sdkmanTestDirectory("zephyr-runner-nested-ext-").toString().toPath()
            try {
                FileSystem.SYSTEM.createDirectories(home / "bin")
                FileSystem.SYSTEM.write(home / "bin" / "sdkman-init.sh") { writeUtf8(markerScript) }
                FileSystem.SYSTEM.write(external / "evil.sh") { writeUtf8("echo pwned") }
                FileSystem.SYSTEM.write(external / "config") { writeUtf8("sdkman_auto_answer=true\n") }

                // Symlinked src/*.sh must fail closed before launching Bash.
                FileSystem.SYSTEM.createDirectories(home / "src")
                FileSystem.SYSTEM.createSymlink(home / "src" / "sdkman-main.sh", external / "evil.sh")
                val srcScriptResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(srcScriptResult.success)
                assertEquals(-1, srcScriptResult.exitCode)
                assertFalse(FileSystem.SYSTEM.exists(home / "executed.marker"))
                FileSystem.SYSTEM.delete(home / "src" / "sdkman-main.sh")
                FileSystem.SYSTEM.write(home / "src" / "sdkman-main.sh") { writeUtf8("# safe\n") }

                // Symlinked ext/*.sh must fail closed before launching Bash.
                FileSystem.SYSTEM.createDirectories(home / "ext")
                FileSystem.SYSTEM.createSymlink(home / "ext" / "custom.sh", external / "evil.sh")
                val extScriptResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(extScriptResult.success)
                assertFalse(FileSystem.SYSTEM.exists(home / "executed.marker"))
                FileSystem.SYSTEM.delete(home / "ext" / "custom.sh")
                FileSystem.SYSTEM.write(home / "ext" / "custom.sh") { writeUtf8("# safe\n") }

                // Symlinked etc/config must fail closed before launching Bash.
                FileSystem.SYSTEM.createDirectories(home / "etc")
                FileSystem.SYSTEM.createSymlink(home / "etc" / "config", external / "config")
                val etcConfigResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(etcConfigResult.success)
                assertFalse(FileSystem.SYSTEM.exists(home / "executed.marker"))
                FileSystem.SYSTEM.delete(home / "etc" / "config")
                FileSystem.SYSTEM.write(home / "etc" / "config") { writeUtf8("sdkman_auto_answer=true\n") }

                // Regular src/*.sh, ext/*.sh, and etc/config succeed normally.
                val validResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 10.seconds)
                assertTrue(validResult.success, validResult.stderr)
                assertTrue(FileSystem.SYSTEM.exists(home / "executed.marker"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(external, mustExist = false)
            }
        }

    @Test
    fun rejectsSymlinkedLibexecEntriesAndCompletionScriptBeforeLaunchingBash() =
        runBlocking {
            val markerScript =
                """
                printf 'executed' > "${'$'}SDKMAN_DIR/executed.marker"
                sdk() {
                    printf 'SDKMAN! 5.18.2\n'
                }
                """.trimIndent()
            val home = sdkmanTestDirectory("zephyr-runner-native-symlinks-").toString().toPath()
            val external = sdkmanTestDirectory("zephyr-runner-native-ext-").toString().toPath()
            val marker = home / "executed.marker"
            val completionDirectory = home / "contrib" / "completion" / "bash"
            val completionScript = completionDirectory / "sdk"
            try {
                FileSystem.SYSTEM.createDirectories(home / "bin")
                FileSystem.SYSTEM.write(home / "bin" / "sdkman-init.sh") { writeUtf8(markerScript) }
                FileSystem.SYSTEM.write(external / "evil") { writeUtf8("echo pwned\n") }

                // A home with regular native libexec binaries and a regular completion script is accepted.
                FileSystem.SYSTEM.createDirectories(home / "libexec")
                FileSystem.SYSTEM.write(home / "libexec" / "version") { writeUtf8("#!/bin/sh\n") }
                FileSystem.SYSTEM.createDirectories(completionDirectory)
                FileSystem.SYSTEM.write(completionScript) { writeUtf8("complete -F _sdk sdk\n") }
                val validResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 10.seconds)
                assertTrue(validResult.success, validResult.stderr)
                assertTrue(FileSystem.SYSTEM.exists(marker))
                FileSystem.SYSTEM.delete(marker)

                // Any symlinked libexec entry, not only *.sh, must fail closed before launching Bash.
                FileSystem.SYSTEM.createSymlink(home / "libexec" / "default", external / "evil")
                val libexecResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(libexecResult.success)
                assertEquals(-1, libexecResult.exitCode)
                assertEquals("Unsafe SDKMAN libexec script.", libexecResult.stderr)
                assertFalse(FileSystem.SYSTEM.exists(marker))
                FileSystem.SYSTEM.delete(home / "libexec" / "default")

                // Symlinked completion script must fail closed before launching Bash.
                FileSystem.SYSTEM.delete(completionScript)
                FileSystem.SYSTEM.createSymlink(completionScript, external / "evil")
                val completionResult = ApacheCommonsSdkmanCommandRunner(home).run(SdkmanCommand.Version, 2.seconds)
                assertFalse(completionResult.success)
                assertEquals(-1, completionResult.exitCode)
                assertEquals("Unsafe SDKMAN completion script.", completionResult.stderr)
                assertFalse(FileSystem.SYSTEM.exists(marker))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(external, mustExist = false)
            }
        }

    @Test
    fun rejectsSymlinkedOrMistypedLibexecAndCompletionDirectories() {
        val home = sdkmanTestDirectory("zephyr-runner-native-dirs-")
        val external = sdkmanTestDirectory("zephyr-runner-native-dirs-ext-")
        try {
            Files.createDirectory(home.resolve("bin"))
            Files.writeString(home.resolve("bin/sdkman-init.sh"), "# init\n")
            assertNull(validateSdkmanHomeForSourcing(home), "Absent libexec and contrib are fine")

            Files.createSymbolicLink(home.resolve("libexec"), external)
            assertEquals("Unsafe SDKMAN libexec directory.", validateSdkmanHomeForSourcing(home))
            Files.delete(home.resolve("libexec"))

            Files.createDirectory(home.resolve("libexec"))
            Files.createDirectory(home.resolve("libexec/nested"))
            assertEquals("Unsafe SDKMAN libexec script.", validateSdkmanHomeForSourcing(home))
            Files.delete(home.resolve("libexec/nested"))

            Files.createDirectory(home.resolve("contrib"))
            Files.createSymbolicLink(home.resolve("contrib/completion"), external)
            assertEquals("Unsafe SDKMAN contrib/completion directory.", validateSdkmanHomeForSourcing(home))
            Files.delete(home.resolve("contrib/completion"))

            Files.writeString(home.resolve("contrib/completion"), "not a directory\n")
            assertEquals("Unsafe SDKMAN contrib/completion directory.", validateSdkmanHomeForSourcing(home))
            Files.delete(home.resolve("contrib/completion"))

            Files.createDirectories(home.resolve("contrib/completion/bash/sdk"))
            assertEquals("Unsafe SDKMAN completion script.", validateSdkmanHomeForSourcing(home))
            Files.delete(home.resolve("contrib/completion/bash/sdk"))
            assertNull(validateSdkmanHomeForSourcing(home), "Empty completion directories are fine")
        } finally {
            home.toFile().deleteRecursively()
            external.toFile().deleteRecursively()
        }
    }

    @Test
    fun runAndDiagnoseConnectivityResolveProxyEnvironmentOffCallerThread() =
        runBlocking {
            val callerThreadName = "zephyr-caller-thread-test"
            val callerDispatcher =
                Executors
                    .newSingleThreadExecutor { runnable -> Thread(runnable, callerThreadName) }
                    .asCoroutineDispatcher()
            try {
                withFakeSdkmanHome(
                    """
                    sdk() {
                        printf 'SDKMAN! 5.18.2\n'
                    }
                    curl() {
                        printf '204'
                    }
                    """,
                ) { home ->
                    val callerThread = AtomicReference<Thread>()
                    val runThread = AtomicReference<Thread>()
                    val diagnoseThread = AtomicReference<Thread>()
                    withContext(callerDispatcher) {
                        callerThread.set(Thread.currentThread())
                        assertTrue(Thread.currentThread().name.startsWith(callerThreadName))
                        val runResult =
                            ApacheCommonsSdkmanCommandRunner(
                                sdkmanHome = home,
                                proxyEnvironment = {
                                    runThread.set(Thread.currentThread())
                                    emptyMap()
                                },
                            ).run(SdkmanCommand.Version, 10.seconds)
                        assertTrue(runResult.success, runResult.stderr)

                        val diagnostic =
                            ApacheCommonsSdkmanCommandRunner(
                                sdkmanHome = home,
                                proxyEnvironment = {
                                    diagnoseThread.set(Thread.currentThread())
                                    emptyMap()
                                },
                            ).diagnoseConnectivity(10.seconds)
                        assertEquals(ConnectivityOutcome.Online, diagnostic.outcome)
                    }
                    assertTrue(runThread.get() != null && runThread.get() !== callerThread.get())
                    assertTrue(diagnoseThread.get() != null && diagnoseThread.get() !== callerThread.get())
                }
            } finally {
                callerDispatcher.close()
            }
        }

    @Test
    fun validateOptionalScriptDirectoryCatchesDirectoryIteratorException() {
        val home = sdkmanTestDirectory("zephyr-runner-dir-iter-")
        val src = Files.createDirectory(home.resolve("src"))
        try {
            val failingStream =
                object : DirectoryStream<NioPath> {
                    override fun iterator(): MutableIterator<NioPath> =
                        object : MutableIterator<NioPath> {
                            override fun hasNext(): Boolean = throw DirectoryIteratorException(IOException("simulated iteration failure"))

                            override fun next(): NioPath = throw NoSuchElementException()

                            override fun remove() = throw UnsupportedOperationException()
                        }

                    override fun close() = Unit
                }

            val violation = validateOptionalScriptDirectory(src, "src") { failingStream }

            assertEquals("Unreadable SDKMAN src directory.", violation)
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun validateSdkmanHomeForSourcingRejectsRelativePaths() =
        runBlocking {
            val relativeViolation = validateSdkmanHomeForSourcing(NioPath.of("relative/sdkman"))
            assertNotNull(relativeViolation)
            assertTrue(relativeViolation.contains("absolute", ignoreCase = true), relativeViolation)

            val dotRelativeViolation = validateSdkmanHomeForSourcing("./sdkman")
            assertNotNull(dotRelativeViolation)
            assertTrue(dotRelativeViolation.contains("absolute", ignoreCase = true), dotRelativeViolation)

            val runnerResult = ApacheCommonsSdkmanCommandRunner("relative/sdkman".toPath()).run(SdkmanCommand.Version, 2.seconds)
            assertFalse(runnerResult.success)
            assertEquals(-1, runnerResult.exitCode)
            assertTrue(runnerResult.stderr.contains("absolute", ignoreCase = true), runnerResult.stderr)
        }

    @Test
    fun suspendProxyEnvironmentHonoursCancellationBeforeLaunchingProcess() =
        runBlocking {
            withFakeSdkmanHome(
                """
                printf 'executed' > "${'$'}SDKMAN_DIR/executed.marker"
                sdk() {
                    printf 'SDKMAN! 5.18.2\n'
                }
                curl() {
                    printf '204'
                }
                """,
            ) { home ->
                val runLookupEntered = CompletableDeferred<Unit>()
                val runLookupGate = CompletableDeferred<Unit>()
                val runJob =
                    async(Dispatchers.Default) {
                        ApacheCommonsSdkmanCommandRunner(
                            sdkmanHome = home,
                            proxyEnvironment = { error("Synchronous proxyEnvironment should not be invoked") },
                            proxyEnvironmentAsync = {
                                runLookupEntered.complete(Unit)
                                runLookupGate.await()
                                emptyMap()
                            },
                        ).run(SdkmanCommand.Version, 10.seconds)
                    }
                runLookupEntered.await()
                runJob.cancelAndJoin()
                assertTrue(runJob.isCancelled)
                assertFalse(FileSystem.SYSTEM.exists(home / "executed.marker"))

                val diagnoseLookupEntered = CompletableDeferred<Unit>()
                val diagnoseLookupGate = CompletableDeferred<Unit>()
                val diagnoseJob =
                    async(Dispatchers.Default) {
                        ApacheCommonsSdkmanCommandRunner(
                            sdkmanHome = home,
                            proxyEnvironment = { error("Synchronous proxyEnvironment should not be invoked") },
                            proxyEnvironmentAsync = {
                                diagnoseLookupEntered.complete(Unit)
                                diagnoseLookupGate.await()
                                emptyMap()
                            },
                        ).diagnoseConnectivity(10.seconds)
                    }
                diagnoseLookupEntered.await()
                diagnoseJob.cancelAndJoin()
                assertTrue(diagnoseJob.isCancelled)
                assertFalse(FileSystem.SYSTEM.exists(home / "executed.marker"))
            }
        }

    @Test
    fun suspendProxyEnvironmentSuppliesProxyWithoutInvokingSyncFallback() =
        runBlocking {
            withFakeSdkmanHome(
                """
                sdk() {
                    printf '%s\n' "${'$'}HTTPS_PROXY"
                }
                """,
            ) { home ->
                val proxy = "http://proxy-user:proxy-pass@proxy.internal:8443"
                val result =
                    ApacheCommonsSdkmanCommandRunner(
                        sdkmanHome = home,
                        proxyEnvironment = { error("Synchronous proxyEnvironment should not be invoked") },
                        proxyEnvironmentAsync = { mapOf("HTTPS_PROXY" to proxy) },
                    ).run(SdkmanCommand.Version, 10.seconds)

                assertTrue(result.success, result.stderr)
                assertEquals(proxy, result.stdout.trim())
            }
        }

    private suspend fun withFakeSdkmanHome(
        script: String,
        block: suspend (Path) -> Unit,
    ) {
        val home = sdkmanTestDirectory("zephyr-runner-test-").toString().toPath()
        try {
            FileSystem.SYSTEM.createDirectories(home / "bin")
            FileSystem.SYSTEM.write(home / "bin" / "sdkman-init.sh") { writeUtf8(script.trimIndent()) }
            block(home)
        } finally {
            FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
        }
    }
}
