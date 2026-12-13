package com.worxbend.zephyr.storage

import com.worxbend.zephyr.logging.ZephyrLogger
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

/** Single-process storage boundary; no cross-process compare-and-swap guarantee. */
internal class AtomicDocumentStore(
    private val destination: Path,
    private val move: (Path, Path) -> Unit = { temporary, target ->
        Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
    },
    private val deleteTemporary: (Path) -> Boolean = Files::deleteIfExists,
) {
    fun read(): String? {
        val normalizedDestination = destination.toAbsolutePath().normalize()
        val directory = requireNotNull(normalizedDestination.parent) { "Document path has no parent directory." }
        validateParentDirectoryForRead(directory)
        val attributes =
            try {
                Files.readAttributes(normalizedDestination, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
        check(attributes.isRegularFile && !attributes.isSymbolicLink) { "Document is not a regular file." }
        check(attributes.size() <= MAX_DOCUMENT_BYTES) { "Document is too large." }
        // Open without following the leaf even if it changes after the attribute check.
        FileChannel.open(normalizedDestination, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            check(channel.size() <= MAX_DOCUMENT_BYTES) { "Document is too large." }
            return readBoundedUtf8(channel, MAX_DOCUMENT_BYTES)
        }
    }

    fun replace(content: String) {
        val bytes = content.toByteArray(UTF_8)
        check(bytes.size <= MAX_DOCUMENT_BYTES) { "Document is too large." }
        val normalizedDestination = destination.toAbsolutePath().normalize()
        val directory = requireNotNull(normalizedDestination.parent) { "Document path has no parent directory." }
        val resolvedDirectory = prepareParentDirectory(directory)
        ownerOnly(resolvedDirectory, directory = true)
        val temporary = Files.createTempFile(resolvedDirectory, ".task-center-", ".tmp")
        var primaryFailure: Throwable? = null
        try {
            ownerOnly(temporary, directory = false)
            FileChannel
                .open(
                    temporary,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    NOFOLLOW_LINKS,
                ).use { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
            // No non-atomic fallback: an unsupported replacement leaves the old document intact.
            move(temporary, resolvedDirectory.resolve(normalizedDestination.fileName))
            syncDirectoryBestEffort(resolvedDirectory)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            deleteTemporaryFileSafely(temporary, primaryFailure, deleteTemporary)
        }
    }
}

private data class NearestExistingPath(
    val existing: Path?,
    val missingComponents: List<Path>,
)

private fun findNearestExistingPath(directory: Path): NearestExistingPath {
    var current: Path? = directory
    val missing = ArrayDeque<Path>()
    while (current != null && !Files.exists(current, NOFOLLOW_LINKS)) {
        val fileName = current.fileName ?: break
        missing.addFirst(fileName)
        current = current.parent
    }
    return NearestExistingPath(current, missing.toList())
}

private fun validateParentDirectoryForRead(directory: Path) {
    if (Files.exists(directory, NOFOLLOW_LINKS)) {
        check(!Files.isSymbolicLink(directory)) { "Document directory is a symbolic link." }
        return
    }
    val nearestExisting = findNearestExistingPath(directory).existing
    if (nearestExisting != null) {
        check(!Files.isSymbolicLink(nearestExisting)) { "Document directory is a symbolic link." }
    }
}

private fun prepareParentDirectory(directory: Path): Path {
    val (nearestExisting, missingComponents) = findNearestExistingPath(directory)
    val anchor = checkNotNull(nearestExisting) { "Document parent directory root does not exist." }
    check(!Files.isSymbolicLink(anchor)) { "Document directory is a symbolic link." }
    check(Files.isDirectory(anchor, NOFOLLOW_LINKS)) { "Document directory is not a directory." }
    if (missingComponents.isEmpty()) {
        return directory
    }
    var current = anchor.toRealPath()
    for (component in missingComponents) {
        current = current.resolve(component)
        try {
            Files.createDirectory(current)
            ownerOnly(current, directory = true)
        } catch (_: FileAlreadyExistsException) {
            // Concurrent creator may have created this directory; validate it below.
        }
        check(!Files.isSymbolicLink(current)) { "Document directory is a symbolic link." }
        check(Files.isDirectory(current, NOFOLLOW_LINKS)) { "Document directory is not a directory." }
    }
    return current
}

internal fun deleteTemporaryFileSafely(
    temporary: Path,
    primaryFailure: Throwable?,
    delete: (Path) -> Boolean = Files::deleteIfExists,
) {
    try {
        delete(temporary)
    } catch (cleanupFailure: Exception) {
        if (primaryFailure != null) {
            primaryFailure.addSuppressed(cleanupFailure)
        } else {
            ZephyrLogger.warn("Unable to remove temporary file after atomic write.", cleanupFailure)
        }
    }
}

internal fun syncDirectoryBestEffort(directory: Path) {
    try {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // Directory fsync is best effort because it is not supported on every filesystem.
    } catch (_: UnsupportedOperationException) {
        // Some platforms do not support opening directories via FileChannel.
    }
}

internal fun resolveXdgDirectory(
    configured: String?,
    fallback: Path,
): Path {
    val value = configured?.takeIf(String::isNotBlank) ?: return fallback
    val parsed =
        try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            return fallback
        }
    return if (parsed.isAbsolute) parsed.normalize() else fallback
}

internal fun ownerOnly(
    path: Path,
    directory: Boolean,
) {
    val permissions = mutableSetOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    if (directory) permissions += PosixFilePermission.OWNER_EXECUTE
    try {
        Files.setPosixFilePermissions(path, permissions)
    } catch (_: UnsupportedOperationException) {
        // Windows does not expose POSIX permissions; the platform directory ACL applies.
    }
}

private const val MAX_DOCUMENT_BYTES = 8 * 1_024 * 1_024
