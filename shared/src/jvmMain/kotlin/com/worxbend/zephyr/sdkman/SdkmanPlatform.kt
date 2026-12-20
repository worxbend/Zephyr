package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

enum class SdkmanPlatform(
    val apiCode: String,
    val displayName: String,
) {
    LinuxX64("linuxx64", "Linux 64bit"),
    LinuxArm64("linuxarm64", "Linux ARM 64bit"),
    LinuxX32("linuxx32", "Linux 32bit"),
    LinuxArm32Hf("linuxarm32hf", "Linux ARM 32bit Hard Float"),
    LinuxArm32Sf("linuxarm32sf", "Linux ARM 32bit Soft Float"),
    DarwinX64("darwinx64", "macOS 64bit"),
    DarwinArm64("darwinarm64", "macOS ARM 64bit"),
    WindowsX64("windowsx64", "Windows 64bit"),
    Exotic("exotic", "Exotic"),
    ;

    val isMacOs: Boolean
        get() = this == DarwinX64 || this == DarwinArm64

    val isLinux: Boolean
        get() =
            this == LinuxX64 ||
                this == LinuxArm64 ||
                this == LinuxX32 ||
                this == LinuxArm32Hf ||
                this == LinuxArm32Sf

    val isWindows: Boolean
        get() = this == WindowsX64

    companion object {
        private val byCode: Map<String, SdkmanPlatform> =
            entries.associateBy { it.apiCode }

        fun fromCodeOrNull(raw: String): SdkmanPlatform? {
            val normalized = raw.trim().lowercase()
            if (normalized.isEmpty()) return null
            return byCode[normalized]
                ?: when {
                    normalized == "linux" || normalized == "linux64" -> LinuxX64
                    normalized == "darwin" -> DarwinX64
                    normalized.startsWith("cygwin") || normalized.startsWith("mingw64") || normalized.startsWith("msys") -> WindowsX64
                    else -> null
                }
        }

        fun detectFromHost(
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
            rosetta2Compatible: Boolean = false,
        ): SdkmanPlatform {
            val os = osName.trim().lowercase()
            val arch = osArch.trim().lowercase()
            return when {
                os.contains("linux") -> {
                    when (arch) {
                        "amd64", "x86_64" -> LinuxX64
                        "aarch64", "arm64" -> LinuxArm64
                        "i386", "i686", "x86" -> LinuxX32
                        "arm", "armv6l", "armv7l", "armv8l" -> LinuxArm32Hf
                        else -> Exotic
                    }
                }

                os.contains("mac") || os.contains("darwin") -> {
                    when (arch) {
                        "aarch64", "arm64" -> if (rosetta2Compatible) DarwinX64 else DarwinArm64
                        "amd64", "x86_64" -> DarwinX64
                        else -> DarwinX64
                    }
                }

                os.contains("win") -> {
                    when (arch) {
                        "amd64", "x86_64" -> WindowsX64
                        else -> Exotic
                    }
                }

                else -> {
                    Exotic
                }
            }
        }

        fun resolveForHome(
            sdkmanHome: Path,
            config: SdkmanConfig = SdkmanConfig.Default,
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
        ): SdkmanPlatform {
            val fromFile = readPlatformOverride(sdkmanHome)
            if (fromFile != null) {
                return if (fromFile == DarwinArm64 && config.rosetta2Compatible) {
                    DarwinX64
                } else {
                    fromFile
                }
            }
            return detectFromHost(
                osName = osName,
                osArch = osArch,
                rosetta2Compatible = config.rosetta2Compatible,
            )
        }

        private fun readPlatformOverride(sdkmanHome: Path): SdkmanPlatform? {
            val varDir = sdkmanHome.resolve("var")
            if (Files.isSymbolicLink(varDir)) {
                ZephyrLogger.warn("Ignoring unsafe SDKMAN platform override inside symlinked var directory.")
                return null
            }
            if (!Files.exists(varDir, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(varDir, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }
            val platformFile = varDir.resolve("platform")
            return try {
                val attrs =
                    try {
                        Files.readAttributes(platformFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: NoSuchFileException) {
                        return null
                    }
                if (attrs.isSymbolicLink || !attrs.isRegularFile) {
                    ZephyrLogger.warn("Ignoring unsafe SDKMAN platform file.")
                    return null
                }
                if (attrs.size() <= 0L || attrs.size() > MAX_PLATFORM_FILE_BYTES) {
                    ZephyrLogger.warn("Ignoring empty or oversized SDKMAN var/platform file.")
                    return null
                }
                val raw = AtomicDocumentStore(platformFile).read() ?: return null
                val rawBytes = raw.toByteArray(StandardCharsets.UTF_8).size
                if (rawBytes <= 0 || rawBytes > MAX_PLATFORM_FILE_BYTES) {
                    ZephyrLogger.warn("Ignoring empty or oversized SDKMAN var/platform file.")
                    return null
                }
                fromCodeOrNull(raw)
            } catch (exception: IllegalStateException) {
                ZephyrLogger.warn("Ignoring unsafe SDKMAN var/platform override (${exception.message}).")
                null
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to read SDKMAN var/platform override.", exception)
                null
            }
        }

        private const val MAX_PLATFORM_FILE_BYTES = 128L
    }
}
