package com.worxbend.zephyr.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.prefs.Preferences
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

internal class JvmSdkmanHomeConfigurationService(
    private val preferences: Preferences = Preferences.userNodeForPackage(JvmSdkmanHomeConfigurationService::class.java),
    private val chooseDirectory: () -> Path? = ::chooseSdkmanDirectory,
) : SdkmanHomeConfigurationService {
    override suspend fun configuredPath(): String? =
        withContext(Dispatchers.IO) {
            configuredHome()?.toString()
        }

    override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? =
        withContext(Dispatchers.IO) {
            val selected = chooseDirectory()?.toAbsolutePath()?.normalize() ?: return@withContext null
            validateSdkmanHome(selected)?.let {
                return@withContext SdkmanHomeSelectionResult(false, message = it)
            }
            preferences.put(HOME_KEY, selected.toString())
            preferences.flush()
            SdkmanHomeSelectionResult(true, selected.toString(), "Custom SDKMAN home saved. Restart Zephyr to apply it.")
        }

    override suspend fun clear(): SdkmanHomeSelectionResult =
        withContext(Dispatchers.IO) {
            preferences.remove(HOME_KEY)
            preferences.flush()
            SdkmanHomeSelectionResult(true, message = "Custom SDKMAN home cleared. Restart Zephyr to use automatic discovery.")
        }

    internal fun resolveHome(
        environmentSdkmanDir: String? = System.getenv("SDKMAN_DIR"),
        userHome: String = System.getProperty("user.home"),
    ): Path =
        configuredHome()
            ?: environmentSdkmanDir?.takeIf(String::isNotBlank)?.let(::parsePathOrNull)
            ?: Path.of(userHome, ".sdkman")

    private fun configuredHome(): Path? =
        preferences
            .get(HOME_KEY, "")
            .takeIf(String::isNotBlank)
            ?.let(::parsePathOrNull)
            ?.toAbsolutePath()
            ?.normalize()

    private companion object {
        const val HOME_KEY = "custom-sdkman-home"
    }
}

private fun parsePathOrNull(raw: String): Path? =
    try {
        Path.of(raw)
    } catch (_: InvalidPathException) {
        null
    }

internal fun validateSdkmanHome(path: Path): String? {
    val bin = path.resolve("bin")
    val initScript = bin.resolve("sdkman-init.sh")
    val candidates = path.resolve("candidates")
    return when {
        !Files.isDirectory(path) -> {
            "The selected path is not a directory."
        }

        Files.isSymbolicLink(bin) -> {
            "The selected SDKMAN bin directory must not be a symbolic link."
        }

        !Files.isDirectory(bin, LinkOption.NOFOLLOW_LINKS) -> {
            "The selected directory does not contain bin/sdkman-init.sh."
        }

        Files.isSymbolicLink(initScript) -> {
            "The selected bin/sdkman-init.sh must not be a symbolic link."
        }

        !Files.isRegularFile(initScript, LinkOption.NOFOLLOW_LINKS) -> {
            "The selected directory does not contain bin/sdkman-init.sh."
        }

        Files.isSymbolicLink(candidates) -> {
            "The selected SDKMAN candidates directory must not be a symbolic link."
        }

        !Files.isDirectory(candidates, LinkOption.NOFOLLOW_LINKS) -> {
            "The selected directory does not contain a candidates directory."
        }

        else -> {
            null
        }
    }
}

private fun chooseSdkmanDirectory(): Path? =
    sdkmanHomeOnEdt {
        val chooser =
            JFileChooser().apply {
                dialogTitle = "Choose SDKMAN home"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
    }

private fun <T> sdkmanHomeOnEdt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return block()
    val result = AtomicReference<T>()
    SwingUtilities.invokeAndWait { result.set(block()) }
    return result.get()
}

actual fun createSdkmanHomeConfigurationService(): SdkmanHomeConfigurationService = JvmSdkmanHomeConfigurationService()
