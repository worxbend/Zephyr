package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import java.io.IOException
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
            parseFilenameHint(contentDisposition)?.let { return it }
            parseFilenameHint(url)?.let { return it }
            return Unknown
        }

        private fun parseHeader(raw: String?): SdkmanArchiveType? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when (normalized) {
                "zip" -> Zip
                "tar.gz", "tgz", "gz" -> TarGz
                "tar.bz2", "tbz2", "bz2" -> TarBz2
                "xz", "tar.xz", "txz" -> Xz
                else -> null
            }
        }

        private fun parseFilenameHint(raw: String?): SdkmanArchiveType? {
            val candidate =
                raw
                    ?.substringBefore('?')
                    ?.substringBefore('#')
                    ?.trim()
                    ?.trimEnd('"', '\'')
                    ?.lowercase()
                    .orEmpty()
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
