package com.worxbend.zephyr.sdkman

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal sealed interface ChecksumVerificationResult {
    data object SkippedDisabled : ChecksumVerificationResult

    data object SkippedNoneAdvertised : ChecksumVerificationResult

    data class Verified(
        val algorithms: List<String>,
    ) : ChecksumVerificationResult

    data class Failed(
        val reason: String,
    ) : ChecksumVerificationResult
}

internal object SdkmanChecksumVerifier {
    private val hexPattern = Regex("^[0-9a-fA-F]+$")
    private const val STREAM_BUFFER_SIZE = 64 * 1024

    suspend fun verify(
        artifact: Path,
        checksums: Map<String, String>,
        checksumEnabled: Boolean,
    ): ChecksumVerificationResult {
        if (!checksumEnabled) return ChecksumVerificationResult.SkippedDisabled
        if (checksums.isEmpty()) return ChecksumVerificationResult.SkippedNoneAdvertised

        val seenByJca = mutableMapOf<String, String>()
        val normalizedEntries =
            checksums.entries
                .sortedBy { it.key.uppercase() }
                .map { (rawAlgorithm, rawExpected) ->
                    if (rawAlgorithm.isBlank()) {
                        return ChecksumVerificationResult.Failed(
                            "Malformed checksum header advertised by broker: missing algorithm name.",
                        )
                    }
                    val jcaName =
                        resolveJcaAlgorithm(rawAlgorithm)
                            ?: return ChecksumVerificationResult.Failed(
                                "Unsupported checksum algorithm advertised by broker: $rawAlgorithm.",
                            )
                    if (rawExpected == CONFLICTING_CHECKSUM_SENTINEL) {
                        return ChecksumVerificationResult.Failed(
                            "Conflicting $jcaName checksum headers advertised by broker.",
                        )
                    }
                    val expected = rawExpected.trim().lowercase()
                    val expectedLength = expectedHexLength(jcaName)
                    if (expected.length != expectedLength || !hexPattern.matches(expected)) {
                        return ChecksumVerificationResult.Failed(
                            "Malformed $jcaName checksum advertised by broker.",
                        )
                    }
                    val previous = seenByJca.putIfAbsent(jcaName, expected)
                    if (previous != null && previous != expected) {
                        return ChecksumVerificationResult.Failed(
                            "Conflicting $jcaName checksum headers advertised by broker.",
                        )
                    }
                    Triple(rawAlgorithm.uppercase(), jcaName, expected)
                }

        val digests = normalizedEntries.map { (_, jcaName, _) -> MessageDigest.getInstance(jcaName) }
        try {
            Files.newInputStream(artifact).use { input ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        digests.forEach { digest -> digest.update(buffer, 0, read) }
                    }
                }
            }
        } catch (exception: IOException) {
            return ChecksumVerificationResult.Failed(
                "Unable to read downloaded archive for checksum verification: ${exception.message ?: "I/O error"}",
            )
        }

        val verifiedAlgorithms = mutableListOf<String>()
        normalizedEntries.forEachIndexed { index, (label, jcaName, expected) ->
            val actual = digests[index].digest().toLowerHex()
            if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
                return ChecksumVerificationResult.Failed(
                    "$jcaName checksum mismatch for downloaded archive.",
                )
            }
            verifiedAlgorithms += label
        }
        return ChecksumVerificationResult.Verified(verifiedAlgorithms)
    }

    internal fun extractChecksumHeaders(headers: Map<String, List<String>>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        headers.forEach { (name, values) ->
            if (name.startsWith(CHECKSUM_HEADER_PREFIX, ignoreCase = true)) {
                val algorithm = name.substring(CHECKSUM_HEADER_PREFIX.length).trim().uppercase()
                if (values.isEmpty()) {
                    recordExtractedHeader(result, algorithm, "")
                } else {
                    values.forEach { rawValue ->
                        recordExtractedHeader(result, algorithm, rawValue.trim())
                    }
                }
            }
        }
        return result
    }

    private fun recordExtractedHeader(
        result: MutableMap<String, String>,
        algorithm: String,
        value: String,
    ) {
        val existing = result[algorithm]
        if (existing == null) {
            result[algorithm] = value
        } else if (existing == CONFLICTING_CHECKSUM_SENTINEL) {
            return
        } else if (existing.isEmpty() && value.isEmpty()) {
            return
        } else if (existing.isEmpty() || value.isEmpty() || !existing.equals(value, ignoreCase = true)) {
            result[algorithm] = CONFLICTING_CHECKSUM_SENTINEL
        }
    }

    private fun resolveJcaAlgorithm(raw: String): String? =
        when (raw.trim().uppercase().replace("_", "-")) {
            "SHA-512", "SHA512" -> "SHA-512"
            "SHA-256", "SHA256" -> "SHA-256"
            "SHA-1", "SHA1" -> "SHA-1"
            "MD5" -> "MD5"
            else -> null
        }

    private fun expectedHexLength(jcaAlgorithm: String): Int =
        when (jcaAlgorithm) {
            "SHA-512" -> 128
            "SHA-256" -> 64
            "SHA-1" -> 40
            "MD5" -> 32
            else -> -1
        }

    private fun ByteArray.toLowerHex(): String =
        buildString(size * 2) {
            for (byte in this@toLowerHex) {
                val value = byte.toInt() and 0xFF
                append(HEX_CHARS[value ushr 4])
                append(HEX_CHARS[value and 0x0F])
            }
        }

    private const val CHECKSUM_HEADER_PREFIX = "X-Sdkman-Checksum-"
    private const val CONFLICTING_CHECKSUM_SENTINEL = "<conflicting-checksum-headers>"
    private const val HEX_CHARS = "0123456789abcdef"
}
