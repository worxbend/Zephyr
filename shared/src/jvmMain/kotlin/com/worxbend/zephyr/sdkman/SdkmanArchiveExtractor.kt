package com.worxbend.zephyr.sdkman

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

class SdkmanArchiveException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

data class ExtractionLimits(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxUncompressedBytes: Long = DEFAULT_MAX_UNCOMPRESSED_BYTES,
    val maxSymlinkTargetLength: Int = DEFAULT_MAX_SYMLINK_TARGET_LENGTH,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive." }
        require(maxUncompressedBytes > 0L) { "maxUncompressedBytes must be positive." }
        require(maxSymlinkTargetLength > 0) { "maxSymlinkTargetLength must be positive." }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 100_000
        const val DEFAULT_MAX_UNCOMPRESSED_BYTES = 4L * 1024 * 1024 * 1024
        const val DEFAULT_MAX_SYMLINK_TARGET_LENGTH = 4096
    }
}

data class ExtractionSummary(
    val entryCount: Int,
    val uncompressedBytes: Long,
)

private const val MAX_SYMLINK_HOPS = 40
private const val MAX_SYMLINK_PENDING_SEGMENTS = 8192

internal fun hasWindowsDrivePrefix(path: String): Boolean = path.length >= 2 && path[0].isLetter() && path[1] == ':'

/**
 * Verifies that [candidate] lies strictly inside [canonicalRoot] without traversing any symbolic
 * link component relative to [canonicalRoot], and that its real canonical path matches and remains
 * inside [canonicalRoot].
 */
internal fun verifyContainedNoSymlinkPath(
    canonicalRoot: Path,
    candidate: Path,
): Path {
    val normalized = candidate.toAbsolutePath().normalize()
    if (!normalized.startsWith(canonicalRoot)) {
        throw SdkmanArchiveException("Path escaped root boundary: $candidate")
    }
    if (normalized != canonicalRoot) {
        val relative = canonicalRoot.relativize(normalized)
        var current = canonicalRoot
        for (part in relative) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw SdkmanArchiveException("Path traverses symbolic link component: $part")
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                throw SdkmanArchiveException("Path component does not exist: $part")
            }
        }
    }
    val real =
        try {
            normalized.toRealPath()
        } catch (exception: IOException) {
            throw SdkmanArchiveException("Unable to canonicalize path inside root: $candidate", exception)
        }
    if (!real.startsWith(canonicalRoot) || real != normalized) {
        throw SdkmanArchiveException("Canonical path escaped root boundary: $candidate")
    }
    return real
}

/**
 * Walks [canonicalRoot] without following symlinks and iteratively resolves every symlink
 * component-by-component against [canonicalRoot] with hop and expansion limits, rejecting any
 * direct, chained, absolute, or cyclic symlink escaping [canonicalRoot].
 */
internal fun verifySymlinkTreeContained(
    canonicalRoot: Path,
    maxSymlinkTargetLength: Int = ExtractionLimits.DEFAULT_MAX_SYMLINK_TARGET_LENGTH,
    resolveSegment: (Path, String) -> Path = Path::resolve,
    checkActive: () -> Unit = {},
) {
    checkActive()
    val dirs = ArrayDeque<Path>()
    dirs.addLast(canonicalRoot)
    while (dirs.isNotEmpty()) {
        checkActive()
        val dir = dirs.removeFirst()
        val children =
            try {
                Files.list(dir).use { stream -> stream.toList() }
            } catch (exception: IOException) {
                throw SdkmanArchiveException(
                    "Failed to inspect directory during symlink verification: ${exception.message ?: "I/O error"}",
                    exception,
                )
            }
        for (child in children) {
            checkActive()
            when {
                Files.isSymbolicLink(child) -> {
                    verifySingleSymlinkContained(
                        canonicalRoot = canonicalRoot,
                        symlinkPath = child,
                        maxSymlinkTargetLength = maxSymlinkTargetLength,
                        resolveSegment = resolveSegment,
                        checkActive = checkActive,
                    )
                }

                Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) -> {
                    dirs.addLast(child)
                }
            }
        }
    }
}

private fun verifySingleSymlinkContained(
    canonicalRoot: Path,
    symlinkPath: Path,
    maxSymlinkTargetLength: Int,
    resolveSegment: (Path, String) -> Path = Path::resolve,
    checkActive: () -> Unit = {},
) {
    var current = symlinkPath.parent ?: canonicalRoot
    if (!current.startsWith(canonicalRoot)) {
        throw SdkmanArchiveException("Symlink resides outside promoted root: $symlinkPath")
    }
    val pending = ArrayDeque<String>()
    var hops = 0

    fun enqueueSymlinkTarget(link: Path) {
        hops += 1
        if (hops > MAX_SYMLINK_HOPS) {
            throw SdkmanArchiveException("Symlink resolution exceeded hop limit (possible cycle): $symlinkPath")
        }
        val targetPath =
            try {
                Files.readSymbolicLink(link)
            } catch (exception: IOException) {
                throw SdkmanArchiveException("Unable to read symlink during verification: $link", exception)
            }
        val rawTarget = targetPath.toString()
        if (rawTarget.isEmpty() || rawTarget.length > maxSymlinkTargetLength || '\u0000' in rawTarget) {
            throw SdkmanArchiveException("Invalid symlink target during verification: $symlinkPath")
        }
        val normalizedTarget = rawTarget.replace('\\', '/')
        if (targetPath.isAbsolute || normalizedTarget.startsWith("/") || hasWindowsDrivePrefix(normalizedTarget)) {
            throw SdkmanArchiveException("Refusing absolute symlink target inside promoted root: $symlinkPath -> $rawTarget")
        }
        val segments = normalizedTarget.split('/')
        for (i in segments.lastIndex downTo 0) {
            val seg = segments[i]
            if (seg.isNotEmpty() && seg != ".") {
                pending.addFirst(seg)
                if (pending.size > MAX_SYMLINK_PENDING_SEGMENTS) {
                    throw SdkmanArchiveException("Symlink expansion exceeded path segment limit: $symlinkPath")
                }
            }
        }
    }

    enqueueSymlinkTarget(symlinkPath)

    while (pending.isNotEmpty()) {
        checkActive()
        val segment = pending.removeFirst()
        if (segment == "..") {
            if (current == canonicalRoot) {
                throw SdkmanArchiveException("Refusing symlink chain escaping promoted root: $symlinkPath")
            }
            current =
                current.parent
                    ?: throw SdkmanArchiveException("Refusing symlink chain escaping promoted root: $symlinkPath")
            if (!current.startsWith(canonicalRoot)) {
                throw SdkmanArchiveException("Refusing symlink chain escaping promoted root: $symlinkPath")
            }
            continue
        }
        val next =
            try {
                resolveSegment(current, segment)
            } catch (exception: InvalidPathException) {
                throw SdkmanArchiveException(
                    "Invalid symlink path segment while verifying $symlinkPath: ${exception.message ?: "invalid path"}",
                    exception,
                )
            }
        if (!next.startsWith(canonicalRoot)) {
            throw SdkmanArchiveException("Refusing symlink chain escaping promoted root: $symlinkPath")
        }
        if (Files.isSymbolicLink(next)) {
            enqueueSymlinkTarget(next)
        } else {
            current = next
        }
    }
}

