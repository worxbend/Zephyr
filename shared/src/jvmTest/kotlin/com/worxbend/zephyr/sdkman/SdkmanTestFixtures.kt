package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.testScratchDirectory
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration

internal fun sdkmanTestDirectory(prefix: String): Path = testScratchDirectory(prefix)

internal open class FailingSdkmanApiClient(
    private val reason: String = "Unexpected SDKMAN API call in test.",
) : SdkmanApiClient {
    override suspend fun probeHealth(
        config: SdkmanConfig,
        timeout: Duration,
    ): ConnectivityDiagnostic = error(reason)

    override suspend fun fetchCandidateIds(
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> = error(reason)

    override suspend fun fetchCandidatesCatalogRaw(
        config: SdkmanConfig,
        timeout: Duration,
    ): String = error(reason)

    override suspend fun fetchDefaultVersion(
        candidate: String,
        config: SdkmanConfig,
        timeout: Duration,
    ): String? = error(reason)

    override suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean = error(reason)

    override suspend fun fetchAllVersions(
        candidate: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> = error(reason)

    override suspend fun fetchVersionsListRaw(
        candidate: String,
        platform: SdkmanPlatform,
        current: String?,
        installed: List<String>,
        config: SdkmanConfig,
        timeout: Duration,
    ): String = error(reason)

    override suspend fun resolveBrokerDownload(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): BrokerDownloadSpec = error(reason)

    override suspend fun downloadArtifact(
        spec: BrokerDownloadSpec,
        destination: Path,
        config: SdkmanConfig,
        timeout: Duration,
        maxBytes: Long,
    ): DownloadedArtifact = error(reason)
}

internal open class StubSdkmanApiClient(
    var healthOutcome: ConnectivityOutcome = ConnectivityOutcome.Online,
    var candidateIds: List<String> = listOf("java", "kotlin", "gradle"),
    var catalogRaw: String = SAMPLE_CATALOG_TEXT,
    var versionsByCandidate: MutableMap<String, List<String>> =
        mutableMapOf(
            "java" to listOf("25.0.5.1+2-tem", "21.0.5-tem"),
            "kotlin" to listOf("2.5.0", "2.4.21"),
            "gradle" to listOf("9.0", "8.14"),
        ),
    var defaultByCandidate: MutableMap<String, String> =
        mutableMapOf(
            "java" to "25.0.5.1+2-tem",
            "kotlin" to "2.5.0",
            "gradle" to "9.0",
        ),
    var archiveProvider: (String, String) -> Pair<SdkmanArchiveType, ByteArray> = { candidate, version ->
        SdkmanArchiveType.Zip to createZipArchive(mapOf("$candidate-$version/bin/$candidate" to "#!/bin/sh\necho $version\n".toByteArray()))
    },
    var onFetchAllVersions: ((String) -> Unit)? = null,
    var onFetchCatalog: (() -> Unit)? = null,
    var onValidateVersion: ((String, String) -> Boolean)? = null,
) : SdkmanApiClient {
    val calls = CopyOnWriteArrayList<String>()

    override suspend fun probeHealth(
        config: SdkmanConfig,
        timeout: Duration,
    ): ConnectivityDiagnostic {
        calls += "probeHealth"
        return ConnectivityDiagnostic(
            route = ConnectivityRouteKind.Direct,
            checkedAtEpochMillis = System.currentTimeMillis(),
            latencyMillis = 5,
            outcome = healthOutcome,
        )
    }

    override suspend fun fetchCandidateIds(
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> {
        calls += "fetchCandidateIds"
        return candidateIds
    }

    override suspend fun fetchCandidatesCatalogRaw(
        config: SdkmanConfig,
        timeout: Duration,
    ): String {
        calls += "fetchCandidatesCatalogRaw"
        onFetchCatalog?.invoke()
        return catalogRaw
    }

    override suspend fun fetchDefaultVersion(
        candidate: String,
        config: SdkmanConfig,
        timeout: Duration,
    ): String? {
        calls += "fetchDefaultVersion:$candidate"
        return defaultByCandidate[candidate]
    }

    override suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean {
        calls += "validateVersion:$candidate:$version"
        onValidateVersion?.let { return it(candidate, version) }
        return version in versionsByCandidate[candidate].orEmpty()
    }

    override suspend fun fetchAllVersions(
        candidate: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> {
        calls += "fetchAllVersions:$candidate"
        onFetchAllVersions?.invoke(candidate)
        return versionsByCandidate[candidate].orEmpty()
    }

    override suspend fun fetchVersionsListRaw(
        candidate: String,
        platform: SdkmanPlatform,
        current: String?,
        installed: List<String>,
        config: SdkmanConfig,
        timeout: Duration,
    ): String {
        calls += "fetchVersionsListRaw:$candidate"
        return ""
    }

    override suspend fun resolveBrokerDownload(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): BrokerDownloadSpec {
        calls += "resolveBrokerDownload:$candidate:$version"
        val (archiveType, bytes) = archiveProvider(candidate, version)
        val sha256 = sha256Hex(bytes)
        return BrokerDownloadSpec(
            candidate = candidate,
            version = version,
            platform = platform,
            downloadUrl = "https://downloads.example.invalid/$candidate-$version.${archiveType.headerValue}",
            archiveType = archiveType,
            checksums = mapOf("SHA-256" to sha256),
            rawSdkmanHeaders =
                mapOf(
                    "X-Sdkman-ArchiveType" to archiveType.headerValue,
                    "X-Sdkman-Checksum-SHA-256" to sha256,
                ),
        )
    }

    override suspend fun downloadArtifact(
        spec: BrokerDownloadSpec,
        destination: Path,
        config: SdkmanConfig,
        timeout: Duration,
        maxBytes: Long,
    ): DownloadedArtifact {
        calls += "downloadArtifact:${spec.candidate}:${spec.version}"
        val (archiveType, bytes) = archiveProvider(spec.candidate, spec.version)
        Files.write(destination, bytes)
        return DownloadedArtifact(
            file = destination,
            bytesWritten = bytes.size.toLong(),
            resolvedArchiveType = archiveType,
            finalUrl = spec.downloadUrl,
        )
    }

    companion object {
        val SAMPLE_CATALOG_TEXT: String =
            """
            ================================================================================
            Available Candidates
            ================================================================================
            --------------------------------------------------------------------------------
            Java (25.0.5.1+2-tem)                                    https://adoptium.net/

            OpenJDK runtime and compiler.

                                                                      ${'$'} sdk install java
            --------------------------------------------------------------------------------
            Kotlin (2.5.0)                                         https://kotlinlang.org/

            Concise multiplatform language.

                                                                    ${'$'} sdk install kotlin
            --------------------------------------------------------------------------------
            Gradle (9.0)                                               https://gradle.org/

            Build automation tool.

                                                                    ${'$'} sdk install gradle
            --------------------------------------------------------------------------------
            """.trimIndent()
    }
}

internal fun createZipArchive(entries: Map<String, ByteArray>): ByteArray {
    val baos = ByteArrayOutputStream()
    ZipOutputStream(baos).use { zip ->
        entries.forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name))
            if (!name.endsWith("/")) {
                zip.write(content)
            }
            zip.closeEntry()
        }
    }
    return baos.toByteArray()
}

internal data class TarTestEntry(
    val name: String,
    val content: ByteArray = ByteArray(0),
    val typeFlag: Byte = '0'.code.toByte(),
    val linkName: String = "",
    val mode: Int = 0b111_101_101, // 0755
    val paxHeaders: Map<String, String> = emptyMap(),
)

internal fun createTarGzArchive(entries: List<TarTestEntry>): ByteArray {
    val baos = ByteArrayOutputStream()
    GZIPOutputStream(baos).use { gzip ->
        entries.forEach { entry ->
            if (entry.paxHeaders.isNotEmpty()) {
                val paxPayload = buildPaxPayload(entry.paxHeaders)
                gzip.write(
                    buildTarHeader("PaxHeaders/${entry.name.take(40)}", paxPayload.size.toLong(), 'x'.code.toByte(), "", 0b110_100_100),
                )
                gzip.write(paxPayload)
                writeTarPadding(gzip, paxPayload.size.toLong())
            }
            gzip.write(buildTarHeader(entry.name, entry.content.size.toLong(), entry.typeFlag, entry.linkName, entry.mode))
            if (entry.content.isNotEmpty()) {
                gzip.write(entry.content)
                writeTarPadding(gzip, entry.content.size.toLong())
            }
        }
        // Two 512-byte zero blocks terminate a POSIX tar archive.
        gzip.write(ByteArray(1024))
    }
    return baos.toByteArray()
}

private fun buildPaxPayload(headers: Map<String, String>): ByteArray {
    val out = ByteArrayOutputStream()
    headers.forEach { (key, value) ->
        val body = " $key=$value\n"
        var totalLen = body.toByteArray(StandardCharsets.UTF_8).size + 1
        while (true) {
            val candidate = "$totalLen$body".toByteArray(StandardCharsets.UTF_8)
            if (candidate.size == totalLen) {
                out.write(candidate)
                break
            }
            totalLen = candidate.size
        }
    }
    return out.toByteArray()
}

private fun buildTarHeader(
    name: String,
    size: Long,
    typeFlag: Byte,
    linkName: String,
    mode: Int,
): ByteArray {
    val header = ByteArray(512)
    putAscii(header, 0, 100, name)
    putOctal(header, 100, 8, mode.toLong())
    putOctal(header, 108, 8, 0L)
    putOctal(header, 116, 8, 0L)
    putOctal(header, 124, 12, size)
    putOctal(header, 136, 12, 1_700_000_000L)
    for (i in 148 until 156) header[i] = ' '.code.toByte()
    header[156] = typeFlag
    putAscii(header, 157, 100, linkName)
    putAscii(header, 257, 6, "ustar")
    header[263] = '0'.code.toByte()
    header[264] = '0'.code.toByte()
    var checksum = 0L
    for (b in header) checksum += (b.toInt() and 0xFF)
    val oct = checksum.toString(8).padStart(6, '0')
    putAscii(header, 148, 6, oct)
    header[154] = 0
    header[155] = ' '.code.toByte()
    return header
}

private fun putAscii(
    buf: ByteArray,
    offset: Int,
    maxLen: Int,
    value: String,
) {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val len = minOf(bytes.size, maxLen)
    System.arraycopy(bytes, 0, buf, offset, len)
}

private fun putOctal(
    buf: ByteArray,
    offset: Int,
    fieldLen: Int,
    value: Long,
) {
    val str = value.toString(8).padStart(fieldLen - 1, '0')
    putAscii(buf, offset, fieldLen - 1, str)
    buf[offset + fieldLen - 1] = 0
}

private fun writeTarPadding(
    out: GZIPOutputStream,
    size: Long,
) {
    val rem = (size % 512L).toInt()
    if (rem != 0) {
        out.write(ByteArray(512 - rem))
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
