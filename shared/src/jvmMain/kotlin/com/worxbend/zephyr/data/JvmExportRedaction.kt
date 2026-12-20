package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.defaultSensitivePaths
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

internal typealias SensitiveTextRedactor = com.worxbend.zephyr.logging.SensitiveTextRedactor

internal const val MAX_UNIQUE_EXPORT_ATTEMPTS = 1_000

private val OWNER_ONLY_FILE_PERMISSIONS =
    setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
    )

private val OWNER_ONLY_FILE_ATTRIBUTE = PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE_PERMISSIONS)

private val CREATE_NEW_WRITE_OPTIONS =
    setOf(
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE,
    )

internal fun writeUniqueExportFile(
    directory: Path,
    stem: String,
    extension: String,
    content: String,
    writeFile: (Path, String) -> Unit = ::createNewUtf8ExportFile,
): Path {
    for (attempt in 1..MAX_UNIQUE_EXPORT_ATTEMPTS) {
        val candidate =
            if (attempt == 1) {
                directory.resolve("$stem$extension")
            } else {
                directory.resolve("$stem-$attempt$extension")
            }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) continue
        try {
            writeFile(candidate, content)
            return candidate
        } catch (_: FileAlreadyExistsException) {
            continue
        }
    }
    throw IOException("Could not allocate a unique export path for $stem$extension after $MAX_UNIQUE_EXPORT_ATTEMPTS attempts.")
}

internal fun createNewUtf8ExportFile(
    destination: Path,
    content: String,
) {
    val bytes = content.toByteArray(StandardCharsets.UTF_8)
    val channel =
        try {
            FileChannel.open(destination, CREATE_NEW_WRITE_OPTIONS, OWNER_ONLY_FILE_ATTRIBUTE)
        } catch (_: UnsupportedOperationException) {
            FileChannel.open(destination, CREATE_NEW_WRITE_OPTIONS)
        }
    writeNewExportChannelOrDelete(destination, channel, bytes)
}

internal fun writeNewExportChannelOrDelete(
    destination: Path,
    channel: WritableByteChannel,
    bytes: ByteArray,
    delete: (Path) -> Boolean = Files::deleteIfExists,
) {
    try {
        channel.use { openChannel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                openChannel.write(buffer)
            }
        }
    } catch (failure: Throwable) {
        try {
            delete(destination)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) {
                failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}

internal fun defaultSensitiveExportPaths(
    userHome: String? = readSensitivePathOrNull { System.getProperty("user.home") },
    environmentSdkmanHome: String? = readSensitivePathOrNull { System.getenv("SDKMAN_DIR") },
    configuredSdkmanHome: String? = readSensitivePathOrNull { JvmSdkmanHomeConfigurationService().resolveHome().toString() },
    additionalSdkmanHomes: List<String?> = emptyList(),
): List<String> =
    defaultSensitivePaths(
        userHome = userHome,
        environmentSdkmanHome = environmentSdkmanHome,
        extraPaths = listOf(configuredSdkmanHome) + additionalSdkmanHomes,
    )

internal fun defaultSensitiveExportPaths(
    sdkmanHomePathResolver: SdkmanHomePathResolver,
    sessionSdkmanHome: String? = null,
): List<String> {
    val serviceHomes =
        (sdkmanHomePathResolver as? JvmSdkmanHomeConfigurationService)
            ?.sensitiveConfiguredHomes()
            .orEmpty()
    return defaultSensitiveExportPaths(
        configuredSdkmanHome = readSensitivePathOrNull { sdkmanHomePathResolver.resolveHome().toString() },
        additionalSdkmanHomes = listOf(sessionSdkmanHome) + serviceHomes,
    )
}

internal fun sensitiveExportPathsProvider(sdkmanHomePathResolver: SdkmanHomePathResolver): () -> List<String> {
    val sessionHome = readSensitivePathOrNull { sdkmanHomePathResolver.resolveHome().toString() }
    return {
        defaultSensitiveExportPaths(
            sdkmanHomePathResolver = sdkmanHomePathResolver,
            sessionSdkmanHome = sessionHome,
        )
    }
}

private inline fun readSensitivePathOrNull(provider: () -> String?): String? =
    try {
        provider()
    } catch (_: Exception) {
        null
    }
