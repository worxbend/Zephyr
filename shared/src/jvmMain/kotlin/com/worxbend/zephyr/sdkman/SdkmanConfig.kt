package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

data class SdkmanConfig(
    val checksumEnable: Boolean = true,
    val offlineMode: Boolean = false,
    val healthcheckEnable: Boolean = true,
    val rosetta2Compatible: Boolean = false,
    val betaChannel: Boolean = false,
    val autoAnswer: Boolean = false,
    val autoEnv: Boolean = false,
    val debugMode: Boolean = false,
    val insecureSslRequested: Boolean = false,
    val connectTimeoutSeconds: Int = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val maxTimeSeconds: Int = DEFAULT_MAX_TIME_SECONDS,
    val retryCount: Int = DEFAULT_RETRY_COUNT,
    val retryMaxTimeSeconds: Int = DEFAULT_RETRY_MAX_TIME_SECONDS,
    val rawValues: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 7
        const val DEFAULT_MAX_TIME_SECONDS = 10
        const val DEFAULT_RETRY_COUNT = 0
        const val DEFAULT_RETRY_MAX_TIME_SECONDS = 60

        val Default = SdkmanConfig()

        private const val MIN_TIMEOUT_SECONDS = 1
        private const val MAX_CONNECT_TIMEOUT_SECONDS = 120
        private const val MAX_REQUEST_TIMEOUT_SECONDS = 600
        private const val MAX_RETRY_COUNT = 5

        fun parse(content: String): SdkmanConfig {
            val entries = linkedMapOf<String, String>()
            content.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val separator = line.indexOf('=')
                if (separator <= 0) return@forEach
                val key = line.substring(0, separator).trim()
                val value =
                    line
                        .substring(separator + 1)
                        .trim()
                        .removeSurrounding("\"")
                        .removeSurrounding("'")
                if (key.isNotEmpty()) {
                    entries[key] = value
                }
            }
            return SdkmanConfig(
                checksumEnable = entries.booleanOrDefault("sdkman_checksum_enable", true),
                offlineMode = entries.booleanOrDefault("sdkman_offline_mode", false),
                healthcheckEnable = entries.booleanOrDefault("sdkman_healthcheck_enable", true),
                rosetta2Compatible = entries.booleanOrDefault("sdkman_rosetta2_compatible", false),
                betaChannel = entries.booleanOrDefault("sdkman_beta_channel", false),
                autoAnswer = entries.booleanOrDefault("sdkman_auto_answer", false),
                autoEnv = entries.booleanOrDefault("sdkman_auto_env", false),
                debugMode = entries.booleanOrDefault("sdkman_debug_mode", false),
                insecureSslRequested = entries.booleanOrDefault("sdkman_insecure_ssl", false),
                connectTimeoutSeconds =
                    entries
                        .intOrDefault("sdkman_curl_connect_timeout", DEFAULT_CONNECT_TIMEOUT_SECONDS)
                        .coerceIn(MIN_TIMEOUT_SECONDS, MAX_CONNECT_TIMEOUT_SECONDS),
                maxTimeSeconds =
                    entries
                        .intOrDefault("sdkman_curl_max_time", DEFAULT_MAX_TIME_SECONDS)
                        .coerceIn(MIN_TIMEOUT_SECONDS, MAX_REQUEST_TIMEOUT_SECONDS),
                retryCount =
                    entries
                        .intOrDefault("sdkman_curl_retry", DEFAULT_RETRY_COUNT)
                        .coerceIn(0, MAX_RETRY_COUNT),
                retryMaxTimeSeconds =
                    entries
                        .intOrDefault("sdkman_curl_retry_max_time", DEFAULT_RETRY_MAX_TIME_SECONDS)
                        .coerceIn(MIN_TIMEOUT_SECONDS, MAX_REQUEST_TIMEOUT_SECONDS),
                rawValues = entries.toMap(),
            )
        }

        fun defaultConfigContent(): String =
            """
            sdkman_auto_answer=false
            sdkman_auto_complete=true
            sdkman_auto_env=false
            sdkman_beta_channel=false
            sdkman_checksum_enable=true
            sdkman_colour_enable=true
            sdkman_curl_connect_timeout=$DEFAULT_CONNECT_TIMEOUT_SECONDS
            sdkman_curl_max_time=$DEFAULT_MAX_TIME_SECONDS
            sdkman_debug_mode=false
            sdkman_healthcheck_enable=true
            sdkman_insecure_ssl=false
            sdkman_native_enable=true
            sdkman_selfupdate_feature=true
            """.trimIndent() + "\n"

        private fun Map<String, String>.booleanOrDefault(
            key: String,
            defaultValue: Boolean,
        ): Boolean =
            when (this[key]?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> defaultValue
            }

        private fun Map<String, String>.intOrDefault(
            key: String,
            defaultValue: Int,
        ): Int = this[key]?.toIntOrNull() ?: defaultValue
    }
}

