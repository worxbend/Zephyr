package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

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
        val etcDir = sdkmanHome.resolve("etc")
        val configFile = etcDir.resolve("config")
        if (Files.isSymbolicLink(etcDir)) {
            ZephyrLogger.warn("Refusing to read SDKMAN config from symlinked etc directory.")
            return SdkmanConfig.Default
        }
        return try {
            val attrs =
                try {
                    Files.readAttributes(configFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    return SdkmanConfig.Default
                }
            if (attrs.isSymbolicLink || !attrs.isRegularFile) {
                ZephyrLogger.warn("Ignoring unsafe SDKMAN etc/config file.")
                return SdkmanConfig.Default
            }
            if (attrs.size() > MAX_CONFIG_FILE_BYTES) {
                ZephyrLogger.warn("Ignoring oversized SDKMAN etc/config file (${attrs.size()} bytes).")
                return SdkmanConfig.Default
            }
            val content = AtomicDocumentStore(configFile).read() ?: return SdkmanConfig.Default
            if (content.toByteArray(StandardCharsets.UTF_8).size.toLong() > MAX_CONFIG_FILE_BYTES) {
                ZephyrLogger.warn("Ignoring oversized SDKMAN etc/config payload.")
                return SdkmanConfig.Default
            }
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
        val etcDir = sdkmanHome.resolve("etc")
        if (Files.isSymbolicLink(etcDir)) {
            throw IOException("Refusing to write SDKMAN config inside symlinked etc directory.")
        }
        if (Files.exists(etcDir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(etcDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("SDKMAN etc path is not a directory.")
        }
        val configFile = etcDir.resolve("config")
        val existingAttrs =
            try {
                Files.readAttributes(configFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            }
        if (existingAttrs != null) {
            if (existingAttrs.isSymbolicLink || !existingAttrs.isRegularFile) {
                throw IOException("Unsafe SDKMAN etc/config: not a regular file.")
            }
            if (existingAttrs.size() > MAX_CONFIG_FILE_BYTES) {
                throw IOException("SDKMAN etc/config exceeds maximum allowed size ($MAX_CONFIG_FILE_BYTES bytes).")
            }
        }
        val store = AtomicDocumentStore(configFile)
        val existingContent =
            try {
                store.read()
            } catch (exception: IllegalStateException) {
                throw IOException("Unsafe SDKMAN etc/config: ${exception.message}", exception)
            }
        if (existingContent != null && existingContent.toByteArray(StandardCharsets.UTF_8).size.toLong() > MAX_CONFIG_FILE_BYTES) {
            throw IOException("SDKMAN etc/config exceeds maximum allowed size ($MAX_CONFIG_FILE_BYTES bytes).")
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
        if (payload.toByteArray(StandardCharsets.UTF_8).size.toLong() > MAX_CONFIG_FILE_BYTES) {
            throw IOException("Updated SDKMAN etc/config exceeds maximum allowed size ($MAX_CONFIG_FILE_BYTES bytes).")
        }
        try {
            store.replace(payload)
        } catch (exception: IllegalStateException) {
            throw IOException("Unable to write SDKMAN etc/config: ${exception.message}", exception)
        }
    }

    private fun validateUpdates(updates: Map<String, String>): Map<String, String> {
        val normalized = linkedMapOf<String, String>()
        updates.forEach { (rawKey, value) ->
            require('\r' !in rawKey && '\n' !in rawKey && '\u0000' !in rawKey) {
                "SDKMAN config key must not contain line breaks or NUL characters."
            }
            require('=' !in rawKey) {
                "SDKMAN config key must not contain '='."
            }
            val key = rawKey.trim()
            require(key.isNotEmpty() && !key.startsWith("#")) {
                "SDKMAN config key must not be blank or start with '#'."
            }
            require('\r' !in value && '\n' !in value && '\u0000' !in value) {
                "SDKMAN config value must not contain line breaks or NUL characters."
            }
            normalized[key] = value
        }
        return normalized
    }

    companion object {
        internal const val MAX_CONFIG_FILE_BYTES = 1L * 1024 * 1024
    }
}
