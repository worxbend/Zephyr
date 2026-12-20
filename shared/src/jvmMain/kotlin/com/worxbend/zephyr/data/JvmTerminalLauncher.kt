package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.logging.currentLogRedactor
import com.worxbend.zephyr.sdkman.validateNativeSdkmanHome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

internal class JvmTerminalLauncher(
    private val terminalCandidates: List<File> = DEFAULT_TERMINALS.map(::File),
    private val bash: File = File("/usr/bin/bash"),
    private val processStarter: (ProcessBuilder) -> Unit = { it.start() },
    private val sdkmanHomeValidator: (String) -> String? = ::validateNativeSdkmanHome,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TerminalLauncher {
    override suspend fun launchAsync(
        sdkmanHome: String,
        candidate: String,
        version: String,
    ): TerminalLaunchResult = withContext(ioDispatcher) { launch(sdkmanHome, candidate, version) }

    override suspend fun launchWorkspaceAsync(
        sdkmanHome: String,
        workingDirectory: String,
        targets: List<InstallTarget>,
    ): TerminalLaunchResult = withContext(ioDispatcher) { launchWorkspace(sdkmanHome, workingDirectory, targets) }

    override fun launch(
        sdkmanHome: String,
        candidate: String,
        version: String,
    ): TerminalLaunchResult {
        if (sdkmanHome.isBlank() || candidate.isBlank() || version.isBlank()) {
            return TerminalLaunchResult(false, "SDKMAN home, candidate, and version are required.")
        }
        if (listOf(sdkmanHome, candidate, version).any(String::containsControlCharacters)) {
            return TerminalLaunchResult(false, "Terminal activation values contain unsupported control characters.")
        }
        if (!isValidSdkmanCandidateName(candidate) || !isValidSdkmanVersion(version)) {
            return TerminalLaunchResult(false, "Candidate or version is not a valid SDKMAN identifier.")
        }
        val normalizedSdkmanHome =
            normalizeAbsoluteSdkmanHome(sdkmanHome)
                ?: return TerminalLaunchResult(false, "SDKMAN home directory must be an absolute path.")
        sdkmanHomeValidator(normalizedSdkmanHome)?.let { violation ->
            ZephyrLogger.warn("Refusing to launch activated terminal for unsafe SDKMAN installation.")
            return TerminalLaunchResult(false, violation)
        }
        if (!bash.canExecute()) {
            return TerminalLaunchResult(false, "Bash is unavailable.")
        }
        val terminal =
            terminalCandidates.firstOrNull(File::canExecute)
                ?: return TerminalLaunchResult(false, "No supported terminal emulator was found.")
        return try {
            val process = ProcessBuilder(terminalCommand(terminal, bash))
            process.environment()["SDKMAN_DIR"] = normalizedSdkmanHome
            process.environment()["ZEPHYR_SDKMAN_CANDIDATE"] = candidate
            process.environment()["ZEPHYR_SDKMAN_VERSION"] = version
            processStarter(process.detachedStdio())
            TerminalLaunchResult(true, "Opened an activated terminal.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            terminalLaunchFailure("activated", "Unable to open a terminal.", failure)
        }
    }

    override fun launchWorkspace(
        sdkmanHome: String,
        workingDirectory: String,
        targets: List<InstallTarget>,
    ): TerminalLaunchResult {
        if (sdkmanHome.isBlank() || workingDirectory.isBlank() || targets.isEmpty()) {
            return TerminalLaunchResult(false, "SDKMAN home, project directory, and toolchain targets are required.")
        }
        if (
            sdkmanHome.containsControlCharacters() ||
            workingDirectory.containsControlCharacters() ||
            targets.any {
                !isValidSdkmanCandidateName(it.candidate) ||
                    !isValidSdkmanVersion(it.version)
            }
        ) {
            return TerminalLaunchResult(false, "Project terminal values are not valid SDKMAN identifiers or paths.")
        }
        val normalizedSdkmanHome =
            normalizeAbsoluteSdkmanHome(sdkmanHome)
                ?: return TerminalLaunchResult(false, "SDKMAN home directory must be an absolute path.")
        sdkmanHomeValidator(normalizedSdkmanHome)?.let { violation ->
            ZephyrLogger.warn("Refusing to launch project terminal for unsafe SDKMAN installation.")
            return TerminalLaunchResult(false, violation)
        }
        val directory =
            safeWorkingDirectory(workingDirectory)
                ?: return TerminalLaunchResult(false, "The project directory is missing, unsafe, or contains a symbolic link.")
        if (!bash.canExecute()) {
            return TerminalLaunchResult(false, "Bash is unavailable.")
        }
        val terminal =
            terminalCandidates.firstOrNull(File::canExecute)
                ?: return TerminalLaunchResult(false, "No supported terminal emulator was found.")
        return try {
            val process = ProcessBuilder(workspaceTerminalCommand(terminal, bash))
            process.directory(directory)
            process.environment()["SDKMAN_DIR"] = normalizedSdkmanHome
            process.environment()["ZEPHYR_SDKMAN_TARGET_COUNT"] = targets.size.toString()
            targets.forEachIndexed { index, target ->
                process.environment()["ZEPHYR_SDKMAN_CANDIDATE_$index"] = target.candidate
                process.environment()["ZEPHYR_SDKMAN_VERSION_$index"] = target.version
            }
            processStarter(process.detachedStdio())
            TerminalLaunchResult(true, "Opened a project-scoped toolchain terminal.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            terminalLaunchFailure("project", "Unable to open a project terminal.", failure)
        }
    }

    private fun terminalLaunchFailure(
        kind: String,
        fallbackMessage: String,
        failure: Exception,
    ): TerminalLaunchResult {
        ZephyrLogger.warn("Unable to open $kind terminal.", failure)
        val redactedMessage =
            failure.message
                ?.takeIf(String::isNotBlank)
                ?.let { currentLogRedactor().redact(it) }
        return TerminalLaunchResult(false, redactedMessage ?: fallbackMessage)
    }
}

internal fun terminalCommand(
    terminal: File,
    bash: File,
): List<String> =
    listOf(terminal.absolutePath) +
        terminalCommandSeparator(terminal) +
        listOf(bash.absolutePath, "-lc", ACTIVATION_SCRIPT)

internal fun workspaceTerminalCommand(
    terminal: File,
    bash: File,
): List<String> =
    listOf(terminal.absolutePath) +
        terminalCommandSeparator(terminal) +
        listOf(bash.absolutePath, "-lc", WORKSPACE_ACTIVATION_SCRIPT)

/** Nothing reads a terminal emulator's pipes, so a chatty one would block once a pipe buffer filled. */
private fun ProcessBuilder.detachedStdio(): ProcessBuilder =
    redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)

private const val NULL_DEVICE = "/dev/null"

private fun terminalCommandSeparator(terminal: File): List<String> =
    when (terminal.name) {
        "xdg-terminal-exec", "gnome-terminal", "ptyxis" -> listOf("--")
        "kitty" -> emptyList()
        else -> listOf("-e")
    }

private const val ACTIVATION_SCRIPT =
    """export SDKMAN_CANDIDATES_DIR="${'$'}SDKMAN_DIR/candidates"
candidate_dir="${'$'}SDKMAN_CANDIDATES_DIR/${'$'}ZEPHYR_SDKMAN_CANDIDATE/${'$'}ZEPHYR_SDKMAN_VERSION"
[ -d "${'$'}candidate_dir" ] || exit 1
upper_candidate="${'$'}(printf '%s' "${'$'}ZEPHYR_SDKMAN_CANDIDATE" | tr '[:lower:]-' '[:upper:]_')"
export "${'$'}{upper_candidate}_HOME=${'$'}candidate_dir"
if [ -d "${'$'}candidate_dir/bin" ]; then
  PATH="${'$'}candidate_dir/bin:${'$'}PATH"
else
  PATH="${'$'}candidate_dir:${'$'}PATH"
fi
export PATH
exec "${'$'}{SHELL:-/bin/bash}" -i"""

private const val WORKSPACE_ACTIVATION_SCRIPT =
    """export SDKMAN_CANDIDATES_DIR="${'$'}SDKMAN_DIR/candidates"
i=0
while [ "${'$'}i" -lt "${'$'}ZEPHYR_SDKMAN_TARGET_COUNT" ]; do
  candidate_var="ZEPHYR_SDKMAN_CANDIDATE_${'$'}i"
  version_var="ZEPHYR_SDKMAN_VERSION_${'$'}i"
  candidate="${'$'}{!candidate_var}"
  version="${'$'}{!version_var}"
  candidate_dir="${'$'}SDKMAN_CANDIDATES_DIR/${'$'}candidate/${'$'}version"
  [ -d "${'$'}candidate_dir" ] || exit 1
  upper_candidate="${'$'}(printf '%s' "${'$'}candidate" | tr '[:lower:]-' '[:upper:]_')"
  export "${'$'}{upper_candidate}_HOME=${'$'}candidate_dir"
  if [ -d "${'$'}candidate_dir/bin" ]; then
    PATH="${'$'}candidate_dir/bin:${'$'}PATH"
  else
    PATH="${'$'}candidate_dir:${'$'}PATH"
  fi
  i=${'$'}((i + 1))
done
export PATH
exec "${'$'}{SHELL:-/bin/bash}" -i"""

private fun normalizeAbsoluteSdkmanHome(value: String): String? =
    try {
        val path = Path.of(value)
        if (!path.isAbsolute) null else path.normalize().toString()
    } catch (_: InvalidPathException) {
        null
    }

private fun safeWorkingDirectory(value: String): File? =
    try {
        val raw = Path.of(value)
        require(raw.isAbsolute) { "Project working directory must be an absolute path." }
        val path = raw.normalize()
        var current = requireNotNull(path.root)
        path.forEach { segment ->
            current = current.resolve(segment)
            require(!Files.isSymbolicLink(current))
        }
        require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
        path.toRealPath(LinkOption.NOFOLLOW_LINKS).toFile()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ZephyrLogger.warn("Rejected unsafe project terminal working directory (${failure::class.simpleName}).")
        null
    }

private val DEFAULT_TERMINALS =
    listOf(
        "/usr/bin/xdg-terminal-exec",
        "/usr/bin/ptyxis",
        "/usr/bin/gnome-terminal",
        "/usr/bin/konsole",
        "/usr/bin/alacritty",
        "/usr/bin/kitty",
        "/usr/bin/x-terminal-emulator",
        "/usr/bin/xterm",
    )

actual fun createTerminalLauncher(): TerminalLauncher = JvmTerminalLauncher()