internal class SdkmanConfigStore {
    fun load(sdkmanHome: Path): SdkmanConfig {
        val normalizedHome = sdkmanHome.toAbsolutePath().normalize()
        if (!Files.exists(normalizedHome, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(normalizedHome)) {
            return SdkmanConfig.Default
        }
        val canonicalHome =
            try {
                requireCanonicalSdkmanHome(normalizedHome)
            } catch (exception: IOException) {
                ZephyrLogger.warn("Refusing to read SDKMAN config from unsafe SDKMAN home (${exception.message}).")
                return SdkmanConfig.Default
            }
        val etcDir = canonicalHome.resolve("etc")
        val configFile = etcDir.resolve("config")
        if (Files.isSymbolicLink(etcDir)) {
            ZephyrLogger.warn("Refusing to read SDKMAN config from symlinked etc directory.")
            return SdkmanConfig.Default
        }
        return try {
            val content =
                AtomicDocumentStore(configFile, maxBytes = MAX_CONFIG_FILE_BYTES).read()
                    ?: return SdkmanConfig.Default
            val parsed = SdkmanConfig.parse(content)
            if (parsed.insecureSslRequested) {
                ZephyrLogger.warn(
                    "etc/config requests sdkman_insecure_ssl=true, which Zephyr refuses for TLS security.",
                )
            }
            parsed
        } catch (exception: IllegalStateException) {
            ZephyrLogger.warn("Ignoring unsafe or oversized SDKMAN etc/config (${exception.message}).")
            SdkmanConfig.Default
        } catch (exception: IOException) {
            ZephyrLogger.warn("Unable to read SDKMAN etc/config; using defaults.", exception)
            SdkmanConfig.Default
        }
    }

    fun updateKeys(
        sdkmanHome: Path,
        updates: Map<String, String>,
    ) {
        val normalizedUpdates = validateUpdates(updates)
        val canonicalHome = requireCanonicalSdkmanHome(sdkmanHome)
        val etcDir = canonicalHome.resolve("etc")
        if (Files.isSymbolicLink(etcDir)) {
            throw IOException("Refusing to write SDKMAN config inside symlinked etc directory.")
        }
        if (Files.exists(etcDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(etcDir, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("SDKMAN etc path is not a directory.")
            }
        } else {
            Files.createDirectory(etcDir)
        }
        val configFile = etcDir.resolve("config")
        val existingContent =
            try {
                AtomicDocumentStore(configFile, maxBytes = MAX_CONFIG_FILE_BYTES).read()
            } catch (exception: IllegalStateException) {
                throw IOException("Unsafe or oversized SDKMAN etc/config: ${exception.message}", exception)
            }
        val existingLines = existingContent?.lines().orEmpty()
        val updatedKeys = normalizedUpdates.keys
        val remaining = normalizedUpdates.toMutableMap()
        val rewritten = mutableListOf<String>()
        for (rawLine in existingLines.dropLastWhile { it.isEmpty() }) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                rewritten += rawLine
                continue
            }
            val eq = rawLine.indexOf('=')
            if (eq <= 0) {
                rewritten += rawLine
                continue
            }
            val key = rawLine.substring(0, eq).trim()
            if (key in updatedKeys) {
                val replacement = remaining.remove(key)
                if (replacement != null) {
                    rewritten += "$key=$replacement"
                }
            } else {
                rewritten += rawLine
            }
        }
        remaining.forEach { (key, value) -> rewritten += "$key=$value" }
        val payload = if (rewritten.isEmpty()) "" else rewritten.joinToString("\n", postfix = "\n")
        writeSdkmanAtomicText(
            target = configFile,
            content = payload,
            maxBytes = MAX_CONFIG_FILE_BYTES,
        )
    }

    private fun validateUpdates(updates: Map<String, String>): Map<String, String> {
        val normalized = linkedMapOf<String, String>()
        updates.forEach { (rawKey, value) ->
            require(!rawKey.containsControlCharacters()) {
                "SDKMAN config key must not contain control characters."
            }
            require('=' !in rawKey) {
                "SDKMAN config key must not contain '='."
            }
            val key = rawKey.trim()
            require(key.isNotEmpty() && !key.startsWith("#")) {
                "SDKMAN config key must not be blank or start with '#'."
            }
            require(!value.containsControlCharacters()) {
                "SDKMAN config value must not contain control characters."
            }
            normalized[key] = value
        }
        return normalized
    }

    companion object {
        internal const val MAX_CONFIG_FILE_BYTES = 1L * 1024 * 1024
    }
}

internal fun requireCanonicalSdkmanHome(sdkmanHome: Path): Path {
    val normalized = sdkmanHome.toAbsolutePath().normalize()
    if (Files.isSymbolicLink(normalized)) {
        throw IOException("SDKMAN home path must not be a symbolic link.")
    }
    if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("SDKMAN home path is not a directory.")
    }
    val canonical = normalized.toRealPath()
    if (canonical != normalized) {
        throw IOException("SDKMAN home path resolves through a symbolic link.")
    }
    return canonical
}
