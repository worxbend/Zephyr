package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.invalidateLogRedactor
import com.worxbend.zephyr.sdkman.validateSdkmanHomeForSourcing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.prefs.Preferences
import javax.swing.JFileChooser

fun interface SdkmanHomePathResolver {
    fun resolveHome(): Path
}

internal class JvmSdkmanHomeConfigurationService(
    private val preferences: Preferences = Preferences.userNodeForPackage(JvmSdkmanHomeConfigurationService::class.java),
    private val chooseDirectory: () -> Path? = ::chooseSdkmanDirectory,
) : SdkmanHomeConfigurationService,
    SdkmanHomePathResolver {
    override suspend fun configuredPath(): String? =
        withContext(Dispatchers.IO) {
            configuredHome()?.toString()
        }

    override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? =
        withContext(Dispatchers.IO) {
            val selected = chooseDirectory()?.toAbsolutePath()?.normalize()
            currentCoroutineContext().ensureActive()
            if (selected == null) return@withContext null
            validateSdkmanHome(selected)?.let {
                return@withContext SdkmanHomeSelectionResult(false, message = it)
            }
            val previous = preferences.get(HOME_KEY, null)
            preferences.put(HOME_KEY, selected.toString())
            try {
                preferences.flush()
            } catch (primaryFailure: Throwable) {
                preferences.restoreKeyAfterFailure(HOME_KEY, previous, primaryFailure)
                throw primaryFailure
            }
            invalidateLogRedactor()
            SdkmanHomeSelectionResult(true, selected.toString(), "Custom SDKMAN home saved. Restart Zephyr to apply it.")
        }

    override suspend fun clear(): SdkmanHomeSelectionResult =
        withContext(Dispatchers.IO) {
            val previous = preferences.get(HOME_KEY, null)
            preferences.remove(HOME_KEY)
            try {
                preferences.flush()
            } catch (primaryFailure: Throwable) {
                preferences.restoreKeyAfterFailure(HOME_KEY, previous, primaryFailure)
                throw primaryFailure
            }
            invalidateLogRedactor()
            SdkmanHomeSelectionResult(true, message = "Custom SDKMAN home cleared. Restart Zephyr to use automatic discovery.")
        }

    override fun resolveHome(): Path =
        resolveHome(
            environmentSdkmanDir = System.getenv("SDKMAN_DIR"),
            userHome = System.getProperty("user.home"),
        )

    internal fun resolveHome(
        environmentSdkmanDir: String?,
        userHome: String,
    ): Path =
        configuredHome()
            ?: environmentSdkmanDir
                ?.takeIf(String::isNotBlank)
                ?.let(::parseAbsolutePathOrNull)
            ?: Path.of(userHome, ".sdkman")

    private fun configuredHome(): Path? =
        preferences
            .get(HOME_KEY, "")
            .takeIf(String::isNotBlank)
            ?.let(::parseAbsolutePathOrNull)

    private companion object {
        const val HOME_KEY = "custom-sdkman-home"
    }
}

private fun parseAbsolutePathOrNull(raw: String): Path? =
    try {
        Path.of(raw).takeIf(Path::isAbsolute)?.normalize()
    } catch (_: InvalidPathException) {
        null
    }

internal fun validateSdkmanHome(path: Path): String? {
    if (!path.isAbsolute) {
        return "The selected SDKMAN home path must be absolute."
    }
    val bin = path.resolve("bin")
    val initScript = bin.resolve("sdkman-init.sh")
    val candidates = path.resolve("candidates")
    val src = path.resolve("src")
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

        Files.isSymbolicLink(src) -> {
            "The selected SDKMAN src directory must not be a symbolic link."
        }

        Files.exists(src, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS) -> {
            "The selected SDKMAN src entry must be a directory."
        }

        else -> {
            validateSdkmanHomeForSourcing(path)
        }
    }
}

private fun chooseSdkmanDirectory(): Path? =
    onDocumentEdt {
        val chooser =
            JFileChooser().apply {
                dialogTitle = "Choose SDKMAN home"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
    }

internal fun Preferences.restoreKeyAfterFailure(
    key: String,
    priorValue: String?,
    primaryFailure: Throwable,
) {
    try {
        if (priorValue == null) {
            remove(key)
        } else {
            put(key, priorValue)
        }
        flush()
    } catch (rollbackFailure: Throwable) {
        if (rollbackFailure !== primaryFailure) {
            primaryFailure.addSuppressed(rollbackFailure)
        }
    }
}

actual fun createSdkmanHomeConfigurationService(): SdkmanHomeConfigurationService = JvmSdkmanHomeConfigurationService()
