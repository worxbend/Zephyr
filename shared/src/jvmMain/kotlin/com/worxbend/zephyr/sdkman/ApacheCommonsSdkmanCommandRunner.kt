package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.boundedConnectivityLatencyMillis
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Duration
import java.nio.file.Path as NioPath

class ApacheCommonsSdkmanCommandRunner(
    private val sdkmanHome: Path,
    private val proxyEnvironment: () -> Map<String, String> = ::emptyMap,
    private val proxyEnvironmentAsync: (suspend () -> Map<String, String>)? = null,
) : SdkmanCommandRunner {
    constructor(
        sdkmanHome: Path,
        proxyEnvironment: () -> Map<String, String>,
    ) : this(
        sdkmanHome = sdkmanHome,
        proxyEnvironment = proxyEnvironment,
        proxyEnvironmentAsync = null,
    )

    override suspend fun run(
        command: SdkmanCommand,
        timeout: Duration,
    ): SdkmanCommandResult =
        withContext(Dispatchers.IO) {
            executeOnIo(command, timeout, sanitizedEnvironmentAsync())
        }

    override suspend fun diagnoseConnectivity(timeout: Duration): ConnectivityDiagnostic =
        withContext(Dispatchers.IO) {
            val environment = sanitizedEnvironmentAsync()
            val route =
                if (!environment[CANONICAL_HTTPS_PROXY].isNullOrBlank()) {
                    ConnectivityRouteKind.Proxy
                } else {
                    ConnectivityRouteKind.Direct
                }
            val startedAtNanos = System.nanoTime()
            val result = executeOnIo(SdkmanCommand.ConnectivityProbe(route), timeout, environment)
            val latencyMillis = boundedConnectivityLatencyMillis((System.nanoTime() - startedAtNanos) / NANOS_PER_MILLISECOND)
            ConnectivityDiagnostic(
                route = route,
                checkedAtEpochMillis = System.currentTimeMillis(),
                latencyMillis = latencyMillis,
                outcome = classifyConnectivity(result),
            )
        }

    private suspend fun executeOnIo(
        command: SdkmanCommand,
        timeout: Duration,
        environment: Map<String, String>,
    ): SdkmanCommandResult {
        validateSdkmanBeforeSourcing()?.let { violation ->
            ZephyrLogger.warn("Refusing to source unsafe SDKMAN installation before launching Bash.")
            return SdkmanCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = violation,
            )
        }
        val result =
            SdkmanProcessSession()
                .execute(
                    listOf(BASH_PATH, "--noprofile", "--norc", "-c", shellCommand(command)),
                    environment,
                    timeout,
                ).let { it.copy(stdout = it.stdout.stripAnsi(), stderr = it.stderr.stripAnsi()) }
        if (result.timedOut) {
            ZephyrLogger.warn("SDKMAN command timed out: $command")
        } else if (!result.success) {
            // Output can contain private paths or proxy details. Log status only.
            ZephyrLogger.warn("SDKMAN command exited with ${result.exitCode}.")
        }
        return result
    }

    private fun validateSdkmanBeforeSourcing(): String? = validateSdkmanHomeForSourcing(sdkmanHome.toString())

    private suspend fun sanitizedEnvironmentAsync(baseEnvironment: Map<String, String> = System.getenv()): Map<String, String> =
        buildSanitizedEnvironment(
            baseEnvironment = baseEnvironment,
            resolvedProxyEnvironment = proxyEnvironmentAsync?.invoke() ?: proxyEnvironment(),
        )

    internal fun sanitizedEnvironment(baseEnvironment: Map<String, String> = System.getenv()): Map<String, String> =
        buildSanitizedEnvironment(
            baseEnvironment = baseEnvironment,
            resolvedProxyEnvironment = proxyEnvironment(),
        )

    private fun buildSanitizedEnvironment(
        baseEnvironment: Map<String, String>,
        resolvedProxyEnvironment: Map<String, String>,
    ): Map<String, String> {
        val environment = baseEnvironment.toMutableMap()
        ALL_PROXY_ENVIRONMENT_KEYS.forEach(environment::remove)
        STRIPPED_SHELL_ENVIRONMENT_KEYS.forEach(environment::remove)
        environment.keys.removeIf { it.startsWith(BASH_FUNCTION_ENV_PREFIX) }
        resolvedProxyEnvironment
            .filterKeys { it in PROXY_ENVIRONMENT_KEYS }
            .filterValues { it.isNotBlank() }
            .forEach(environment::put)
        preferredProxy(environment)?.let { proxy ->
            environment[CANONICAL_HTTPS_PROXY] = proxy
            environment[CANONICAL_HTTPS_PROXY_LOWERCASE] = proxy
        }
        environment["SDKMAN_DIR"] = sdkmanHome.toString()
        // SDKMAN's human-readable output is parsed below. Keep its structure stable
        // regardless of the desktop session locale.
        environment["LC_ALL"] = "C"
        environment["LANG"] = "C"
        if (environment["TERM"].isNullOrBlank() || environment["TERM"] == "unknown") {
            environment["TERM"] = "xterm-256color"
        }
        environment.putIfAbsent("COLUMNS", "120")
        environment.putIfAbsent("LINES", "40")
        return environment
    }

    private fun shellCommand(command: SdkmanCommand): String {
        val sdkmanInit = sdkmanHome / "bin" / "sdkman-init.sh"
        val invocation =
            if (command is SdkmanCommand.ConnectivityProbe) {
                command.arguments()
            } else {
                "sdk ${command.arguments()}"
            }
        return "source ${sdkmanInit.toString().shellQuote()} && $invocation"
    }

    private fun SdkmanCommand.arguments(): String =
        when (this) {
            SdkmanCommand.Version -> {
                "version"
            }

            SdkmanCommand.ListCandidates -> {
                "list"
            }

            SdkmanCommand.UpdateCandidateMetadata -> {
                "update"
            }

            SdkmanCommand.SelfUpdate -> {
                "selfupdate"
            }

            is SdkmanCommand.ListVersions -> {
                "list ${candidate.shellQuote()}"
            }

            is SdkmanCommand.Install -> {
                "install ${candidate.shellQuote()} ${version.shellQuote()}"
            }

            is SdkmanCommand.Uninstall -> {
                "uninstall ${candidate.shellQuote()} ${version.shellQuote()}"
            }

            is SdkmanCommand.SetDefault -> {
                "default ${candidate.shellQuote()} ${version.shellQuote()}"
            }

            is SdkmanCommand.ConnectivityProbe -> {
                when (route) {
                    ConnectivityRouteKind.Direct -> {
                        "curl --disable --silent --show-error --output /dev/null --write-out '%{http_code}' --proxy '' --noproxy '*' ${SDKMAN_HEALTH_URL.shellQuote()}"
                    }

                    ConnectivityRouteKind.Proxy -> {
                        "curl --disable --silent --show-error --output /dev/null --write-out '%{http_code}' --noproxy '' ${SDKMAN_HEALTH_URL.shellQuote()}"
                    }
                }
            }
        }
}