internal class SdkmanArchiveExtractor(
    private val limits: ExtractionLimits = ExtractionLimits(),
    private val resolveSegment: (Path, String) -> Path = Path::resolve,
) {
    suspend fun extract(
        archive: Path,
        archiveType: SdkmanArchiveType,
        destination: Path,
    ): ExtractionSummary {
        if (!archiveType.isNativelySupported) {
            throw SdkmanArchiveException("Unsupported archive format '${archiveType.headerValue}'.")
        }
        val normalizedDest = destination.toAbsolutePath().normalize()
        val canonicalDest =
            try {
                Files.createDirectories(normalizedDest)
                normalizedDest.toRealPath()
            } catch (exception: InvalidPathException) {
                throw SdkmanArchiveException(
                    "Invalid extraction destination path '$destination': ${exception.message ?: "invalid path"}",
                    exception,
                )
            } catch (exception: IOException) {
                throw SdkmanArchiveException(
                    "Unable to prepare extraction destination '$destination': ${exception.message ?: "I/O error"}",
                    exception,
                )
            }
        if (!Files.isDirectory(canonicalDest)) {
            throw SdkmanArchiveException("Extraction destination is not a directory: $canonicalDest")
        }
        val summary =
            when (archiveType) {
                SdkmanArchiveType.Zip -> extractZip(archive, canonicalDest)
                SdkmanArchiveType.TarGz -> extractTarGz(archive, canonicalDest)
                else -> throw SdkmanArchiveException("Unsupported archive format '${archiveType.headerValue}'.")
            }
        val context = currentCoroutineContext()
        verifySymlinkTreeContained(
            canonicalRoot = canonicalDest,
            maxSymlinkTargetLength = limits.maxSymlinkTargetLength,
            resolveSegment = resolveSegment,
            checkActive = context::ensureActive,
        )
        return summary
    }

    private suspend fun extractZip(
        archive: Path,
        canonicalDest: Path,
    ): ExtractionSummary {
        val cdEntries = readZipCentralDirectoryEntries(archive)
        var entries = 0
        var processed = 0
        var totalBytes = 0L
        val seenTargets = hashSetOf<Path>()

        try {
            ZipFile(archive.toFile(), StandardCharsets.UTF_8).use { zipFile ->
                val zipEntries = zipFile.entries()
                while (zipEntries.hasMoreElements()) {
                    currentCoroutineContext().ensureActive()
                    val entry = zipEntries.nextElement()
                    if (processed >= cdEntries.size) {
                        throw SdkmanArchiveException("ZIP Central Directory entry count mismatch.")
                    }
                    val cdEntry = cdEntries[processed]
                    processed += 1
                    if (processed > limits.maxEntries) {
                        throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                    }
                    if (entry.name != cdEntry.rawName) {
                        throw SdkmanArchiveException("ZIP Central Directory entry mismatch for '${entry.name}'.")
                    }

                    val target = resolveSafeEntryPath(canonicalDest, entry.name)
                    val unixMode = cdEntry.unixMode
                    val fileTypeBits = unixMode?.let { it and UNIX_FILE_TYPE_MASK } ?: 0
                    if (fileTypeBits != 0 &&
                        fileTypeBits != UNIX_REG_TYPE &&
                        fileTypeBits != UNIX_DIR_TYPE &&
                        fileTypeBits != UNIX_SYMLINK_TYPE
                    ) {
                        throw SdkmanArchiveException("Unsupported special Unix file type in ZIP entry: ${entry.name}")
                    }
                    val isSymlink = fileTypeBits == UNIX_SYMLINK_TYPE
                    val hasTrailingSeparator = entry.name.replace('\\', '/').endsWith("/")
                    if (!isSymlink && hasTrailingSeparator && entry.size != 0L) {
                        throw SdkmanArchiveException("ZIP directory entry has non-zero payload size: ${entry.name}")
                    }
                    val isDirectory = !isSymlink && (fileTypeBits == UNIX_DIR_TYPE || (hasTrailingSeparator && entry.size == 0L))

                    if (target == canonicalDest) {
                        if (isDirectory) {
                            continue
                        }
                        throw SdkmanArchiveException("ZIP non-directory entry resolves to extraction root: ${entry.name}")
                    }
                    if (!seenTargets.add(target)) {
                        throw SdkmanArchiveException("Duplicate normalized ZIP entry path: ${entry.name}")
                    }

                    entries += 1
                    when {
                        isSymlink -> {
                            val linkTarget =
                                zipFile.getInputStream(entry).use { entryStream ->
                                    readSymlinkTargetBytes(
                                        input = entryStream,
                                        maxLength = limits.maxSymlinkTargetLength,
                                        remainingByteLimit = limits.maxUncompressedBytes - totalBytes,
                                        expectedCrc = entry.crc,
                                        expectedSize = entry.size,
                                        entryName = entry.name,
                                    )
                                }
                            totalBytes += linkTarget.byteCount
                            createSafeInternalSymlink(canonicalDest, target, linkTarget.value)
                        }

                        isDirectory -> {
                            ensureSafeParentDirectories(canonicalDest, target)
                            if (Files.isSymbolicLink(target) ||
                                (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))
                            ) {
                                throw SdkmanArchiveException("Archive directory entry collides with non-directory: ${entry.name}")
                            }
                            Files.createDirectories(target)
                            applyPosixPermissions(target, unixMode, isDirectory = true, relativePath = entry.name)
                        }

                        else -> {
                            ensureSafeParentDirectories(canonicalDest, target.parent)
                            if (Files.isSymbolicLink(target) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                                throw SdkmanArchiveException("Archive file entry collides with symlink or directory: ${entry.name}")
                            }
                            val written =
                                zipFile.getInputStream(entry).use { entryStream ->
                                    copyBounded(
                                        input = entryStream,
                                        target = target,
                                        remainingLimit = limits.maxUncompressedBytes - totalBytes,
                                        expectedCrc = entry.crc,
                                        expectedSize = entry.size,
                                        entryName = entry.name,
                                    )
                                }
                            totalBytes += written
                            applyPosixPermissions(target, unixMode, isDirectory = false, relativePath = entry.name)
                        }
                    }
                }
            }
        } catch (exception: SdkmanArchiveException) {
            throw exception
        } catch (exception: IOException) {
            throw SdkmanArchiveException("Corrupt or unreadable ZIP archive: ${exception.message ?: "I/O error"}", exception)
        } catch (exception: IllegalArgumentException) {
            throw SdkmanArchiveException("Invalid ZIP entry metadata: ${exception.message ?: "invalid data"}", exception)
        }

        if (processed != cdEntries.size) {
            throw SdkmanArchiveException("ZIP Central Directory entry count mismatch.")
        }
        if (entries == 0) {
            throw SdkmanArchiveException("ZIP archive is empty.")
        }
        return ExtractionSummary(entryCount = entries, uncompressedBytes = totalBytes)
    }

    private suspend fun extractTarGz(
        archive: Path,
        canonicalDest: Path,
    ): ExtractionSummary {
        var entries = 0
        var totalHeaders = 0
        var consecutiveMetaHeaders = 0
        var totalBytes = 0L
        val maxTotalHeaders = minOf(limits.maxEntries.toLong() * MAX_TAR_HEADERS_PER_ENTRY, Int.MAX_VALUE.toLong()).toInt()
        val globalPax = linkedMapOf<String, ByteArray>()
        var nextPax: MutableMap<String, ByteArray?>? = null
        var nextGnuLongName: String? = null
        var nextGnuLongLink: String? = null
        val header = ByteArray(TAR_BLOCK_SIZE)

        fun chargeDecompressedBytes(bytes: Long) {
            if (bytes < 0L || bytes > limits.maxUncompressedBytes - totalBytes) {
                throw SdkmanArchiveException(
                    "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
                )
            }
            totalBytes += bytes
        }

        try {
            Files.newInputStream(archive).buffered().use { raw ->
                GZIPInputStream(raw, STREAM_BUFFER_SIZE).use { gzip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val readStatus = readTarBlockOrEof(gzip, header)
                        if (readStatus == TarBlockStatus.Eof) {
                            break
                        }
                        if (isZeroBlock(header)) {
                            chargeDecompressedBytes(TAR_BLOCK_SIZE.toLong())
                            drainRemainingGzip(gzip, ::chargeDecompressedBytes)
                            break
                        }
                        totalHeaders += 1
                        if (totalHeaders > maxTotalHeaders) {
                            throw SdkmanArchiveException("Archive exceeded maximum TAR header limit ($maxTotalHeaders).")
                        }
                        chargeDecompressedBytes(TAR_BLOCK_SIZE.toLong())
                        verifyTarChecksum(header)

                        val typeFlag = header[156].toInt().toChar()
                        val rawSize = parseTarNumber(header, 124, 12)
                        if (rawSize < 0L) {
                            throw SdkmanArchiveException("Negative TAR entry size encountered.")
                        }

                        // Metadata headers always use rawSize from their own header, never PAX size.
                        when (typeFlag) {
                            'L', 'K', 'x', 'g' -> {
                                consecutiveMetaHeaders += 1
                                if (consecutiveMetaHeaders > MAX_CONSECUTIVE_TAR_META_HEADERS) {
                                    throw SdkmanArchiveException(
                                        "Archive exceeded maximum consecutive TAR metadata header limit " +
                                            "($MAX_CONSECUTIVE_TAR_META_HEADERS).",
                                    )
                                }
                                val metaPadding = tarPaddingFor(rawSize)
                                chargeDecompressedBytes(rawSize)
                                chargeDecompressedBytes(metaPadding)
                                val payload = readBoundedMetaPayload(gzip, rawSize)
                                skipExactBytes(gzip, metaPadding)
                                when (typeFlag) {
                                    'L' -> {
                                        nextGnuLongName = decodeGnuLongString(payload)
                                    }

                                    'K' -> {
                                        nextGnuLongLink = decodeGnuLongString(payload)
                                    }

                                    'x' -> {
                                        val parsed = parsePaxHeaders(payload)
                                        val targetMap = nextPax ?: linkedMapOf<String, ByteArray?>().also { nextPax = it }
                                        applyNextPaxHeaders(targetMap, parsed)
                                    }

                                    'g' -> {
                                        applyGlobalPaxHeaders(globalPax, parsePaxHeaders(payload))
                                    }
                                }
                                continue
                            }
                        }
                        consecutiveMetaHeaders = 0

                        val paxMerged =
                            if (globalPax.isEmpty() && nextPax == null) {
                                emptyMap()
                            } else {
                                linkedMapOf<String, ByteArray>().apply {
                                    putAll(globalPax)
                                    nextPax?.forEach { (key, value) ->
                                        if (value == null) {
                                            remove(key)
                                        } else {
                                            this[key] = value
                                        }
                                    }
                                }
                            }
                        val paxSizeBytes = paxMerged["size"]
                        val effectiveSize =
                            if (paxSizeBytes != null) {
                                parsePaxSize(String(paxSizeBytes, StandardCharsets.UTF_8))
                            } else {
                                rawSize
                            }

                        val rawName =
                            nextGnuLongName
                                ?: paxMerged["path"]?.let { String(it, StandardCharsets.UTF_8) }
                                ?: parseTarPath(header)
                        val rawLink =
                            nextGnuLongLink
                                ?: paxMerged["linkpath"]?.let { String(it, StandardCharsets.UTF_8) }
                                ?: parseTarString(header, 157, 100)
                        val mode = parseTarNumber(header, 100, 8).toInt() and 0xFFFF

                        nextGnuLongName = null
                        nextGnuLongLink = null
                        nextPax = null

                        val entryPadding = tarPaddingFor(effectiveSize)
                        chargeDecompressedBytes(effectiveSize)
                        chargeDecompressedBytes(entryPadding)

                        if (typeFlag == 'V') {
                            // Benign non-filesystem TAR volume header; skip bounded by maxUncompressedBytes.
                            skipExactBytes(gzip, effectiveSize)
                            skipExactBytes(gzip, entryPadding)
                            continue
                        }
                        val isFilesystemType =
                            typeFlag == '5' ||
                                typeFlag == '2' ||
                                typeFlag == '1' ||
                                typeFlag == '0' ||
                                typeFlag == '\u0000' ||
                                typeFlag == '7'
                        if (!isFilesystemType) {
                            val typeLabel =
                                if (typeFlag in ' '..'~') {
                                    "'$typeFlag'"
                                } else {
                                    "0x${(typeFlag.code and 0xFF).toString(16)}"
                                }
                            throw SdkmanArchiveException("Unsupported TAR entry type $typeLabel: $rawName")
                        }

                        if (rawName.isEmpty()) {
                            throw SdkmanArchiveException("TAR entry has an empty name.")
                        }
                        val isDirectory =
                            typeFlag == '5' ||
                                (
                                    (typeFlag == '0' || typeFlag == '\u0000') && rawName.replace('\\', '/').endsWith("/") &&
                                        effectiveSize == 0L
                                )
                        val target = resolveSafeEntryPath(canonicalDest, rawName)
                        if (target == canonicalDest) {
                            if (isDirectory) {
                                skipExactBytes(gzip, effectiveSize)
                                skipExactBytes(gzip, entryPadding)
                                continue
                            }
                            throw SdkmanArchiveException("TAR non-directory entry resolves to extraction root: $rawName")
                        }

                        entries += 1
                        if (entries > limits.maxEntries) {
                            throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                        }

                        when {
                            isDirectory -> {
                                ensureSafeParentDirectories(canonicalDest, target)
                                if (Files.isSymbolicLink(target) ||
                                    (
                                        Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                                            !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
                                    )
                                ) {
                                    throw SdkmanArchiveException("TAR directory entry collides with non-directory: $rawName")
                                }
                                Files.createDirectories(target)
                                applyPosixPermissions(target, mode, isDirectory = true, relativePath = rawName)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            typeFlag == '2' -> {
                                createSafeInternalSymlink(canonicalDest, target, rawLink)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            typeFlag == '1' -> {
                                if (rawLink.isEmpty()) {
                                    throw SdkmanArchiveException("TAR hardlink target is empty: $rawName")
                                }
                                val linkTargetPath = resolveSafeEntryPath(canonicalDest, rawLink)
                                if (linkTargetPath == canonicalDest) {
                                    throw SdkmanArchiveException("TAR hardlink target resolves to extraction root: $rawName -> $rawLink")
                                }
                                ensureSafeParentDirectories(canonicalDest, linkTargetPath.parent, createMissing = false)
                                if (!Files.isRegularFile(linkTargetPath, LinkOption.NOFOLLOW_LINKS)) {
                                    throw SdkmanArchiveException(
                                        "TAR hardlink target is missing or not a regular file: $rawName -> $rawLink",
                                    )
                                }
                                val realLinkTarget = linkTargetPath.toRealPath()
                                if (realLinkTarget != linkTargetPath || !realLinkTarget.startsWith(canonicalDest)) {
                                    throw SdkmanArchiveException("TAR hardlink target escaped extraction root: $rawName -> $rawLink")
                                }
                                ensureSafeParentDirectories(canonicalDest, target.parent)
                                if (target == realLinkTarget) {
                                    throw SdkmanArchiveException("TAR hardlink entry cannot link to itself: $rawName")
                                }
                                if (Files.isSymbolicLink(target) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                                    throw SdkmanArchiveException("TAR hardlink entry collides with symlink or directory: $rawName")
                                }
                                Files.deleteIfExists(target)
                                Files.createLink(target, realLinkTarget)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            typeFlag == '0' || typeFlag == '\u0000' || typeFlag == '7' -> {
                                ensureSafeParentDirectories(canonicalDest, target.parent)
                                if (Files.isSymbolicLink(target) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                                    throw SdkmanArchiveException("TAR file entry collides with symlink or directory: $rawName")
                                }
                                Files.deleteIfExists(target)
                                copyExactBytes(gzip, target, effectiveSize)
                                applyPosixPermissions(target, mode, isDirectory = false, relativePath = rawName)
                            }
                        }
                        skipExactBytes(gzip, entryPadding)
                    }
                }
            }
        } catch (exception: SdkmanArchiveException) {
            throw exception
        } catch (exception: IOException) {
            throw SdkmanArchiveException("Corrupt or unreadable TAR.GZ archive: ${exception.message ?: "I/O error"}", exception)
        } catch (exception: IllegalArgumentException) {
            throw SdkmanArchiveException("Invalid TAR.GZ entry metadata: ${exception.message ?: "invalid data"}", exception)
        }

        if (entries == 0) {
            throw SdkmanArchiveException("TAR.GZ archive is empty.")
        }
        return ExtractionSummary(entryCount = entries, uncompressedBytes = totalBytes)
    }

    private fun resolveSafeEntryPath(
        canonicalDest: Path,
        rawName: String,
    ): Path {
        if (rawName.isEmpty()) {
            throw SdkmanArchiveException("Archive entry has an empty name.")
        }
        if ('\u0000' in rawName) {
            throw SdkmanArchiveException("Archive entry contains NUL byte.")
        }
        val normalizedSlashes = rawName.replace('\\', '/')
        if (normalizedSlashes.startsWith("/") || hasWindowsDrivePrefix(normalizedSlashes)) {
            throw SdkmanArchiveException("Archive entry uses an absolute path: $rawName")
        }
        val cleaned = normalizedSlashes.trimStart('/').trimEnd('/')
        if (cleaned.isEmpty()) {
            return canonicalDest
        }
        val segments = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw SdkmanArchiveException("Archive entry escapes extraction root via '..': $rawName")
        }
        var resolved = canonicalDest
        for (segment in segments) {
            resolved = resolveSegment(resolved, segment)
        }
        val normalized = resolved.normalize()
        if (!normalized.startsWith(canonicalDest)) {
            throw SdkmanArchiveException("Archive entry escapes extraction root: $rawName")
        }
        return normalized
    }

    private fun ensureSafeParentDirectories(
        canonicalDest: Path,
        directory: Path?,
        createMissing: Boolean = true,
    ) {
        if (directory == null || directory == canonicalDest) return
        val normalized = directory.toAbsolutePath().normalize()
        if (!normalized.startsWith(canonicalDest)) {
            throw SdkmanArchiveException("Archive parent directory escaped extraction root: $directory")
        }
        val relative = canonicalDest.relativize(normalized)
        var current = canonicalDest
        for (part in relative) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw SdkmanArchiveException("Refusing to traverse symlink parent during archive extraction: $part")
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw SdkmanArchiveException("Archive parent path is not a directory: $part")
                }
            } else if (createMissing) {
                Files.createDirectory(current)
            } else {
                throw SdkmanArchiveException("Expected parent directory does not exist: $part")
            }
        }
    }

    private fun createSafeInternalSymlink(
        canonicalDest: Path,
        linkLocation: Path,
        rawLinkTarget: String,
    ) {
        if (linkLocation == canonicalDest) {
            throw SdkmanArchiveException("Refusing archive symlink targeting extraction root itself.")
        }
        if (rawLinkTarget.isEmpty() || rawLinkTarget.length > limits.maxSymlinkTargetLength || '\u0000' in rawLinkTarget) {
            throw SdkmanArchiveException("Archive symlink target is empty or invalid.")
        }
        val normalizedTarget = rawLinkTarget.replace('\\', '/')
        if (normalizedTarget.startsWith("/") || hasWindowsDrivePrefix(normalizedTarget)) {
            throw SdkmanArchiveException("Refusing absolute symlink target inside archive: $rawLinkTarget")
        }
        val parentDir = linkLocation.parent ?: canonicalDest
        ensureSafeParentDirectories(canonicalDest, parentDir)
        val resolvedTarget = parentDir.resolve(normalizedTarget).normalize()
        if (!resolvedTarget.startsWith(canonicalDest)) {
            throw SdkmanArchiveException("Refusing escaping symlink target inside archive: $rawLinkTarget")
        }
        if (Files.isDirectory(linkLocation, LinkOption.NOFOLLOW_LINKS)) {
            throw SdkmanArchiveException("Archive symlink entry collides with directory: $linkLocation")
        }
        if (Files.exists(linkLocation, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(linkLocation)) {
            Files.delete(linkLocation)
        }
        Files.createSymbolicLink(linkLocation, Path.of(normalizedTarget))
    }

    private suspend fun copyBounded(
        input: InputStream,
        target: Path,
        remainingLimit: Long,
        expectedCrc: Long = -1L,
        expectedSize: Long = -1L,
        entryName: String = target.fileName?.toString().orEmpty(),
    ): Long {
        if (remainingLimit < 0L) {
            throw SdkmanArchiveException(
                "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
            )
        }
        val crc = CRC32()
        var written = 0L
        Files
            .newOutputStream(
                target,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            ).use { out ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    written += read
                    if (written > remainingLimit) {
                        throw SdkmanArchiveException(
                            "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
                        )
                    }
                    crc.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
        try {
            verifyZipEntryIntegrity(entryName, written, crc.value, expectedSize, expectedCrc)
        } catch (exception: SdkmanArchiveException) {
            runCatching { Files.deleteIfExists(target) }
            throw exception
        }
        return written
    }

    private suspend fun copyExactBytes(
        input: InputStream,
        target: Path,
        expectedBytes: Long,
    ): Long {
        var remaining = expectedBytes
        Files
            .newOutputStream(
                target,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            ).use { out ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (remaining > 0L) {
                    currentCoroutineContext().ensureActive()
                    val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read < 0) {
                        throw SdkmanArchiveException("Truncated TAR entry payload.")
                    }
                    out.write(buffer, 0, read)
                    remaining -= read
                }
            }
        return expectedBytes
    }

    private suspend fun readSymlinkTargetBytes(
        input: InputStream,
        maxLength: Int,
        remainingByteLimit: Long,
        expectedCrc: Long = -1L,
        expectedSize: Long = -1L,
        entryName: String = "",
    ): SymlinkTargetRead {
        val output = ByteArrayOutputStream()
        val crc = CRC32()
        val buffer = ByteArray(512)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxLength.toLong()) {
                throw SdkmanArchiveException("ZIP symlink target exceeded maximum length ($maxLength).")
            }
            if (total > remainingByteLimit) {
                throw SdkmanArchiveException(
                    "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
                )
            }
            crc.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
        verifyZipEntryIntegrity(entryName, total, crc.value, expectedSize, expectedCrc)
        return SymlinkTargetRead(value = output.toString(StandardCharsets.UTF_8), byteCount = total)
    }

    private fun verifyZipEntryIntegrity(
        entryName: String,
        bytesRead: Long,
        actualCrc: Long,
        expectedSize: Long,
        expectedCrc: Long,
    ) {
        if (expectedSize >= 0L && bytesRead != expectedSize) {
            throw SdkmanArchiveException(
                "ZIP entry size mismatch for '$entryName': expected $expectedSize bytes, read $bytesRead.",
            )
        }
        if (expectedCrc >= 0L && actualCrc != expectedCrc) {
            throw SdkmanArchiveException(
                "ZIP entry CRC32 mismatch for '$entryName': expected 0x${expectedCrc.toString(16)}, got 0x${actualCrc.toString(16)}.",
            )
        }
    }

    private suspend fun drainRemainingGzip(
        input: InputStream,
        chargeDecompressedBytes: (Long) -> Unit,
    ) {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            chargeDecompressedBytes(read.toLong())
        }
    }

    private fun applyPosixPermissions(
        path: Path,
        rawUnixMode: Int?,
        isDirectory: Boolean,
        relativePath: String,
    ) {
        val permBits = rawUnixMode?.let { it and 0x1FF } ?: 0
        val permissions =
            if (permBits != 0) {
                posixPermissionsFromMode(permBits, isDirectory)
            } else if (!isDirectory && isLikelyExecutablePath(relativePath)) {
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE,
                )
            } else {
                return
            }
        runCatching { Files.setPosixFilePermissions(path, permissions) }
    }

    private fun posixPermissionsFromMode(
        modeBits: Int,
        isDirectory: Boolean,
    ): Set<PosixFilePermission> {
        val result = linkedSetOf<PosixFilePermission>()
        if (modeBits and 0b100_000_000 != 0) result += PosixFilePermission.OWNER_READ
        if (modeBits and 0b010_000_000 != 0) result += PosixFilePermission.OWNER_WRITE
        if (modeBits and 0b001_000_000 != 0) result += PosixFilePermission.OWNER_EXECUTE
        if (modeBits and 0b000_100_000 != 0) result += PosixFilePermission.GROUP_READ
        if (modeBits and 0b000_001_000 != 0) result += PosixFilePermission.GROUP_EXECUTE
        if (modeBits and 0b000_000_100 != 0) result += PosixFilePermission.OTHERS_READ
        if (modeBits and 0b000_000_001 != 0) result += PosixFilePermission.OTHERS_EXECUTE
        // Keep extracted entries readable/writable by the owning user so cleanup & normalization work reliably,
        // and mask out group/world write bits so upstream 0777/0666 archives cannot bypass process umask.
        result += PosixFilePermission.OWNER_READ
        result += PosixFilePermission.OWNER_WRITE
        if (isDirectory) result += PosixFilePermission.OWNER_EXECUTE
        return result
    }

    private fun isLikelyExecutablePath(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/')
        return "/bin/" in normalized || normalized.startsWith("bin/") || normalized.endsWith(".sh")
    }

    private fun readFully(
        channel: FileChannel,
        buffer: ByteBuffer,
        position: Long,
    ) {
        var pos = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, pos)
            if (read < 0) {
                throw SdkmanArchiveException("Unexpected EOF while reading ZIP structure.")
            }
            pos += read
        }
    }

    private suspend fun readZipCentralDirectoryEntries(archive: Path): List<ZipCentralDirEntry> {
        try {
            FileChannel.open(archive, StandardOpenOption.READ).use { channel ->
                val fileSize = channel.size()
                if (fileSize < ZIP_EOCD_MIN_SIZE) {
                    throw SdkmanArchiveException("Corrupt ZIP archive: file is smaller than EOCD record.")
                }
                val searchLen = minOf(fileSize, ZIP_EOCD_MAX_SEARCH.toLong()).toInt()
                val tailStart = fileSize - searchLen
                val tailBuf = ByteBuffer.allocate(searchLen).order(ByteOrder.LITTLE_ENDIAN)
                readFully(channel, tailBuf, tailStart)
                val tail = tailBuf.array()

                var eocdOffset = -1
                for (i in searchLen - ZIP_EOCD_MIN_SIZE downTo 0) {
                    if (tail[i] == 0x50.toByte() &&
                        tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() &&
                        tail[i + 3] == 0x06.toByte()
                    ) {
                        val commentLen = tailBuf.getShort(i + 20).toInt() and 0xFFFF
                        if (i + ZIP_EOCD_MIN_SIZE + commentLen == searchLen) {
                            eocdOffset = i
                            break
                        }
                    }
                }
                if (eocdOffset < 0) {
                    throw SdkmanArchiveException("Corrupt ZIP archive: End of Central Directory not found.")
                }

                val eocdFileOffset = tailStart + eocdOffset
                val diskNumber = tailBuf.getShort(eocdOffset + 4).toInt() and 0xFFFF
                val cdStartDisk = tailBuf.getShort(eocdOffset + 6).toInt() and 0xFFFF
                val entriesOnDisk32 = tailBuf.getShort(eocdOffset + 8).toInt() and 0xFFFF
                val totalEntries32 = tailBuf.getShort(eocdOffset + 10).toInt() and 0xFFFF
                val cdSize32 = tailBuf.getInt(eocdOffset + 12).toLong() and 0xFFFFFFFFL
                val cdOffset32 = tailBuf.getInt(eocdOffset + 16).toLong() and 0xFFFFFFFFL

                val requiresZip64 =
                    diskNumber == 0xFFFF ||
                        cdStartDisk == 0xFFFF ||
                        entriesOnDisk32 == 0xFFFF ||
                        totalEntries32 == 0xFFFF ||
                        cdSize32 == 0xFFFFFFFFL ||
                        cdOffset32 == 0xFFFFFFFFL

                val cdLocator =
                    resolveZipCentralDirectoryLocator(
                        channel = channel,
                        eocdFileOffset = eocdFileOffset,
                        diskNumber = diskNumber,
                        cdStartDisk = cdStartDisk,
                        entriesOnDisk32 = entriesOnDisk32,
                        totalEntries32 = totalEntries32,
                        cdSize32 = cdSize32,
                        cdOffset32 = cdOffset32,
                        requiresZip64 = requiresZip64,
                    )

                if (cdLocator.totalEntries == 0L || cdLocator.cdSize == 0L) {
                    throw SdkmanArchiveException("ZIP archive is empty.")
                }
                if (cdLocator.totalEntries > limits.maxEntries.toLong()) {
                    throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                }
                if (cdLocator.cdSize < 0L ||
                    cdLocator.cdSize > MAX_ZIP_CD_BYTES ||
                    cdLocator.cdOffset < 0L ||
                    cdLocator.cdEndOffset < 0L ||
                    cdLocator.cdEndOffset > fileSize ||
                    cdLocator.cdOffset > cdLocator.cdEndOffset ||
                    cdLocator.cdSize != cdLocator.cdEndOffset - cdLocator.cdOffset
                ) {
                    throw SdkmanArchiveException("Corrupt ZIP Central Directory bounds.")
                }

                val cdBuf = ByteBuffer.allocate(cdLocator.cdSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                readFully(channel, cdBuf, cdLocator.cdOffset)
                val cdBytes = cdBuf.array()
                val cdLimit = cdBytes.size

                val entries = ArrayList<ZipCentralDirEntry>(cdLocator.totalEntries.toInt())
                val lfhHeaderBuf = ByteBuffer.allocate(ZIP_LFH_FIXED_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                var pos = 0
                while (pos < cdLimit) {
                    currentCoroutineContext().ensureActive()
                    if (pos + ZIP_CEN_FIXED_SIZE > cdLimit) {
                        throw SdkmanArchiveException("Truncated ZIP Central Directory entry header.")
                    }
                    if (cdBuf.getInt(pos) != ZIP_CEN_SIGNATURE) {
                        throw SdkmanArchiveException("Invalid ZIP Central Directory entry signature.")
                    }
                    val versionMadeBy = cdBuf.getShort(pos + 4).toInt() and 0xFFFF
                    val hostOs = versionMadeBy ushr 8
                    val compressedSize32 = cdBuf.getInt(pos + 20).toLong() and 0xFFFFFFFFL
                    val uncompressedSize32 = cdBuf.getInt(pos + 24).toLong() and 0xFFFFFFFFL
                    val nameLen = cdBuf.getShort(pos + 28).toInt() and 0xFFFF
                    val extraLen = cdBuf.getShort(pos + 30).toInt() and 0xFFFF
                    val commentLen = cdBuf.getShort(pos + 32).toInt() and 0xFFFF
                    val externalAttr = cdBuf.getInt(pos + 38)
                    val localHeaderOffset32 = cdBuf.getInt(pos + 42).toLong() and 0xFFFFFFFFL
                    val entryEnd = pos + ZIP_CEN_FIXED_SIZE + nameLen + extraLen + commentLen
                    if (entryEnd > cdLimit) {
                        throw SdkmanArchiveException("Truncated ZIP Central Directory entry payload.")
                    }
                    val nameOffset = pos + ZIP_CEN_FIXED_SIZE
                    val name = String(cdBytes, nameOffset, nameLen, StandardCharsets.UTF_8)
                    val localHeaderOffset =
                        resolveZipLocalHeaderOffset(
                            cdBuf = cdBuf,
                            extraStart = nameOffset + nameLen,
                            extraLen = extraLen,
                            uncompressedSize32 = uncompressedSize32,
                            compressedSize32 = compressedSize32,
                            localHeaderOffset32 = localHeaderOffset32,
                        )
                    verifyZipLocalHeaderFilename(
                        channel = channel,
                        fileSize = fileSize,
                        lfhHeaderBuf = lfhHeaderBuf,
                        localHeaderOffset = localHeaderOffset,
                        cdBytes = cdBytes,
                        cdNameOffset = nameOffset,
                        cdNameLen = nameLen,
                        entryName = name,
                    )
                    val unixMode =
                        if (hostOs == ZIP_HOST_UNIX || hostOs == ZIP_HOST_OSX) {
                            val mode = (externalAttr ushr 16) and 0xFFFF
                            if (mode != 0) mode else null
                        } else {
                            null
                        }
                    entries += ZipCentralDirEntry(rawName = name, unixMode = unixMode)
                    if (entries.size.toLong() > limits.maxEntries.toLong()) {
                        throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                    }
                    pos = entryEnd
                }
                if (pos != cdLimit || entries.size.toLong() != cdLocator.totalEntries) {
                    throw SdkmanArchiveException("Corrupt ZIP Central Directory: entry count mismatch.")
                }
                return entries
            }
        } catch (exception: SdkmanArchiveException) {
            throw exception
        } catch (exception: IOException) {
            throw SdkmanArchiveException("Corrupt or unreadable ZIP archive: ${exception.message ?: "I/O error"}", exception)
        }
    }

    private fun resolveZipCentralDirectoryLocator(
        channel: FileChannel,
        eocdFileOffset: Long,
        diskNumber: Int,
        cdStartDisk: Int,
        entriesOnDisk32: Int,
        totalEntries32: Int,
        cdSize32: Long,
        cdOffset32: Long,
        requiresZip64: Boolean,
    ): ZipCentralDirLocator {
        val locatorOffset = eocdFileOffset - ZIP64_LOCATOR_SIZE
        val canHaveZip64Locator =
            locatorOffset >= ZIP64_EOCD_MIN_SIZE &&
                (requiresZip64 || (cdOffset32 + cdSize32 <= locatorOffset - ZIP64_EOCD_MIN_SIZE))
        if (canHaveZip64Locator) {
            val locatorBuf = ByteBuffer.allocate(ZIP64_LOCATOR_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            readFully(channel, locatorBuf, locatorOffset)
            if (locatorBuf.getInt(0) == ZIP64_LOCATOR_SIGNATURE) {
                val zip64EocdDisk = locatorBuf.getInt(4)
                val zip64EocdOffset = locatorBuf.getLong(8)
                val totalDisks = locatorBuf.getInt(16)
                if (zip64EocdDisk != 0 || (totalDisks != 0 && totalDisks != 1)) {
                    throw SdkmanArchiveException("Multi-disk ZIP64 archive is not supported.")
                }
                if (zip64EocdOffset < 0L || zip64EocdOffset > locatorOffset - ZIP64_EOCD_MIN_SIZE) {
                    throw SdkmanArchiveException("Corrupt ZIP64 EOCD offset.")
                }
                val zip64Buf = ByteBuffer.allocate(ZIP64_EOCD_MIN_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                readFully(channel, zip64Buf, zip64EocdOffset)
                if (zip64Buf.getInt(0) != ZIP64_EOCD_SIGNATURE) {
                    throw SdkmanArchiveException("Corrupt ZIP64 EOCD signature.")
                }
                val recordSize = zip64Buf.getLong(4)
                if (recordSize < ZIP64_EOCD_MIN_RECORD_SIZE ||
                    recordSize != locatorOffset - zip64EocdOffset - ZIP64_EOCD_HEADER_PREFIX_SIZE
                ) {
                    throw SdkmanArchiveException("Corrupt ZIP64 EOCD record size.")
                }
                val z64DiskNumber = zip64Buf.getInt(16)
                val z64CdStartDisk = zip64Buf.getInt(20)
                val z64EntriesOnDisk = zip64Buf.getLong(24)
                val z64TotalEntries = zip64Buf.getLong(32)
                val z64CdSize = zip64Buf.getLong(40)
                val z64CdOffset = zip64Buf.getLong(48)
                if (z64DiskNumber != 0 || z64CdStartDisk != 0 || z64EntriesOnDisk != z64TotalEntries || z64TotalEntries < 0L) {
                    throw SdkmanArchiveException("Multi-disk or inconsistent ZIP64 archive is not supported.")
                }
                if (z64CdSize < 0L || z64CdOffset < 0L) {
                    throw SdkmanArchiveException("Corrupt ZIP64 Central Directory bounds.")
                }
                if ((diskNumber != 0xFFFF && diskNumber != z64DiskNumber) ||
                    (cdStartDisk != 0xFFFF && cdStartDisk != z64CdStartDisk) ||
                    (entriesOnDisk32 != 0xFFFF && entriesOnDisk32.toLong() != z64EntriesOnDisk) ||
                    (totalEntries32 != 0xFFFF && totalEntries32.toLong() != z64TotalEntries) ||
                    (cdSize32 != 0xFFFFFFFFL && cdSize32 != z64CdSize) ||
                    (cdOffset32 != 0xFFFFFFFFL && cdOffset32 != z64CdOffset)
                ) {
                    throw SdkmanArchiveException("Inconsistent 32-bit and ZIP64 EOCD fields.")
                }
                return ZipCentralDirLocator(
                    totalEntries = z64TotalEntries,
                    cdSize = z64CdSize,
                    cdOffset = z64CdOffset,
                    cdEndOffset = zip64EocdOffset,
                )
            }
        }
        if (requiresZip64) {
            throw SdkmanArchiveException("ZIP64 sentinel values present without a valid ZIP64 EOCD Locator.")
        }
        if (diskNumber != 0 || cdStartDisk != 0 || entriesOnDisk32 != totalEntries32) {
            throw SdkmanArchiveException("Multi-disk or inconsistent ZIP archive is not supported.")
        }
        return ZipCentralDirLocator(
            totalEntries = totalEntries32.toLong(),
            cdSize = cdSize32,
            cdOffset = cdOffset32,
            cdEndOffset = eocdFileOffset,
        )
    }

    private fun resolveZipLocalHeaderOffset(
        cdBuf: ByteBuffer,
        extraStart: Int,
        extraLen: Int,
        uncompressedSize32: Long,
        compressedSize32: Long,
        localHeaderOffset32: Long,
    ): Long {
        if (localHeaderOffset32 != 0xFFFFFFFFL) {
            return localHeaderOffset32
        }
        val extraEnd = extraStart + extraLen
        var cursor = extraStart
        while (cursor + 4 <= extraEnd) {
            val headerId = cdBuf.getShort(cursor).toInt() and 0xFFFF
            val dataSize = cdBuf.getShort(cursor + 2).toInt() and 0xFFFF
            val dataStart = cursor + 4
            if (dataStart + dataSize > extraEnd) {
                throw SdkmanArchiveException("Truncated ZIP extra field while resolving ZIP64 local header offset.")
            }
            if (headerId == ZIP64_EXTRA_FIELD_ID) {
                var offsetPos = dataStart
                if (uncompressedSize32 == 0xFFFFFFFFL) offsetPos += 8
                if (compressedSize32 == 0xFFFFFFFFL) offsetPos += 8
                if (offsetPos + 8 > dataStart + dataSize) {
                    throw SdkmanArchiveException("Truncated ZIP64 extra field for local header offset.")
                }
                return cdBuf.getLong(offsetPos)
            }
            cursor = dataStart + dataSize
        }
        throw SdkmanArchiveException("Missing ZIP64 extra field for local header offset.")
    }

    private fun verifyZipLocalHeaderFilename(
        channel: FileChannel,
        fileSize: Long,
        lfhHeaderBuf: ByteBuffer,
        localHeaderOffset: Long,
        cdBytes: ByteArray,
        cdNameOffset: Int,
        cdNameLen: Int,
        entryName: String,
    ) {
        if (localHeaderOffset < 0L || localHeaderOffset > fileSize - ZIP_LFH_FIXED_SIZE) {
            throw SdkmanArchiveException("Corrupt ZIP Local File Header offset for '$entryName'.")
        }
        lfhHeaderBuf.clear()
        readFully(channel, lfhHeaderBuf, localHeaderOffset)
        if (lfhHeaderBuf.getInt(0) != ZIP_LFH_SIGNATURE) {
            throw SdkmanArchiveException("Invalid ZIP Local File Header signature for '$entryName'.")
        }
        val lfhNameLen = lfhHeaderBuf.getShort(26).toInt() and 0xFFFF
        if (lfhNameLen != cdNameLen) {
            throw SdkmanArchiveException("ZIP Local File Header filename does not match Central Directory for '$entryName'.")
        }
        val lfhNameOffset = localHeaderOffset + ZIP_LFH_FIXED_SIZE
        if (lfhNameOffset > fileSize - lfhNameLen) {
            throw SdkmanArchiveException("Truncated ZIP Local File Header filename for '$entryName'.")
        }
        if (lfhNameLen == 0) return
        val lfhNameBuf = ByteBuffer.allocate(lfhNameLen)
        readFully(channel, lfhNameBuf, lfhNameOffset)
        val lfhNameBytes = lfhNameBuf.array()
        for (i in 0 until lfhNameLen) {
            if (lfhNameBytes[i] != cdBytes[cdNameOffset + i]) {
                throw SdkmanArchiveException("ZIP Local File Header filename does not match Central Directory for '$entryName'.")
            }
        }
    }

    private suspend fun readTarBlockOrEof(
        input: InputStream,
        block: ByteArray,
    ): TarBlockStatus {
        var offset = 0
        while (offset < TAR_BLOCK_SIZE) {
            currentCoroutineContext().ensureActive()
            val read = input.read(block, offset, TAR_BLOCK_SIZE - offset)
            if (read < 0) {
                if (offset == 0) return TarBlockStatus.Eof
                throw EOFException("Truncated TAR header block.")
            }
            offset += read
        }
        return TarBlockStatus.Block
    }

    private fun isZeroBlock(block: ByteArray): Boolean = block.all { it == 0.toByte() }

    private fun verifyTarChecksum(header: ByteArray) {
        val stored = parseTarNumber(header, 148, 8)
        var unsignedSum = 0L
        var signedSum = 0L
        for (i in 0 until TAR_BLOCK_SIZE) {
            val b = if (i in 148 until 156) ' '.code.toByte() else header[i]
            unsignedSum += (b.toInt() and 0xFF)
            signedSum += b.toInt()
        }
        if (stored != unsignedSum && stored != signedSum) {
            throw SdkmanArchiveException("Invalid TAR header checksum.")
        }
    }

    private fun isUstarMagic(header: ByteArray): Boolean =
        header[257] == 'u'.code.toByte() &&
            header[258] == 's'.code.toByte() &&
            header[259] == 't'.code.toByte() &&
            header[260] == 'a'.code.toByte() &&
            header[261] == 'r'.code.toByte() &&
            header[262] == 0.toByte()

    private fun parseTarPath(header: ByteArray): String {
        val name = parseTarString(header, 0, 100)
        if (!isUstarMagic(header)) {
            return name
        }
        val prefix = parseTarString(header, 345, 155)
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun parseTarString(
        header: ByteArray,
        offset: Int,
        length: Int,
    ): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end] != 0.toByte()) {
            end += 1
        }
        return String(header, offset, end - offset, StandardCharsets.UTF_8)
    }

    private fun parseTarNumber(
        header: ByteArray,
        offset: Int,
        length: Int,
    ): Long {
        val first = header[offset].toInt() and 0xFF
        if (first and 0x80 != 0) {
            // GNU base-256 binary encoding (two's complement; bit 6 of first byte is sign)
            val negative = (first and 0x40) != 0
            if (length > 8) {
                val expectedFirstPayload = if (negative) 0x7F else 0x00
                val expectedFillByte = if (negative) 0xFF else 0x00
                if ((first and 0x7F) != expectedFirstPayload) {
                    throw SdkmanArchiveException("TAR base-256 numeric field overflows signed 64-bit integer.")
                }
                val msbIndex = offset + length - 8
                for (i in offset + 1 until msbIndex) {
                    if ((header[i].toInt() and 0xFF) != expectedFillByte) {
                        throw SdkmanArchiveException("TAR base-256 numeric field overflows signed 64-bit integer.")
                    }
                }
                val msb = header[msbIndex].toInt() and 0xFF
                if (negative != ((msb and 0x80) != 0)) {
                    throw SdkmanArchiveException("TAR base-256 numeric field overflows signed 64-bit integer.")
                }
                var value = 0L
                for (i in msbIndex until offset + length) {
                    value = (value shl 8) or (header[i].toInt() and 0xFF).toLong()
                }
                return value
            }
            var value = if (negative) -1L else 0L
            value = (value shl 7) or (first and 0x7F).toLong()
            for (i in 1 until length) {
                value = (value shl 8) or (header[offset + i].toInt() and 0xFF).toLong()
            }
            return value
        }
        val raw = parseTarString(header, offset, length).trim()
        if (raw.isEmpty()) return 0L
        if (raw.any { it !in '0'..'7' }) {
            throw SdkmanArchiveException("Malformed octal number in TAR header: $raw")
        }
        return raw.toLongOrNull(8)
            ?: throw SdkmanArchiveException("Malformed octal number in TAR header: $raw")
    }

    private fun parsePaxSize(raw: String): Long {
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
            throw SdkmanArchiveException("Malformed PAX size value: $raw")
        }
        val parsed =
            raw.toLongOrNull()
                ?: throw SdkmanArchiveException("PAX size value out of range: $raw")
        if (parsed < 0L) {
            throw SdkmanArchiveException("Negative PAX entry size encountered.")
        }
        return parsed
    }

    private suspend fun readBoundedMetaPayload(
        input: InputStream,
        size: Long,
    ): ByteArray {
        if (size > MAX_TAR_META_BYTES) {
            throw SdkmanArchiveException("TAR metadata header exceeded safety limit ($MAX_TAR_META_BYTES bytes).")
        }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            val toRead = minOf(bytes.size - offset, STREAM_BUFFER_SIZE)
            val read = input.read(bytes, offset, toRead)
            if (read < 0) throw SdkmanArchiveException("Truncated TAR metadata entry.")
            offset += read
        }
        return bytes
    }

    private fun decodeGnuLongString(payload: ByteArray): String = String(payload, StandardCharsets.UTF_8).trimEnd('\u0000')

    /**
     * Parses POSIX PAX records directly from raw [bytes] without UTF-8 String round-tripping so
     * binary values (such as `LIBARCHIVE.xattr.*` or `SCHILY.xattr.*`) never corrupt record byte
     * offsets. Validates framing and total key/byte budgets across all records, then retains only
     * supported keys (`path`, `linkpath`, `size`) and their `null` deletion markers (`key=\n`).
     */
    private fun parsePaxHeaders(bytes: ByteArray): Map<String, ByteArray?> {
        val result = linkedMapOf<String, ByteArray?>()
        var pos = 0
        var recordCount = 0
        var totalRecordBytes = 0L
        while (pos < bytes.size) {
            recordCount += 1
            if (recordCount > MAX_PAX_KEYS) {
                throw SdkmanArchiveException("TAR PAX headers exceeded maximum key limit ($MAX_PAX_KEYS).")
            }
            val space = bytes.indexOfByte(' '.code.toByte(), pos, bytes.size)
            if (space <= pos) {
                throw SdkmanArchiveException("Malformed PAX header record: missing length delimiter.")
            }
            val lenStr = String(bytes, pos, space - pos, StandardCharsets.US_ASCII)
            if (lenStr.any { it !in '0'..'9' }) {
                throw SdkmanArchiveException("Malformed PAX header record length: $lenStr")
            }
            val recordLen =
                lenStr.toIntOrNull()
                    ?: throw SdkmanArchiveException("PAX header record length out of range: $lenStr")
            if (recordLen <= (space - pos) + 1 || recordLen > bytes.size - pos) {
                throw SdkmanArchiveException("Malformed PAX header record length ($recordLen).")
            }
            val recordEnd = pos + recordLen
            if (bytes[recordEnd - 1] != '\n'.code.toByte()) {
                throw SdkmanArchiveException("Malformed PAX header record: missing trailing newline.")
            }
            val bodyStart = space + 1
            val bodyEnd = recordEnd - 1
            val eq = bytes.indexOfByte('='.code.toByte(), bodyStart, bodyEnd)
            if (eq <= bodyStart) {
                throw SdkmanArchiveException("Malformed PAX header record: missing key=value separator.")
            }
            val key = String(bytes, bodyStart, eq - bodyStart, StandardCharsets.UTF_8)
            val valueStart = eq + 1
            val valueLen = (bodyEnd - valueStart).toLong()
            totalRecordBytes += (eq - bodyStart).toLong() + valueLen
            if (totalRecordBytes > MAX_PAX_BYTES) {
                throw SdkmanArchiveException("TAR PAX headers exceeded maximum size limit ($MAX_PAX_BYTES bytes).")
            }
            if (key in SUPPORTED_PAX_KEYS) {
                result[key] =
                    if (valueStart == bodyEnd) {
                        null
                    } else {
                        bytes.copyOfRange(valueStart, bodyEnd)
                    }
            }
            pos = recordEnd
        }
        return result
    }

    private fun applyNextPaxHeaders(
        nextPax: MutableMap<String, ByteArray?>,
        updates: Map<String, ByteArray?>,
    ) {
        nextPax.putAll(updates)
        enforcePaxBudget(nextPax, scope = "per-entry")
    }

    private fun applyGlobalPaxHeaders(
        globalPax: MutableMap<String, ByteArray>,
        updates: Map<String, ByteArray?>,
    ) {
        for ((key, value) in updates) {
            if (value == null) {
                globalPax.remove(key)
            } else {
                globalPax[key] = value
            }
        }
        enforcePaxBudget(globalPax, scope = "global")
    }

    private fun enforcePaxBudget(
        pax: Map<String, ByteArray?>,
        scope: String,
    ) {
        if (pax.size > MAX_PAX_KEYS) {
            throw SdkmanArchiveException("TAR $scope PAX headers exceeded maximum key limit ($MAX_PAX_KEYS).")
        }
        var totalPaxBytes = 0L
        for ((key, value) in pax) {
            totalPaxBytes += key.toByteArray(StandardCharsets.UTF_8).size.toLong() + (value?.size?.toLong() ?: 0L)
            if (totalPaxBytes > MAX_PAX_BYTES) {
                throw SdkmanArchiveException("TAR $scope PAX headers exceeded maximum size limit ($MAX_PAX_BYTES bytes).")
            }
        }
    }

    private fun ByteArray.indexOfByte(
        target: Byte,
        startIndex: Int,
        endIndex: Int,
    ): Int {
        for (i in startIndex until endIndex) {
            if (this[i] == target) return i
        }
        return -1
    }

    private suspend fun skipExactBytes(
        input: InputStream,
        count: Long,
    ) {
        if (count <= 0L) return
        var remaining = count
        val buffer = ByteArray(minOf(count, STREAM_BUFFER_SIZE.toLong()).toInt())
        while (remaining > 0L) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) throw SdkmanArchiveException("Truncated TAR stream while skipping entry bytes.")
            remaining -= read
        }
    }

    private fun tarPaddingFor(size: Long): Long {
        val remainder = size % TAR_BLOCK_SIZE
        return if (remainder == 0L) 0L else TAR_BLOCK_SIZE - remainder
    }

    private data class ZipCentralDirLocator(
        val totalEntries: Long,
        val cdSize: Long,
        val cdOffset: Long,
        val cdEndOffset: Long,
    )

    private data class ZipCentralDirEntry(
        val rawName: String,
        val unixMode: Int?,
    )

    private data class SymlinkTargetRead(
        val value: String,
        val byteCount: Long,
    )

    private enum class TarBlockStatus {
        Block,
        Eof,
    }

    private companion object {
        const val STREAM_BUFFER_SIZE = 64 * 1024
        const val TAR_BLOCK_SIZE = 512
        const val MAX_TAR_META_BYTES = 1024L * 1024L
        const val MAX_TAR_HEADERS_PER_ENTRY = 4L
        const val MAX_CONSECUTIVE_TAR_META_HEADERS = 16
        const val MAX_PAX_KEYS = 256
        const val MAX_PAX_BYTES = 64L * 1024L
        val SUPPORTED_PAX_KEYS = setOf("path", "linkpath", "size")
        const val ZIP_EOCD_MIN_SIZE = 22
        const val ZIP_EOCD_MAX_SEARCH = 65535 + ZIP_EOCD_MIN_SIZE
        const val ZIP64_LOCATOR_SIGNATURE = 0x07064B50
        const val ZIP64_LOCATOR_SIZE = 20
        const val ZIP64_EOCD_SIGNATURE = 0x06064B50
        const val ZIP64_EOCD_MIN_SIZE = 56
        const val ZIP64_EOCD_MIN_RECORD_SIZE = 44L
        const val ZIP64_EOCD_HEADER_PREFIX_SIZE = 12L
        const val ZIP64_EXTRA_FIELD_ID = 0x0001
        const val ZIP_LFH_SIGNATURE = 0x04034B50
        const val ZIP_LFH_FIXED_SIZE = 30
        const val ZIP_CEN_SIGNATURE = 0x02014B50
        const val ZIP_CEN_FIXED_SIZE = 46
        const val ZIP_HOST_UNIX = 3
        const val ZIP_HOST_OSX = 19
        const val MAX_ZIP_CD_BYTES = 32L * 1024 * 1024
        const val UNIX_FILE_TYPE_MASK = 0xF000
        const val UNIX_REG_TYPE = 0x8000
        const val UNIX_SYMLINK_TYPE = 0xA000
        const val UNIX_DIR_TYPE = 0x4000
    }
}
