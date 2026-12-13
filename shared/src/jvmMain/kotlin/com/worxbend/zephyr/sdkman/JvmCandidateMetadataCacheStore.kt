package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import com.worxbend.zephyr.storage.deleteTemporaryFileSafely
import com.worxbend.zephyr.storage.resolveXdgDirectory
import com.worxbend.zephyr.storage.syncDirectoryBestEffort
import kotlinx.coroutines.CancellationException
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64

interface CandidateMetadataCacheStore {
    fun load(): CandidateMetadataCache?

    fun save(items: List<CandidateCatalogItem>)
}

object NoOpCandidateMetadataCacheStore : CandidateMetadataCacheStore {
    override fun load(): CandidateMetadataCache? = null

    override fun save(items: List<CandidateCatalogItem>) = Unit
}

internal class JvmCandidateMetadataCacheStore(
    private val path: Path = defaultCandidateCachePath(),
    private val replace: (Path, Path) -> Unit = { temporary, destination ->
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
    private val clock: () -> Long = System::currentTimeMillis,
) : CandidateMetadataCacheStore {
    override fun load(): CandidateMetadataCache? =
        try {
            val destination = path.toAbsolutePath().normalize()
            val parent = requireNotNull(destination.parent) { "Cache path has no parent directory." }
            if (!validateCacheParent(parent, create = false)) {
                null
            } else {
                AtomicDocumentStore(destination).read()?.let(::parseCandidateCache)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("Candidate metadata cache could not be loaded; ignoring cached metadata.", exception)
            null
        }

    override fun save(items: List<CandidateCatalogItem>) {
        var temporary: Path? = null
        var primaryFailure: Throwable? = null
        try {
            val content = renderCandidateCache(CandidateMetadataCache(clock(), items)).toByteArray(StandardCharsets.UTF_8)
            require(content.size <= MAX_CANDIDATE_CACHE_BYTES) { "Candidate metadata cache is too large." }
            val destination = path.toAbsolutePath().normalize()
            val parent = requireNotNull(destination.parent) { "Cache path has no parent directory." }
            validateCacheParent(parent, create = true)
            temporary = Files.createTempFile(parent, ".zephyr-catalog-", ".tmp")
            FileChannel
                .open(
                    temporary,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    NOFOLLOW_LINKS,
                ).use { channel ->
                    val bytes = java.nio.ByteBuffer.wrap(content)
                    while (bytes.hasRemaining()) channel.write(bytes)
                    channel.force(true)
                }
            require(validateCacheParent(parent, create = false)) { "Unsafe cache directory." }
            // Replace the directory entry itself, never open/truncate its target.
            // No non-atomic fallback: unsupported/failed replacement keeps old data.
            replace(temporary, destination)
            syncDirectoryBestEffort(parent)
        } catch (exception: CancellationException) {
            primaryFailure = exception
            throw exception
        } catch (exception: Exception) {
            primaryFailure = exception
            ZephyrLogger.warn("Candidate metadata cache could not be safely replaced; previous cache retained.", exception)
        } finally {
            temporary?.let { deleteTemporaryFileSafely(it, primaryFailure) }
        }
    }
}

private fun validateCacheParent(
    parent: Path,
    create: Boolean,
): Boolean {
    var current = requireNotNull(parent.root) { "Cache parent path must be absolute." }
    for (component in parent) {
        current = current.resolve(component)
        if (!Files.exists(current, NOFOLLOW_LINKS)) {
            if (!create) return false
            Files.createDirectory(current)
        }
        require(Files.isDirectory(current, NOFOLLOW_LINKS) && !Files.isSymbolicLink(current)) {
            "Unsafe cache directory."
        }
    }
    return true
}

internal fun renderCandidateCache(cache: CandidateMetadataCache): String =
    buildString {
        appendLine("zephyr-candidate-cache=1")
        appendLine("cached-at-epoch-millis=${cache.cachedAtEpochMillis}")
        cache.items.sortedBy(CandidateCatalogItem::name).forEach { item ->
            appendLine(
                listOf(
                    item.name.encoded(),
                    item.displayName.encoded(),
                    item.stableVersion.encodedNullable(),
                    item.description.encodedNullable(),
                    item.websiteUrl.encodedNullable(),
                    item.kind.name,
                ).joinToString("\t"),
            )
        }
    }

internal fun parseCandidateCache(content: String): CandidateMetadataCache {
    val lines = content.lineSequence().filter(String::isNotBlank).toList()
    require(lines.firstOrNull() == "zephyr-candidate-cache=1") { "Unsupported candidate cache schema." }
    val cachedAt =
        lines
            .getOrNull(1)
            ?.takeIf { it.startsWith("cached-at-epoch-millis=") }
            ?.substringAfter('=')
            ?.toLongOrNull()
            ?: error("Candidate cache timestamp is invalid.")
    val items =
        lines.drop(2).map { line ->
            val fields = line.split('\t')
            require(fields.size == 6) { "Malformed candidate cache entry." }
            CandidateCatalogItem(
                name = fields[0].decoded(),
                displayName = fields[1].decoded(),
                stableVersion = fields[2].decodedNullable(),
                description = fields[3].decodedNullable(),
                websiteUrl = fields[4].decodedNullable(),
                kind = CandidateKind.valueOf(fields[5]),
                isInstalled = false,
            )
        }
    require(items.distinctBy(CandidateCatalogItem::name).size == items.size) {
        "Candidate cache contains duplicate entries."
    }
    return CandidateMetadataCache(cachedAt, items.sortedBy(CandidateCatalogItem::name))
}

private fun String.encoded(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(toByteArray(StandardCharsets.UTF_8))

private fun String?.encodedNullable(): String = this?.encoded() ?: "-"

private fun String.decoded(): String = String(Base64.getUrlDecoder().decode(this), StandardCharsets.UTF_8)

private fun String.decodedNullable(): String? = if (this == "-") null else decoded()

private const val MAX_CANDIDATE_CACHE_BYTES = 8 * 1_024 * 1_024

internal fun defaultCandidateCachePath(
    xdgCacheHome: String? = System.getenv("XDG_CACHE_HOME"),
    userHome: String = System.getProperty("user.home"),
): Path {
    val root = resolveXdgDirectory(xdgCacheHome, Path.of(userHome, ".cache"))
    return root.resolve("zephyr").resolve("candidate-catalog-v1.cache")
}