private fun preferredProxy(environment: Map<String, String>): String? =
    PROXY_SELECTION_ORDER.firstNotNullOfOrNull { key ->
        environment[key]?.takeIf(String::isNotBlank)
    }

internal fun validateSdkmanHomeForSourcing(sdkmanHome: String): String? {
    val homePath =
        try {
            NioPath.of(sdkmanHome)
        } catch (_: InvalidPathException) {
            return "Invalid SDKMAN home directory."
        }
    return validateSdkmanHomeForSourcing(homePath)
}

internal fun validateSdkmanHomeForSourcing(homePath: NioPath): String? {
    if (!homePath.isAbsolute) {
        return "SDKMAN home directory must be an absolute path."
    }
    val binPath = homePath.resolve("bin")
    val binAttributes =
        readNoFollowAttributes(binPath)
            ?: return "Missing or unreadable SDKMAN bin directory."
    if (binAttributes.isSymbolicLink || !binAttributes.isDirectory) {
        return "Unsafe SDKMAN bin directory."
    }
    val initPath = binPath.resolve("sdkman-init.sh")
    val initAttributes =
        readNoFollowAttributes(initPath)
            ?: return "Missing or unreadable SDKMAN init script."
    if (initAttributes.isSymbolicLink || !initAttributes.isRegularFile) {
        return "Unsafe SDKMAN init script."
    }
    validateOptionalScriptDirectory(homePath.resolve("src"), "src")?.let { return it }
    validateOptionalScriptDirectory(homePath.resolve("ext"), "ext")?.let { return it }
    // Native SDKMAN commands run every libexec entry directly.
    validateOptionalScriptDirectory(homePath.resolve("libexec"), "libexec", entryFilter = { true })?.let { return it }
    validateOptionalEtcConfig(homePath.resolve("etc"))?.let { return it }
    validateOptionalCompletionScript(homePath.resolve("contrib"))?.let { return it }
    return null
}

internal fun validateOptionalScriptDirectory(
    directory: NioPath,
    label: String,
    entryFilter: (String) -> Boolean = { it.endsWith(".sh") },
    directoryStreamOpener: (NioPath) -> DirectoryStream<NioPath> = Files::newDirectoryStream,
): String? {
    val attributes =
        try {
            Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IOException) {
            return "Unreadable SDKMAN $label directory."
        } catch (_: SecurityException) {
            return "Unreadable SDKMAN $label directory."
        }
    if (attributes.isSymbolicLink || !attributes.isDirectory) {
        return "Unsafe SDKMAN $label directory."
    }
    return try {
        directoryStreamOpener(directory).use { entries ->
            for (entry in entries) {
                val name = entry.fileName?.toString() ?: continue
                if (!entryFilter(name)) continue
                val entryAttributes =
                    readNoFollowAttributes(entry)
                        ?: return "Unreadable SDKMAN $label script."
                if (entryAttributes.isSymbolicLink || !entryAttributes.isRegularFile) {
                    return "Unsafe SDKMAN $label script."
                }
            }
            null
        }
    } catch (_: DirectoryIteratorException) {
        "Unreadable SDKMAN $label directory."
    } catch (_: IOException) {
        "Unreadable SDKMAN $label directory."
    } catch (_: SecurityException) {
        "Unreadable SDKMAN $label directory."
    }
}

