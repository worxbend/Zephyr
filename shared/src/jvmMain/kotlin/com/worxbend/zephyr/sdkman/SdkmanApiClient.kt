package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.time.Duration

enum class SdkmanArchiveType(
    val headerValue: String,
) {
    Zip("zip"),
    TarGz("tar.gz"),
    TarBz2("tar.bz2"),
    Xz("xz"),
    Unknown("unknown"),
    ;

    val isNativelySupported: Boolean
        get() = this == Zip || this == TarGz

    companion object {
        fun fromHeaderOrUrl(
            headerValue: String?,
            url: String?,
            contentDisposition: String? = null,
        ): SdkmanArchiveType {
            parseHeader(headerValue)?.let { return it }
            parseContentDispositionFilename(contentDisposition)?.let(::parseFilenameHint)?.let { return it }
            parseUrlFilenameHint(url)?.let { return it }
            return Unknown
        }

        private fun parseHeader(raw: String?): SdkmanArchiveType? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return null
            return when (normalized) {
                "zip" -> Zip
                "tar.gz", "tgz" -> TarGz
                "tar.bz2", "tbz2", "bz2" -> TarBz2
                "xz", "tar.xz", "txz" -> Xz
                else -> Unknown
            }
        }

        internal fun parseContentDispositionFilename(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val segments = splitContentDispositionParameters(raw)
            var filename: String? = null
            var extFilename: String? = null
            for (segment in segments.drop(1)) {
                val eqIndex = segment.indexOf('=')
                if (eqIndex <= 0) continue
                val name = segment.substring(0, eqIndex).trim().lowercase()
                val rawValue = segment.substring(eqIndex + 1).trim()
                if (rawValue.isEmpty()) continue
                when (name) {
                    "filename*" -> {
                        if (extFilename == null) {
                            extFilename = decodeRfc5987Value(rawValue)
                        }
                    }

                    "filename" -> {
                        if (filename == null) {
                            filename = unquoteDispositionValue(rawValue)
                        }
                    }
                }
            }
            return extFilename ?: filename
        }

        private fun splitContentDispositionParameters(raw: String): List<String> {
            val parts = mutableListOf<String>()
            val current = StringBuilder()
            var inQuotes = false
            var escaped = false
            for (ch in raw) {
                if (inQuotes) {
                    current.append(ch)
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inQuotes = false
                    }
                } else {
                    when (ch) {
                        '"' -> {
                            inQuotes = true
                            current.append(ch)
                        }

                        ';' -> {
                            parts += current.toString().trim()
                            current.setLength(0)
                        }

                        else -> {
                            current.append(ch)
                        }
                    }
                }
            }
            parts += current.toString().trim()
            return parts
        }

        private fun unquoteDispositionValue(rawValue: String): String? {
            if (!rawValue.startsWith('"')) {
                return rawValue.trim().takeIf(String::isNotEmpty)
            }
            if (rawValue.length < 2 || !rawValue.endsWith('"')) {
                return null
            }
            val inner = rawValue.substring(1, rawValue.length - 1)
            val unescaped = StringBuilder(inner.length)
            var index = 0
            while (index < inner.length) {
                val ch = inner[index]
                if (ch == '\\' && index + 1 < inner.length) {
                    unescaped.append(inner[index + 1])
                    index += 2
                } else {
                    unescaped.append(ch)
                    index += 1
                }
            }
            return unescaped.toString().trim().takeIf(String::isNotEmpty)
        }

        private fun decodeRfc5987Value(rawValue: String): String? {
            val value =
                if (rawValue.length >= 2 && rawValue.startsWith('"') && rawValue.endsWith('"')) {
                    rawValue.substring(1, rawValue.length - 1)
                } else {
                    rawValue
                }
            val firstQuote = value.indexOf('\'')
            if (firstQuote <= 0) return null
            val secondQuote = value.indexOf('\'', firstQuote + 1)
            if (secondQuote < 0) return null
            val charset =
                when (value.substring(0, firstQuote).trim().lowercase()) {
                    "utf-8", "utf8" -> StandardCharsets.UTF_8
                    "iso-8859-1" -> StandardCharsets.ISO_8859_1
                    else -> return null
                }
            val encoded = value.substring(secondQuote + 1)
            return percentDecode(encoded, charset)?.trim()?.takeIf(String::isNotEmpty)
        }

        private fun percentDecode(
            encoded: String,
            charset: Charset,
        ): String? {
            val bytes = ByteArrayOutputStream(encoded.length)
            var index = 0
            while (index < encoded.length) {
                val ch = encoded[index]
                if (ch == '%') {
                    if (index + 2 >= encoded.length) return null
                    val high = hexDigitValue(encoded[index + 1])
                    val low = hexDigitValue(encoded[index + 2])
                    if (high < 0 || low < 0) return null
                    bytes.write((high shl 4) or low)
                    index += 3
                } else if (ch.code <= 0x7F) {
                    bytes.write(ch.code)
                    index += 1
                } else {
                    val encodedChar = ch.toString().toByteArray(charset)
                    bytes.write(encodedChar, 0, encodedChar.size)
                    index += 1
                }
            }
            return bytes.toString(charset)
        }

        private fun hexDigitValue(ch: Char): Int =
            when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                in 'A'..'F' -> ch - 'A' + 10
                else -> -1
            }

        private fun parseUrlFilenameHint(raw: String?): SdkmanArchiveType? {
            val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val path = extractUrlPath(trimmed) ?: return null
            if (path.isEmpty() || path.endsWith('/')) return null
            val lastSegment = path.substringAfterLast('/')
            if (lastSegment.isEmpty()) return null
            return parseFilenameHint(lastSegment)
        }

        private fun extractUrlPath(raw: String): String? {
            try {
                val uri = URI.create(raw)
                return if (uri.isOpaque) null else uri.rawPath
            } catch (_: IllegalArgumentException) {
                // Fall back to stripping scheme and authority when the URL contains unencoded characters.
            }
            val withoutQueryOrFragment = raw.substringBefore('#').substringBefore('?')
            val schemeSeparator = withoutQueryOrFragment.indexOf("://")
            return if (schemeSeparator >= 0) {
                val afterScheme = withoutQueryOrFragment.substring(schemeSeparator + 3)
                val firstSlash = afterScheme.indexOf('/')
                if (firstSlash >= 0) afterScheme.substring(firstSlash) else ""
            } else if (withoutQueryOrFragment.startsWith("//")) {
                val afterSlashes = withoutQueryOrFragment.substring(2)
                val firstSlash = afterSlashes.indexOf('/')
                if (firstSlash >= 0) afterSlashes.substring(firstSlash) else ""
            } else {
                withoutQueryOrFragment
            }
        }

        private fun parseFilenameHint(raw: String?): SdkmanArchiveType? {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return when {
                candidate.endsWith(".tar.gz") || candidate.endsWith(".tgz") -> TarGz
                candidate.endsWith(".zip") -> Zip
                candidate.endsWith(".tar.bz2") || candidate.endsWith(".tbz2") -> TarBz2
                candidate.endsWith(".tar.xz") || candidate.endsWith(".txz") || candidate.endsWith(".xz") -> Xz
                else -> null
            }
        }
    }
}

