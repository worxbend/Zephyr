package com.worxbend.zephyr.storage

import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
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
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.prefs.Preferences

/** Single-process storage boundary; no cross-process compare-and-swap guarantee. */
internal class AtomicDocumentStore(
    private val destination: Path,
    private val maxBytes: Long = MAX_DOCUMENT_BYTES,
    private val move: (Path, Path) -> Unit = { temporary, target ->
        Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
    },
    private val deleteTemporary: (Path) -> Boolean = Files::deleteIfExists,
) {
    init {
        require(maxBytes in 1L..MAX_DOCUMENT_BYTES) {
            "Document size limit must be between 1 and $MAX_DOCUMENT_BYTES bytes."
        }
    }

    fun read(): String? {
        val normalizedDestination = destination.toAbsolutePath().normalize()
        val directory = requireNotNull(normalizedDestination.parent) { "Document path has no parent directory." }
        val resolvedDirectory = resolveValidatedParentDirectory(directory, create = false) ?: return null
        val resolvedDestination = resolvedDirectory.resolve(normalizedDestination.fileName)
        val attributes =
            try {
                Files.readAttributes(resolvedDestination, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
        check(attributes.isRegularFile && !attributes.isSymbolicLink) { "Document is not a regular file." }
        check(attributes.size() <= maxBytes) { "Document is too large." }
        // Open without following the leaf even if it changes after the attribute check.
        FileChannel.open(resolvedDestination, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            check(channel.size() <= maxBytes) { "Document is too large." }
            return readBoundedUtf8(channel, maxBytes.toInt())
        }
    }

    fun replace(content: String) {
        val bytes = content.toByteArray(UTF_8)
        check(bytes.size.toLong() <= maxBytes) { "Document is too large." }
        val normalizedDestination = destination.toAbsolutePath().normalize()
        val directory = requireNotNull(normalizedDestination.parent) { "Document path has no parent directory." }
        val resolvedDirectory = prepareParentDirectory(directory)
        ownerOnly(resolvedDirectory, directory = true)
        writeFileAtomically(
            resolvedDirectory = resolvedDirectory,
            fileName = normalizedDestination.fileName,
            bytes = bytes,
            temporaryPrefix = ".task-center-",
            move = move,
            deleteTemporary = deleteTemporary,
        )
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

internal suspend fun <T> runInterruptibleStorageIo(block: () -> T): T =
    runInterruptible {
        try {
            block()
        } catch (failure: ClosedByInterruptException) {
            Thread.interrupted()
            throw CancellationException("Storage I/O was interrupted.", failure)
        }
    }

internal fun prepareParentDirectory(
    directory: Path,
    createDirectory: (Path) -> Path = ::createOwnerOnlyDirectory,
): Path =
    checkNotNull(
        resolveValidatedParentDirectory(
            directory = directory,
            create = true,
            createDirectory = createDirectory,
        ),
    ) { "Document parent directory root does not exist." }

internal fun resolveValidatedParentDirectory(
    directory: Path,
    create: Boolean,
    createDirectory: (Path) -> Path = ::createOwnerOnlyDirectory,
    fail: (String) -> Nothing = { message -> throw IllegalStateException(message) },
): Path? {
    if (directory.root == null) {
        fail("Document parent directory path must be absolute.")
    }
    if (Files.exists(directory, NOFOLLOW_LINKS)) {
        if (Files.isSymbolicLink(directory)) {
            fail("Document directory is a symbolic link.")
        }
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            fail("Document directory is not a directory.")
        }
        return directory.toRealPath()
    }
    val (nearestExisting, missingComponents) = findNearestExistingPath(directory)
    val anchor =
        nearestExisting ?: if (create) {
            fail("Document parent directory root does not exist.")
        } else {
            return null
        }
    if (Files.isSymbolicLink(anchor)) {
        fail("Document directory is a symbolic link.")
    }
    if (!Files.isDirectory(anchor, NOFOLLOW_LINKS)) {
        fail("Document directory is not a directory.")
    }
    if (missingComponents.isEmpty()) {
        return anchor.toRealPath()
    }
    if (!create) return null
    var current = anchor.toRealPath()
    if (!Files.isDirectory(current, NOFOLLOW_LINKS)) {
        fail("Document directory is not a directory.")
    }
    for (component in missingComponents) {
        current = current.resolve(component)
        try {
            createDirectory(current)
            ownerOnly(current, directory = true)
        } catch (_: FileAlreadyExistsException) {
            // Concurrent creator may have created this directory; validate it below.
        }
        if (Files.isSymbolicLink(current)) {
            fail("Document directory is a symbolic link.")
        }
        if (!Files.isDirectory(current, NOFOLLOW_LINKS)) {
            fail("Document directory is not a directory.")
        }
    }
    return current
}

internal inline fun writeFileAtomically(
    resolvedDirectory: Path,
    fileName: Path,
    bytes: ByteArray,
    temporaryPrefix: String,
    noinline move: (Path, Path) -> Unit,
    noinline deleteTemporary: (Path) -> Boolean = Files::deleteIfExists,
    enforceOwnerOnly: Boolean = true,
    createOwnerOnlyTemporary: Boolean = enforceOwnerOnly,
    beforeMove: () -> Unit = {},
) {
    val ownerOnlyTemporary = enforceOwnerOnly || createOwnerOnlyTemporary
    val temporary =
        if (ownerOnlyTemporary) {
            Files.createTempFile(resolvedDirectory, temporaryPrefix, ".tmp")
        } else {
            // createTempFile is always 0600 on POSIX; brand-new user documents get the umask default instead.
            createUmaskTemporaryFile(resolvedDirectory, temporaryPrefix)
        }
    var moved = false
    var primaryFailure: Throwable? = null
    try {
        if (ownerOnlyTemporary) {
            ownerOnly(temporary, directory = false)
        }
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
        beforeMove()
        val destination = resolvedDirectory.resolve(fileName)
        if (!enforceOwnerOnly) {
            copyExistingPermissions(from = destination, to = temporary)
        }
        // No non-atomic fallback: an unsupported replacement leaves the old document intact.
        move(temporary, destination)
        moved = true
        syncDirectoryBestEffort(resolvedDirectory)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (!moved) {
            deleteTemporaryFileSafely(temporary, primaryFailure, deleteTemporary)
        }
    }
}

/** Creates an empty sibling temporary file with default (umask-derived) permissions. */
internal fun createUmaskTemporaryFile(
    directory: Path,
    prefix: String,
): Path {
    repeat(UMASK_TEMPORARY_FILE_ATTEMPTS - 1) {
        try {
            return Files.createFile(directory.resolve("$prefix${UUID.randomUUID()}.tmp"))
        } catch (_: FileAlreadyExistsException) {
            // A random-name collision is retried with a fresh name; the final attempt propagates.
        }
    }
    return Files.createFile(directory.resolve("$prefix${UUID.randomUUID()}.tmp"))
}

/** Gives a replacement the permissions of the file it replaces; a new file keeps its default permissions. */
internal fun copyExistingPermissions(
    from: Path,
    to: Path,
) {
    val attributes =
        try {
            Files.readAttributes(from, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystems keep the platform default ACL.
            return
        }
    if (attributes.isSymbolicLink) return
    Files.setPosixFilePermissions(to, attributes.permissions())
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

internal fun createOwnerOnlyDirectory(path: Path): Path =
    try {
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY_PERMISSIONS))
    } catch (_: UnsupportedOperationException) {
        Files.createDirectory(path)
    }

internal fun deleteTemporaryFileSafely(
    temporary: Path,
    primaryFailure: Throwable?,
    delete: (Path) -> Boolean = Files::deleteIfExists,
) {
    try {
        delete(temporary)
    } catch (cleanupFailure: Throwable) {
        if (primaryFailure != null) {
            if (cleanupFailure !== primaryFailure) {
                primaryFailure.addSuppressed(cleanupFailure)
            }
        } else if (cleanupFailure is CancellationException) {
            throw cleanupFailure
        } else if (cleanupFailure is Exception) {
            ZephyrLogger.warn("Unable to remove temporary file after atomic write.", cleanupFailure)
        } else {
            throw cleanupFailure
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
    if (value.containsControlCharacters()) return fallback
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
    val permissions = if (directory) OWNER_ONLY_DIRECTORY_PERMISSIONS else OWNER_ONLY_FILE_PERMISSIONS
    try {
        Files.setPosixFilePermissions(path, permissions)
    } catch (_: UnsupportedOperationException) {
        // Windows does not expose POSIX permissions; the platform directory ACL applies.
    }
}

private val OWNER_ONLY_FILE_PERMISSIONS: Set<PosixFilePermission> =
    setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
    )

private val OWNER_ONLY_DIRECTORY_PERMISSIONS: Set<PosixFilePermission> =
    setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )

internal const val MAX_DOCUMENT_BYTES: Long = 8L * 1_024L * 1_024L

private const val UMASK_TEMPORARY_FILE_ATTEMPTS = 3