private fun validateOptionalEtcConfig(etcDirectory: NioPath): String? =
    validateOptionalEntry(etcDirectory, "etc directory", directory = true)
        ?: validateOptionalEntry(etcDirectory.resolve("config"), "etc/config file", directory = false)

/** sdkman-init.sh sources contrib/completion/bash/sdk when auto-completion is enabled. */
private fun validateOptionalCompletionScript(contribDirectory: NioPath): String? {
    val completionDirectory = contribDirectory.resolve("completion")
    val bashCompletionDirectory = completionDirectory.resolve("bash")
    return validateOptionalEntry(contribDirectory, "contrib directory", directory = true)
        ?: validateOptionalEntry(completionDirectory, "contrib/completion directory", directory = true)
        ?: validateOptionalEntry(bashCompletionDirectory, "contrib/completion/bash directory", directory = true)
        ?: validateOptionalEntry(bashCompletionDirectory.resolve("sdk"), "completion script", directory = false)
}

/** An absent [path] is fine; a present one must be a non-symlink directory or regular file. */
private fun validateOptionalEntry(
    path: NioPath,
    label: String,
    directory: Boolean,
): String? {
    val attributes =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IOException) {
            return "Unreadable SDKMAN $label."
        } catch (_: SecurityException) {
            return "Unreadable SDKMAN $label."
        }
    val expectedType = if (directory) attributes.isDirectory else attributes.isRegularFile
    return if (attributes.isSymbolicLink || !expectedType) "Unsafe SDKMAN $label." else null
}

private fun readNoFollowAttributes(path: NioPath): BasicFileAttributes? =
    try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

internal fun classifyConnectivity(result: SdkmanCommandResult): ConnectivityOutcome {
    val httpCode =
        TRAILING_HTTP_STATUS_PATTERN
            .find(result.stdout.trim())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    val normalized = result.output.lowercase()
    return when {
        result.timedOut -> ConnectivityOutcome.Timeout

        httpCode == 407 ||
            "proxy authentication required" in normalized ||
            "proxy auth" in normalized -> ConnectivityOutcome.ProxyAuthentication

        result.exitCode in TLS_CURL_EXIT_CODES ||
            listOf("certificate", "ssl", "tls").any { it in normalized } -> ConnectivityOutcome.Tls

        result.exitCode == CURL_TIMEOUT_EXIT_CODE ||
            "timed out" in normalized ||
            "timeout" in normalized -> ConnectivityOutcome.Timeout

        result.success && httpCode != null && httpCode in 200..399 -> ConnectivityOutcome.Online

        httpCode != null && httpCode in 400..599 -> ConnectivityOutcome.Service

        result.exitCode in SERVICE_CURL_EXIT_CODES -> ConnectivityOutcome.Service

        else -> ConnectivityOutcome.Indeterminate
    }
}

private const val BASH_PATH = "/bin/bash"
private const val SDKMAN_HEALTH_URL = "https://api.sdkman.io/2/healthcheck"
private const val NANOS_PER_MILLISECOND = 1_000_000L
private const val CURL_TIMEOUT_EXIT_CODE = 28
private val TRAILING_HTTP_STATUS_PATTERN = Regex("""(?:^|\s)(\d{3})$""")
private val TLS_CURL_EXIT_CODES = setOf(35, 51, 53, 54, 58, 59, 60, 64, 66, 77, 80, 82, 83, 90, 91)
private val SERVICE_CURL_EXIT_CODES = setOf(5, 6, 7, 22, 52, 55, 56)
private val PROXY_ENVIRONMENT_KEYS = setOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy")
private val PROXY_SELECTION_ORDER = listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
private const val CANONICAL_HTTPS_PROXY = "HTTPS_PROXY"
private const val CANONICAL_HTTPS_PROXY_LOWERCASE = "https_proxy"
private val ALL_PROXY_ENVIRONMENT_KEYS =
    PROXY_ENVIRONMENT_KEYS + setOf("ALL_PROXY", "all_proxy", "NO_PROXY", "no_proxy")
private val STRIPPED_SHELL_ENVIRONMENT_KEYS =
    setOf(
        "BASH_ENV",
        "ENV",
        "SHELLOPTS",
        "BASHOPTS",
        "BASH_XTRACEFD",
        "PS4",
        "CDPATH",
        "GLOBIGNORE",
    )
private const val BASH_FUNCTION_ENV_PREFIX = "BASH_FUNC_"

fun String.stripAnsi(): String =
    replace(ANSI_OSC_SEQUENCE, "")
        .replace(ANSI_CSI_SEQUENCE, "")

private fun String.shellQuote(): String = "'" + replace("'", "'\"'\"'") + "'"

private val ANSI_CSI_SEQUENCE = Regex("\u001B\\[[;?0-9]*[ -/]*[@-~]")
private val ANSI_OSC_SEQUENCE = Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)")