data class BrokerDownloadSpec(
    val candidate: String,
    val version: String,
    val platform: SdkmanPlatform,
    val downloadUrl: String,
    val archiveType: SdkmanArchiveType,
    val checksums: Map<String, String> = emptyMap(),
    val rawSdkmanHeaders: Map<String, String> = emptyMap(),
    val hasExplicitArchiveTypeHeader: Boolean = false,
)

data class DownloadedArtifact(
    val file: Path,
    val bytesWritten: Long,
    val resolvedArchiveType: SdkmanArchiveType,
    val finalUrl: String,
)

class SdkmanApiException(
    message: String,
    val statusCode: Int? = null,
    val timedOut: Boolean = false,
    cause: Throwable? = null,
) : IOException(message, cause)

interface SdkmanApiClient {
    suspend fun probeHealth(
        config: SdkmanConfig,
        timeout: Duration,
    ): ConnectivityDiagnostic

    suspend fun fetchCandidateIds(
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String>

    suspend fun fetchCandidatesCatalogRaw(
        config: SdkmanConfig,
        timeout: Duration,
    ): String

    suspend fun fetchDefaultVersion(
        candidate: String,
        config: SdkmanConfig,
        timeout: Duration,
    ): String?

    suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean

    suspend fun fetchAllVersions(
        candidate: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String>

    suspend fun fetchVersionsListRaw(
        candidate: String,
        platform: SdkmanPlatform,
        current: String?,
        installed: List<String>,
        config: SdkmanConfig,
        timeout: Duration,
    ): String

    suspend fun resolveBrokerDownload(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): BrokerDownloadSpec

    suspend fun downloadArtifact(
        spec: BrokerDownloadSpec,
        destination: Path,
        config: SdkmanConfig,
        timeout: Duration,
        maxBytes: Long = DEFAULT_MAX_ARTIFACT_BYTES,
    ): DownloadedArtifact

    companion object {
        const val DEFAULT_CANDIDATES_API_BASE = "https://api.sdkman.io/2"
        const val DEFAULT_BROKER_API_BASE = "https://api.sdkman.io/2/broker"
        const val DEFAULT_MAX_METADATA_BYTES = 8L * 1024 * 1024
        const val DEFAULT_MAX_ARTIFACT_BYTES = 2L * 1024 * 1024 * 1024
    }
}
