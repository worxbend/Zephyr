package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import com.worxbend.zephyr.storage.createOwnerOnlyDirectory
import com.worxbend.zephyr.storage.resolveValidatedParentDirectory
import com.worxbend.zephyr.storage.resolveXdgDirectory
import com.worxbend.zephyr.storage.writeFileAtomically
import kotlinx.coroutines.CancellationException
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
    private val deleteTemporary: (Path) -> Boolean = Files::deleteIfExists,
    private val clock: () -> Long = System::currentTimeMillis,
) : CandidateMetadataCacheStore {
    override fun load(): CandidateMetadataCache? =
        try {
            val destination = path.toAbsolutePath().normalize()
            val parent = requireNotNull(destination.parent) { "Cache path has no parent directory." }
            val resolvedParent = validateCacheParent(parent, create = false)
            if (resolvedParent == null) {
                null
            } else {
                AtomicDocumentStore(resolvedParent.resolve(destination.fileName)).read()?.let(::parseCandidateCache)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("Candidate metadata cache could not be loaded; ignoring cached metadata.", exception)
            null
        }

    override fun save(items: List<CandidateCatalogItem>) {
        try {
            val rendered = renderCandidateCache(CandidateMetadataCache(clock(), items))
            val content = rendered.toByteArray(StandardCharsets.UTF_8)
            require(content.size <= MAX_CANDIDATE_CACHE_BYTES) { "Candidate metadata cache is too large." }
            parseCandidateCache(rendered)
            val destination = path.toAbsolutePath().normalize()
            val parent = requireNotNull(destination.parent) { "Cache path has no parent directory." }
            val resolvedParent = requireNotNull(validateCacheParent(parent, create = true)) { "Unsafe cache directory." }
            // Replace the directory entry itself, never open/truncate its target.
            // No non-atomic fallback: unsupported/failed replacement keeps old data.
            writeFileAtomically(
                resolvedDirectory = resolvedParent,
                fileName = destination.fileName,
                bytes = content,
                temporaryPrefix = ".zephyr-catalog-",
                move = replace,
                deleteTemporary = deleteTemporary,
                beforeMove = {
                    require(validateCacheParent(parent, create = false) == resolvedParent) { "Unsafe cache directory." }
                },
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("Candidate metadata cache could not be safely replaced; previous cache retained.", exception)
            exception.suppressed.firstOrNull { it !is Exception }?.let { throw it }
        }
    }
}

internal fun validateCacheParent(
    parent: Path,
    create: Boolean,
    createDirectory: (Path) -> Path = ::createOwnerOnlyDirectory,
): Path? =
    resolveValidatedParentDirectory(
        directory = parent,
        create = create,
        createDirectory = createDirectory,
        fail = { message -> throw IllegalArgumentException(message) },
    )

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
        requireNotNull(
            lines
                .getOrNull(1)
                ?.takeIf { it.startsWith("cached-at-epoch-millis=") }
                ?.substringAfter('=')
                ?.toLongOrNull(),
        ) { "Candidate cache timestamp is invalid." }
    require(cachedAt >= 0L) { "Candidate cache timestamp is invalid." }
    val items =
        lines.drop(2).map { line ->
            val fields = line.split('\t')
            require(fields.size == 6) { "Malformed candidate cache entry." }
            val name = fields[0].decoded()
            require(isValidSdkmanCandidateName(name)) { "Invalid candidate name in cache." }
            val displayName = fields[1].decoded()
            require(displayName.isNotBlank() && !displayName.containsControlCharacters()) {
                "Candidate display name must not be blank or contain control characters."
            }
            val stableVersion = fields[2].decodedNullable()
            require(stableVersion?.containsControlCharacters() != true) {
                "Candidate stable version contains control characters."
            }
            val websiteUrl = fields[4].decodedNullable()
            require(websiteUrl == null || isValidCachedWebsiteUrl(websiteUrl)) {
                "Candidate website URL is invalid."
            }
            CandidateCatalogItem(
                name = name,
                displayName = displayName,
                stableVersion = stableVersion,
                description = fields[3].decodedNullable(),
                websiteUrl = websiteUrl,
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

private fun String.decoded(): String {
    val bytes = Base64.getUrlDecoder().decode(this)
    return try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: CharacterCodingException) {
        throw IllegalArgumentException("Malformed UTF-8 in candidate cache field.", failure)
    }
}

private fun String.decodedNullable(): String? = if (this == "-") null else decoded()

internal fun isValidCachedWebsiteUrl(url: String): Boolean {
    if (url.length > MAX_CACHED_WEBSITE_URL_LENGTH || url.containsControlCharacters() || url.any(Char::isWhitespace)) {
        return false
    }
    val schemePrefix =
        when {
            url.startsWith("https://") -> "https://"
            url.startsWith("http://") -> "http://"
            else -> return false
        }
    val remainder = url.removePrefix(schemePrefix)
    val authority = remainder.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority) return false
    val uri =
        try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
    val scheme = uri.scheme
    return (scheme == "http" || scheme == "https") && uri.rawUserInfo == null && !uri.host.isNullOrBlank()
}

private const val MAX_CACHED_WEBSITE_URL_LENGTH = 2_048
private const val MAX_CANDIDATE_CACHE_BYTES = 8 * 1_024 * 1_024

internal fun defaultCandidateCachePath(
    xdgCacheHome: String? = System.getenv("XDG_CACHE_HOME"),
    userHome: String? = System.getProperty("user.home"),
): Path {
    val resolvedHome =
        requireNotNull(userHome?.takeIf(String::isNotBlank)) {
            "user.home system property is missing or blank."
        }
    val root = resolveXdgDirectory(xdgCacheHome, Path.of(resolvedHome, ".cache"))
    return root.resolve("zephyr").resolve("candidate-catalog-v1.cache")
}
