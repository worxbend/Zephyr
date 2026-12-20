package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.logging.invalidateLogRedactor
import com.worxbend.zephyr.sdkman.validateNativeSdkmanHome
import com.worxbend.zephyr.storage.restoreKeyAfterFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference
import java.util.prefs.Preferences
import javax.swing.JFileChooser

fun interface SdkmanHomePathResolver {
    fun resolveHome(): Path
}

interface DesktopSdkmanHomeConfigurationService :
    SdkmanHomeConfigurationService,
    SdkmanHomePathResolver

internal class JvmSdkmanHomeConfigurationService(
    private val preferences: Preferences = Preferences.userNodeForPackage(JvmSdkmanHomeConfigurationService::class.java),
    private val lock: Mutex = Mutex(),
    private val chooseDirectory: () -> Path? = { chooseSdkmanDirectory() },
) : DesktopSdkmanHomeConfigurationService {
    private val committedConfiguredHome = AtomicReference<Path?>(readConfiguredHome())
    private val startupConfiguredHome: Path? = committedConfiguredHome.get()
    private val observedConfiguredHomes = CopyOnWriteArraySet<String>()

    init {
        recordObservedHome(startupConfiguredHome)
    }

    override suspend fun configuredPath(): String? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val current = readConfiguredHome()
                committedConfiguredHome.set(current)
                if (recordObservedHome(current)) {
                    invalidateLogRedactor()
                }
                current?.toString()
            }
        }

    override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? =
        withContext(Dispatchers.IO) {
            val selected = chooseDirectory()?.toAbsolutePath()?.normalize()
            currentCoroutineContext().ensureActive()
            if (selected == null) return@withContext null
            val serialized = selected.toString()
            if (serialized.containsControlCharacters()) {
                return@withContext SdkmanHomeSelectionResult(
                    false,
                    message = "SDKMAN home path cannot contain control characters.",
                )
            }
            if (serialized.length > Preferences.MAX_VALUE_LENGTH) {
                return@withContext SdkmanHomeSelectionResult(
                    false,
                    message = "SDKMAN home path exceeds the supported storage limit.",
                )
            }
            validateSdkmanHome(selected)?.let {
                return@withContext SdkmanHomeSelectionResult(false, message = it)
            }
            lock.withLock {
                val previous = preferences.get(HOME_KEY, null)
                preferences.put(HOME_KEY, serialized)
                try {
                    preferences.flush()
                } catch (primaryFailure: Throwable) {
                    preferences.restoreKeyAfterFailure(HOME_KEY, previous, primaryFailure)
                    throw primaryFailure
                }
                previous?.takeIf(String::isNotBlank)?.let(::parseAbsolutePathOrNull)?.let(::recordObservedHome)
                committedConfiguredHome.set(selected)
                recordObservedHome(selected)
                invalidateLogRedactor()
                SdkmanHomeSelectionResult(true, serialized, "Custom SDKMAN home saved. Restart Zephyr to apply it.")
            }
        }

    override suspend fun clear(): SdkmanHomeSelectionResult =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val previous = preferences.get(HOME_KEY, null)
                preferences.remove(HOME_KEY)
                try {
                    preferences.flush()
                } catch (primaryFailure: Throwable) {
                    preferences.restoreKeyAfterFailure(HOME_KEY, previous, primaryFailure)
                    throw primaryFailure
                }
                previous?.takeIf(String::isNotBlank)?.let(::parseAbsolutePathOrNull)?.let(::recordObservedHome)
                committedConfiguredHome.set(null)
                invalidateLogRedactor()
                SdkmanHomeSelectionResult(true, message = "Custom SDKMAN home cleared. Restart Zephyr to use automatic discovery.")
            }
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
        committedConfiguredHome.get()
            ?: environmentSdkmanDir
                ?.takeIf(String::isNotBlank)
                ?.let(::parseAbsolutePathOrNull)
            ?: Path.of(userHome, ".sdkman")

    internal fun sensitiveConfiguredHomes(): List<String> =
        (
            observedConfiguredHomes.toList() +
                listOfNotNull(startupConfiguredHome?.toString(), committedConfiguredHome.get()?.toString())
        ).distinct()

    private fun recordObservedHome(path: Path?): Boolean {
        val serialized = path?.toString() ?: return false
        if (serialized in observedConfiguredHomes) return false
        synchronized(observedConfiguredHomes) {
            if (serialized in observedConfiguredHomes) return false
            if (observedConfiguredHomes.size >= MAX_OBSERVED_CONFIGURED_HOMES) {
                val iterator = observedConfiguredHomes.iterator()
                if (iterator.hasNext()) {
                    observedConfiguredHomes.remove(iterator.next())
                }
            }
            return observedConfiguredHomes.add(serialized)
        }
    }

    private fun readConfiguredHome(): Path? =
        preferences
            .get(HOME_KEY, "")
            .takeIf(String::isNotBlank)
            ?.let(::parseAbsolutePathOrNull)

    private companion object {
        const val HOME_KEY = "custom-sdkman-home"
        const val MAX_OBSERVED_CONFIGURED_HOMES = 64
    }
}

private fun parseAbsolutePathOrNull(raw: String): Path? {
    if (raw.containsControlCharacters()) return null
    return try {
        Path.of(raw).takeIf(Path::isAbsolute)?.normalize()
    } catch (_: InvalidPathException) {
        null
    }
}

internal fun validateSdkmanHome(path: Path): String? = validateNativeSdkmanHome(path)

internal fun sdkmanDirectoryChooser(): JFileChooser =
    JFileChooser().apply {
        dialogTitle = "Choose SDKMAN home"
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
        isFileHidingEnabled = false
    }

internal fun chooseSdkmanDirectory(chooserFactory: () -> JFileChooser = ::sdkmanDirectoryChooser): Path? =
    onDocumentEdt {
        choosePathFromDialog(chooserFactory()) { it.showOpenDialog(null) }
    }

fun createDesktopSdkmanHomeConfigurationService(): DesktopSdkmanHomeConfigurationService = JvmSdkmanHomeConfigurationService()

actual fun createSdkmanHomeConfigurationService(): SdkmanHomeConfigurationService = createDesktopSdkmanHomeConfigurationService()
