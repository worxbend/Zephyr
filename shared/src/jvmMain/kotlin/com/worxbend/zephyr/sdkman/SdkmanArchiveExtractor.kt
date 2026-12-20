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
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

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

internal class SdkmanArchiveExtractor(
    private val limits: ExtractionLimits = ExtractionLimits(),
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
        Files.createDirectories(normalizedDest)
        val canonicalDest = normalizedDest.toRealPath(LinkOption.NOFOLLOW_LINKS)
        return when (archiveType) {
            SdkmanArchiveType.Zip -> extractZip(archive, canonicalDest)
            SdkmanArchiveType.TarGz -> extractTarGz(archive, canonicalDest)
            else -> throw SdkmanArchiveException("Unsupported archive format '${archiveType.headerValue}'.")
        }
    }

    private suspend fun extractZip(
        archive: Path,
        canonicalDest: Path,
    ): ExtractionSummary {
        val unixModes = readZipCentralDirectoryModes(archive)
        var entries = 0
        var totalBytes = 0L

        try {
            Files.newInputStream(archive).buffered().use { raw ->
                ZipInputStream(raw, StandardCharsets.UTF_8).use { zip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zip.nextEntry ?: break
                        entries += 1
                        if (entries > limits.maxEntries) {
                            throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                        }
                        val target = resolveSafeEntryPath(canonicalDest, entry.name)
                        val unixMode = unixModes[entry.name]
                        val fileTypeBits = unixMode?.let { it and UNIX_FILE_TYPE_MASK } ?: 0
                        when {
                            fileTypeBits == UNIX_SYMLINK_TYPE -> {
                                val linkTarget = readSymlinkTargetBytes(zip, limits.maxSymlinkTargetLength)
                                createSafeInternalSymlink(canonicalDest, target, linkTarget)
                            }

                            entry.isDirectory || fileTypeBits == UNIX_DIR_TYPE -> {
                                ensureSafeParentDirectories(canonicalDest, target)
                                if (Files.isSymbolicLink(target)) {
                                    throw SdkmanArchiveException("Archive directory entry collides with symlink: ${entry.name}")
                                }
                                Files.createDirectories(target)
                                applyPosixPermissions(target, unixMode, isDirectory = true, relativePath = entry.name)
                            }

                            else -> {
                                ensureSafeParentDirectories(canonicalDest, target.parent)
                                if (Files.isSymbolicLink(target)) {
                                    throw SdkmanArchiveException("Archive file entry collides with symlink: ${entry.name}")
                                }
                                val written = copyBounded(zip, target, limits.maxUncompressedBytes - totalBytes)
                                totalBytes += written
                                applyPosixPermissions(target, unixMode, isDirectory = false, relativePath = entry.name)
                            }
                        }
                        zip.closeEntry()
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
        var totalBytes = 0L
        val globalPax = mutableMapOf<String, String>()
        var nextPax: Map<String, String>? = null
        var nextGnuLongName: String? = null
        var nextGnuLongLink: String? = null
        val header = ByteArray(TAR_BLOCK_SIZE)

        try {
            Files.newInputStream(archive).buffered().use { raw ->
                GZIPInputStream(raw, STREAM_BUFFER_SIZE).use { gzip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val readStatus = readTarBlockOrEof(gzip, header)
                        if (readStatus == TarBlockStatus.Eof || isZeroBlock(header)) {
                            break
                        }
                        verifyTarChecksum(header)

                        val typeFlag = header[156].toInt().toChar()
                        val rawSize = parseTarNumber(header, 124, 12)
                        if (rawSize < 0L) {
                            throw SdkmanArchiveException("Negative TAR entry size encountered.")
                        }
                        val paxMerged =
                            if (globalPax.isEmpty() && nextPax == null) {
                                emptyMap()
                            } else {
                                buildMap {
                                    putAll(globalPax)
                                    nextPax?.let(::putAll)
                                }
                            }
                        val effectiveSize = paxMerged["size"]?.toLongOrNull() ?: rawSize
                        if (effectiveSize < 0L) {
                            throw SdkmanArchiveException("Negative PAX entry size encountered.")
                        }

                        when (typeFlag) {
                            'L' -> {
                                nextGnuLongName = readBoundedMetaPayload(gzip, effectiveSize).trimEnd('\u0000')
                                skipTarPadding(gzip, effectiveSize)
                                continue
                            }

                            'K' -> {
                                nextGnuLongLink = readBoundedMetaPayload(gzip, effectiveSize).trimEnd('\u0000')
                                skipTarPadding(gzip, effectiveSize)
                                continue
                            }

                            'x' -> {
                                val text = readBoundedMetaPayload(gzip, effectiveSize)
                                skipTarPadding(gzip, effectiveSize)
                                nextPax = parsePaxHeaders(text)
                                continue
                            }

                            'g' -> {
                                val text = readBoundedMetaPayload(gzip, effectiveSize)
                                skipTarPadding(gzip, effectiveSize)
                                globalPax.putAll(parsePaxHeaders(text))
                                continue
                            }
                        }

                        val rawName =
                            nextGnuLongName
                                ?: paxMerged["path"]
                                ?: parseTarPath(header)
                        val rawLink =
                            nextGnuLongLink
                                ?: paxMerged["linkpath"]
                                ?: parseTarString(header, 157, 100)
                        val mode = parseTarNumber(header, 100, 8).toInt() and 0xFFFF

                        nextGnuLongName = null
                        nextGnuLongLink = null
                        nextPax = null

                        if (rawName.isBlank() || rawName == "." || rawName == "./") {
                            skipExactBytes(gzip, effectiveSize)
                            skipTarPadding(gzip, effectiveSize)
                            continue
                        }

                        entries += 1
                        if (entries > limits.maxEntries) {
                            throw SdkmanArchiveException("Archive exceeded maximum entry limit (${limits.maxEntries}).")
                        }
                        val target = resolveSafeEntryPath(canonicalDest, rawName)

                        when (typeFlag) {
                            '5' -> {
                                ensureSafeParentDirectories(canonicalDest, target)
                                if (Files.isSymbolicLink(target)) {
                                    throw SdkmanArchiveException("TAR directory entry collides with symlink: $rawName")
                                }
                                Files.createDirectories(target)
                                applyPosixPermissions(target, mode, isDirectory = true, relativePath = rawName)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            '2' -> {
                                createSafeInternalSymlink(canonicalDest, target, rawLink)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            '1' -> {
                                val linkTargetPath = resolveSafeEntryPath(canonicalDest, rawLink)
                                ensureSafeParentDirectories(canonicalDest, target.parent)
                                if (!Files.exists(linkTargetPath, LinkOption.NOFOLLOW_LINKS) ||
                                    Files.isSymbolicLink(linkTargetPath)
                                ) {
                                    throw SdkmanArchiveException("TAR hardlink target is missing or unsafe: $rawName -> $rawLink")
                                }
                                Files.deleteIfExists(target)
                                Files.createLink(target, linkTargetPath)
                                skipExactBytes(gzip, effectiveSize)
                            }

                            '0', '\u0000' -> {
                                ensureSafeParentDirectories(canonicalDest, target.parent)
                                if (Files.isSymbolicLink(target)) {
                                    throw SdkmanArchiveException("TAR file entry collides with symlink: $rawName")
                                }
                                if (effectiveSize > limits.maxUncompressedBytes - totalBytes) {
                                    throw SdkmanArchiveException(
                                        "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
                                    )
                                }
                                val written = copyExactBytes(gzip, target, effectiveSize)
                                totalBytes += written
                                applyPosixPermissions(target, mode, isDirectory = false, relativePath = rawName)
                            }

                            else -> {
                                // Skip non-filesystem metadata headers (e.g. 'V' volume header, 'D'/'M') safely.
                                skipExactBytes(gzip, effectiveSize)
                            }
                        }
                        skipTarPadding(gzip, effectiveSize)
                    }
                }
            }
        } catch (exception: SdkmanArchiveException) {
            throw exception
        } catch (exception: IOException) {
            throw SdkmanArchiveException("Corrupt or unreadable TAR.GZ archive: ${exception.message ?: "I/O error"}", exception)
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
            resolved = resolved.resolve(segment)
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
    ) {
        if (directory == null || directory == canonicalDest) return
        val relative = canonicalDest.relativize(directory)
        var current = canonicalDest
        for (part in relative) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw SdkmanArchiveException("Refusing to traverse symlink parent during archive extraction: $part")
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw SdkmanArchiveException("Archive parent path is not a directory: $part")
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current)
            }
        }
    }

    private fun createSafeInternalSymlink(
        canonicalDest: Path,
        linkLocation: Path,
        rawLinkTarget: String,
    ) {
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
        if (Files.exists(linkLocation, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(linkLocation)) {
            Files.delete(linkLocation)
        }
        Files.createSymbolicLink(linkLocation, Path.of(normalizedTarget))
    }

    private suspend fun copyBounded(
        input: InputStream,
        target: Path,
        remainingLimit: Long,
    ): Long {
        if (remainingLimit < 0L) {
            throw SdkmanArchiveException(
                "Archive exceeded maximum uncompressed size limit (${limits.maxUncompressedBytes} bytes).",
            )
        }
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
                    out.write(buffer, 0, read)
                }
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

    private fun readSymlinkTargetBytes(
        input: InputStream,
        maxLength: Int,
    ): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(512)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxLength) {
                throw SdkmanArchiveException("ZIP symlink target exceeded maximum length ($maxLength).")
            }
            output.write(buffer, 0, read)
        }
        return output.toString(StandardCharsets.UTF_8)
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
        if (modeBits and 0b000_010_000 != 0) result += PosixFilePermission.GROUP_WRITE
        if (modeBits and 0b000_001_000 != 0) result += PosixFilePermission.GROUP_EXECUTE
        if (modeBits and 0b000_000_100 != 0) result += PosixFilePermission.OTHERS_READ
        if (modeBits and 0b000_000_010 != 0) result += PosixFilePermission.OTHERS_WRITE
        if (modeBits and 0b000_000_001 != 0) result += PosixFilePermission.OTHERS_EXECUTE
        // Keep extracted entries readable/writable by the owning user so cleanup & normalization work reliably.
        result += PosixFilePermission.OWNER_READ
        result += PosixFilePermission.OWNER_WRITE
        if (isDirectory) result += PosixFilePermission.OWNER_EXECUTE
        return result
    }

    private fun isLikelyExecutablePath(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/')
        return "/bin/" in normalized || normalized.startsWith("bin/") || normalized.endsWith(".sh")
    }

    private fun readZipCentralDirectoryModes(archive: Path): Map<String, Int> {
        val modes = linkedMapOf<String, Int>()
        try {
            FileChannel.open(archive, StandardOpenOption.READ).use { channel ->
                val fileSize = channel.size()
                if (fileSize < ZIP_EOCD_MIN_SIZE) return emptyMap()
                val searchLen = minOf(fileSize, ZIP_EOCD_MAX_SEARCH.toLong()).toInt()
                val tailBuf = ByteBuffer.allocate(searchLen).order(ByteOrder.LITTLE_ENDIAN)
                channel.read(tailBuf, fileSize - searchLen)
                val tail = tailBuf.array()
                var eocdOffset = -1
                for (i in searchLen - ZIP_EOCD_MIN_SIZE downTo 0) {
                    if (tail[i] == 0x50.toByte() &&
                        tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() &&
                        tail[i + 3] == 0x06.toByte()
                    ) {
                        eocdOffset = i
                        break
                    }
                }
                if (eocdOffset < 0) return emptyMap()
                val cdSize = tailBuf.getInt(eocdOffset + 12).toLong() and 0xFFFFFFFFL
                val cdOffset = tailBuf.getInt(eocdOffset + 16).toLong() and 0xFFFFFFFFL
                if (cdSize <= 0L || cdSize > MAX_ZIP_CD_BYTES || cdOffset < 0L || cdOffset + cdSize > fileSize) {
                    return emptyMap()
                }
                val cdBuf = ByteBuffer.allocate(cdSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                channel.read(cdBuf, cdOffset)
                cdBuf.flip()
                var pos = 0
                while (pos + ZIP_CEN_FIXED_SIZE <= cdBuf.limit()) {
                    if (cdBuf.getInt(pos) != ZIP_CEN_SIGNATURE) break
                    val versionMadeBy = cdBuf.getShort(pos + 4).toInt() and 0xFFFF
                    val hostOs = versionMadeBy ushr 8
                    val nameLen = cdBuf.getShort(pos + 28).toInt() and 0xFFFF
                    val extraLen = cdBuf.getShort(pos + 30).toInt() and 0xFFFF
                    val commentLen = cdBuf.getShort(pos + 32).toInt() and 0xFFFF
                    val externalAttr = cdBuf.getInt(pos + 38)
                    val entryEnd = pos + ZIP_CEN_FIXED_SIZE + nameLen + extraLen + commentLen
                    if (entryEnd > cdBuf.limit()) break
                    if (hostOs == ZIP_HOST_UNIX) {
                        val nameBytes = ByteArray(nameLen)
                        System.arraycopy(cdBuf.array(), pos + ZIP_CEN_FIXED_SIZE, nameBytes, 0, nameLen)
                        val name = String(nameBytes, StandardCharsets.UTF_8)
                        val unixMode = (externalAttr ushr 16) and 0xFFFF
                        if (unixMode != 0) {
                            modes[name] = unixMode
                        }
                    }
                    pos = entryEnd
                }
            }
        } catch (_: IOException) {
            return emptyMap()
        }
        return modes
    }

    private fun readTarBlockOrEof(
        input: InputStream,
        block: ByteArray,
    ): TarBlockStatus {
        var offset = 0
        while (offset < TAR_BLOCK_SIZE) {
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

    private fun parseTarPath(header: ByteArray): String {
        val name = parseTarString(header, 0, 100)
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
            // GNU base-256 binary encoding
            val negative = (first and 0x40) != 0
            var value = if (negative) -1L else 0L
            value = (value shl 7) or (first and 0x7F).toLong()
            for (i in 1 until length) {
                value = (value shl 8) or (header[offset + i].toInt() and 0xFF).toLong()
            }
            return value
        }
        val raw = parseTarString(header, offset, length).trim()
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull(8)
            ?: throw SdkmanArchiveException("Malformed octal number in TAR header: $raw")
    }

    private fun readBoundedMetaPayload(
        input: InputStream,
        size: Long,
    ): String {
        if (size > MAX_TAR_META_BYTES) {
            throw SdkmanArchiveException("TAR metadata header exceeded safety limit ($MAX_TAR_META_BYTES bytes).")
        }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) throw SdkmanArchiveException("Truncated TAR metadata entry.")
            offset += read
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun parsePaxHeaders(text: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        var pos = 0
        while (pos < bytes.size) {
            val space = bytes.indexOfByte(' '.code.toByte(), pos)
            if (space <= pos) break
            val recordLen = String(bytes, pos, space - pos, StandardCharsets.US_ASCII).toIntOrNull() ?: break
            if (recordLen <= space - pos + 1 || pos + recordLen > bytes.size) break
            val record = String(bytes, space + 1, recordLen - (space - pos) - 1, StandardCharsets.UTF_8).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) {
                result[record.substring(0, eq)] = record.substring(eq + 1)
            }
            pos += recordLen
        }
        return result
    }

    private fun ByteArray.indexOfByte(
        target: Byte,
        startIndex: Int,
    ): Int {
        for (i in startIndex until size) {
            if (this[i] == target) return i
        }
        return -1
    }

    private fun skipExactBytes(
        input: InputStream,
        count: Long,
    ) {
        var remaining = count
        val buffer = ByteArray(minOf(count, STREAM_BUFFER_SIZE.toLong()).toInt().coerceAtLeast(1))
        while (remaining > 0L) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) throw SdkmanArchiveException("Truncated TAR stream while skipping entry bytes.")
            remaining -= read
        }
    }

    private fun skipTarPadding(
        input: InputStream,
        size: Long,
    ) {
        val remainder = (size % TAR_BLOCK_SIZE).toInt()
        if (remainder != 0) {
            skipExactBytes(input, (TAR_BLOCK_SIZE - remainder).toLong())
        }
    }

    private fun hasWindowsDrivePrefix(path: String): Boolean = path.length >= 2 && path[0].isLetter() && path[1] == ':'

    private enum class TarBlockStatus {
        Block,
        Eof,
    }

    private companion object {
        const val STREAM_BUFFER_SIZE = 64 * 1024
        const val TAR_BLOCK_SIZE = 512
        const val MAX_TAR_META_BYTES = 1024L * 1024L
        const val ZIP_EOCD_MIN_SIZE = 22
        const val ZIP_EOCD_MAX_SEARCH = 65535 + ZIP_EOCD_MIN_SIZE
        const val ZIP_CEN_SIGNATURE = 0x02014B50
        const val ZIP_CEN_FIXED_SIZE = 46
        const val ZIP_HOST_UNIX = 3
        const val MAX_ZIP_CD_BYTES = 32L * 1024 * 1024
        const val UNIX_FILE_TYPE_MASK = 0xF000
        const val UNIX_SYMLINK_TYPE = 0xA000
        const val UNIX_DIR_TYPE = 0x4000
    }
}
