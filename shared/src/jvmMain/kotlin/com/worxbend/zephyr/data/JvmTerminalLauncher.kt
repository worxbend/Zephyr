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
    private val sdkmanHomeValidator: (String) -> String? = DEFAULT_SDKMAN_HOME_VALIDATOR,
    private val targetValidator: (String, InstallTarget) -> String? =
        if (sdkmanHomeValidator === DEFAULT_SDKMAN_HOME_VALIDATOR) {
            ::validateTerminalTarget
        } else {
            { _, _ -> null }
        },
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
        targetValidator(normalizedSdkmanHome, InstallTarget(candidate, version))?.let { violation ->
            ZephyrLogger.warn("Refusing to launch activated terminal for unsafe SDKMAN target.")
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
            process.environment()["ZEPHYR_SDKMAN_DIR"] = normalizedSdkmanHome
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
        for (target in targets) {
            targetValidator(normalizedSdkmanHome, target)?.let { violation ->
                ZephyrLogger.warn("Refusing to launch project terminal for unsafe SDKMAN target.")
                return TerminalLaunchResult(false, violation)
            }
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
            process.environment()["ZEPHYR_SDKMAN_DIR"] = normalizedSdkmanHome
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
    """export SDKMAN_DIR="${'$'}ZEPHYR_SDKMAN_DIR"
[ -n "${'$'}SDKMAN_DIR" ] && [ ! -L "${'$'}SDKMAN_DIR" ] && [ -d "${'$'}SDKMAN_DIR" ] || exit 1
export SDKMAN_CANDIDATES_DIR="${'$'}SDKMAN_DIR/candidates"
candidate="${'$'}ZEPHYR_SDKMAN_CANDIDATE"
version="${'$'}ZEPHYR_SDKMAN_VERSION"
case "${'$'}candidate" in
  ""|*[!a-z0-9-]*) exit 1 ;;
esac
case "${'$'}version" in
  ""|.|..|*/*|*..*|*[!A-Za-z0-9._+-]*|current) exit 1 ;;
esac
candidate_dir="${'$'}SDKMAN_CANDIDATES_DIR/${'$'}candidate/${'$'}version"
[ ! -L "${'$'}SDKMAN_CANDIDATES_DIR" ] && [ ! -L "${'$'}SDKMAN_CANDIDATES_DIR/${'$'}candidate" ] && [ ! -L "${'$'}candidate_dir" ] && [ -d "${'$'}candidate_dir" ] || exit 1
[ ! -L "${'$'}candidate_dir/bin" ] || exit 1
upper_candidate="${'$'}(LC_ALL=C; upper="${'$'}{candidate//-/_}"; printf '%s' "${'$'}{upper^^}")"
case "${'$'}upper_candidate" in
  ""|[0-9]*|*[!A-Z0-9_]*) ;;
  *) export "${'$'}{upper_candidate}_HOME=${'$'}candidate_dir" ;;
esac
if [ ! -L "${'$'}candidate_dir/bin" ] && [ -d "${'$'}candidate_dir/bin" ]; then
  PATH="${'$'}candidate_dir/bin${'$'}{PATH:+:${'$'}PATH}"
else
  PATH="${'$'}candidate_dir${'$'}{PATH:+:${'$'}PATH}"
fi
export PATH
unset ZEPHYR_SDKMAN_DIR ZEPHYR_SDKMAN_CANDIDATE ZEPHYR_SDKMAN_VERSION
exec "${'$'}{SHELL:-/bin/bash}" -i"""

private const val WORKSPACE_ACTIVATION_SCRIPT =
    """export SDKMAN_DIR="${'$'}ZEPHYR_SDKMAN_DIR"
[ -n "${'$'}SDKMAN_DIR" ] && [ ! -L "${'$'}SDKMAN_DIR" ] && [ -d "${'$'}SDKMAN_DIR" ] || exit 1
export SDKMAN_CANDIDATES_DIR="${'$'}SDKMAN_DIR/candidates"
[ ! -L "${'$'}SDKMAN_CANDIDATES_DIR" ] || exit 1
case "${'$'}ZEPHYR_SDKMAN_TARGET_COUNT" in
  ""|*[!0123456789]*) exit 1 ;;
esac
[ "${'$'}ZEPHYR_SDKMAN_TARGET_COUNT" -gt 0 ] || exit 1
i=0
while [ "${'$'}i" -lt "${'$'}ZEPHYR_SDKMAN_TARGET_COUNT" ]; do
  candidate_var="ZEPHYR_SDKMAN_CANDIDATE_${'$'}i"
  version_var="ZEPHYR_SDKMAN_VERSION_${'$'}i"
  candidate="${'$'}{!candidate_var}"
  version="${'$'}{!version_var}"
  unset "${'$'}candidate_var" "${'$'}version_var"
  case "${'$'}candidate" in
    ""|*[!a-z0-9-]*) exit 1 ;;
  esac
  case "${'$'}version" in
    ""|.|..|*/*|*..*|*[!A-Za-z0-9._+-]*|current) exit 1 ;;
  esac
  candidate_dir="${'$'}SDKMAN_CANDIDATES_DIR/${'$'}candidate/${'$'}version"
  [ ! -L "${'$'}SDKMAN_CANDIDATES_DIR/${'$'}candidate" ] && [ ! -L "${'$'}candidate_dir" ] && [ -d "${'$'}candidate_dir" ] || exit 1
  [ ! -L "${'$'}candidate_dir/bin" ] || exit 1
  upper_candidate="${'$'}(LC_ALL=C; upper="${'$'}{candidate//-/_}"; printf '%s' "${'$'}{upper^^}")"
  case "${'$'}upper_candidate" in
    ""|[0-9]*|*[!A-Z0-9_]*) ;;
    *) export "${'$'}{upper_candidate}_HOME=${'$'}candidate_dir" ;;
  esac
  if [ ! -L "${'$'}candidate_dir/bin" ] && [ -d "${'$'}candidate_dir/bin" ]; then
    PATH="${'$'}candidate_dir/bin${'$'}{PATH:+:${'$'}PATH}"
  else
    PATH="${'$'}candidate_dir${'$'}{PATH:+:${'$'}PATH}"
  fi
  i=${'$'}((i + 1))
done
export PATH
unset ZEPHYR_SDKMAN_DIR ZEPHYR_SDKMAN_TARGET_COUNT
exec "${'$'}{SHELL:-/bin/bash}" -i"""

private val DEFAULT_SDKMAN_HOME_VALIDATOR: (String) -> String? = ::validateNativeSdkmanHome

private fun validateTerminalTarget(
    sdkmanHome: String,
    target: InstallTarget,
): String? =
    try {
        val candidatesDir = Path.of(sdkmanHome).normalize().resolve("candidates")
        if (Files.isSymbolicLink(candidatesDir) || !Files.isDirectory(candidatesDir, LinkOption.NOFOLLOW_LINKS)) {
            return "The SDKMAN candidates directory is missing or unsafe."
        }
        val realCandidatesDir = candidatesDir.toRealPath()

        val candidateDir = candidatesDir.resolve(target.candidate)
        if (Files.isSymbolicLink(candidateDir) || !Files.isDirectory(candidateDir, LinkOption.NOFOLLOW_LINKS)) {
            return "The ${target.candidate} candidate directory is missing or unsafe."
        }
        val realCandidateDir = candidateDir.toRealPath()
        if (realCandidateDir == realCandidatesDir || !realCandidateDir.startsWith(realCandidatesDir)) {
            return "The ${target.candidate} candidate directory resolves outside the SDKMAN candidates directory."
        }

        val versionDir = candidateDir.resolve(target.version)
        if (Files.isSymbolicLink(versionDir) || !Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS)) {
            return "The ${target.candidate} ${target.version} installation directory is missing or unsafe."
        }
        val realVersionDir = versionDir.toRealPath()
        if (
            realVersionDir == realCandidatesDir ||
            realVersionDir == realCandidateDir ||
            !realVersionDir.startsWith(realCandidateDir) ||
            !realVersionDir.startsWith(realCandidatesDir)
        ) {
            return "The ${target.candidate} ${target.version} installation directory resolves outside the SDKMAN candidates directory."
        }

        val binDir = versionDir.resolve("bin")
        if (Files.isSymbolicLink(binDir)) {
            return "The ${target.candidate} ${target.version} bin directory must not be a symbolic link."
        }
        if (Files.isDirectory(binDir, LinkOption.NOFOLLOW_LINKS)) {
            val realBinDir = binDir.toRealPath()
            if (realBinDir == realVersionDir || !realBinDir.startsWith(realVersionDir)) {
                return "The ${target.candidate} ${target.version} bin directory resolves outside the installation directory."
            }
        }
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ZephyrLogger.warn("Rejected unsafe terminal activation target (${failure::class.simpleName}).")
        "Unable to validate the ${target.candidate} ${target.version} installation directory."
    }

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
