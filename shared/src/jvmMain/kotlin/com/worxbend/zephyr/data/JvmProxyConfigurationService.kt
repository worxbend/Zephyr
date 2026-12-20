package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.restoreKeyAfterFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.UTFDataFormatException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.prefs.Preferences

fun interface ProxyEnvironmentProvider {
    fun environment(): Map<String, String>

    suspend fun environmentAsync(): Map<String, String> = environment()
}

interface DesktopProxyConfigurationService :
    ProxyConfigurationService,
    ProxyEnvironmentProvider

/** Coordinates a single settings snapshot and identity-bound staged secrets. Not a cross-process transaction. */
internal class JvmProxyConfigurationService(
    private val preferences: Preferences = Preferences.userNodeForPackage(JvmProxyConfigurationService::class.java),
    private val secrets: ProxySecretStore = SecretToolProxyStore(),
    private val lock: Mutex = Mutex(),
) : DesktopProxyConfigurationService {
    override suspend fun load(): ProxyConfiguration =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val snapshot = readSnapshot()
                val lookup = snapshot.binding?.let { secrets.read(it) } ?: ProxySecretLookup.Missing
                snapshot.configuration.copy(
                    hasStoredPassword = lookup is ProxySecretLookup.Found,
                    credentialStatus = lookup.status(),
                    pendingCredentialCleanup = snapshot.pendingCleanup.isNotEmpty(),
                )
            }
        }

    override suspend fun save(
        configuration: ProxyConfiguration,
        newPassword: String?,
    ): ProxySaveResult = withContext(Dispatchers.IO) { lock.withLock { saveLocked(configuration, newPassword) } }

    private suspend fun saveLocked(
        configuration: ProxyConfiguration,
        newPassword: String?,
    ): ProxySaveResult {
        if (configuration.host.containsControlCharacters()) {
            return ProxySaveResult(false, "Proxy host cannot contain whitespace or control characters.")
        }
        if (configuration.username.containsControlCharacters()) {
            return ProxySaveResult(false, "Proxy username contains invalid characters.")
        }
        val normalized = configuration.copy(host = configuration.host.trim(), username = configuration.username.trim())
        normalized.validationError()?.let { return ProxySaveResult(false, it) }
        if (newPassword != null && newPassword.containsControlCharacters()) {
            return ProxySaveResult(false, "Proxy password cannot contain control characters or line breaks.")
        }
        if (!newPassword.isNullOrEmpty() && normalized.host.isBlank()) {
            return ProxySaveResult(false, "Proxy host is required to bind a password to its destination.")
        }
        if (!newPassword.isNullOrEmpty() && normalized.username.isBlank()) {
            // A password is only ever sent as `user:password@`; without a username it would be stored but never used.
            return ProxySaveResult(false, "Enter a proxy username to store a password.")
        }
        val previous =
            try {
                readSnapshot()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logProxyFailure("read-snapshot", failure)
                return ProxySaveResult(false, "Proxy settings could not be read; no changes were made.")
            }
        val previousEncoded = preferences.get(SNAPSHOT, null)
        val identity = ProxyIdentity.of(normalized)
        val replacement = newPassword?.takeIf { it.isNotEmpty() }
        val binding =
            if (replacement != null) {
                ProxyCredentialBinding(identity, UUID.randomUUID().toString())
            } else {
                previous.binding?.takeIf { it.identity == identity }
            }
        val obsolete = previous.binding?.takeIf { it != binding }
        val next = Snapshot(normalized, binding, (previous.pendingCleanup + listOfNotNull(obsolete)).distinct())
        val intent =
            if (replacement != null && binding != null) {
                previous.copy(pendingCleanup = (previous.pendingCleanup + binding).distinct())
            } else {
                previous
            }
        // Validate both complete records before a setting or secret is changed.
        try {
            encode(next)
            encode(intent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SnapshotStorageLimitException) {
            logProxyFailure("encode-snapshot-limit", failure)
            return ProxySaveResult(false, "Proxy settings exceed the supported storage limit.")
        } catch (failure: Exception) {
            logProxyFailure("encode-snapshot", failure)
            return ProxySaveResult(false, "Proxy settings could not be encoded; no changes were made.")
        }
        var staged: ProxyCredentialBinding? = null
        var committed = false
        try {
            if (replacement != null && binding != null) {
                // Persist a cleanup-only address first so crashes/ambiguous writes remain recoverable.
                persist(intent)
                staged = binding
                val written = secrets.write(binding, replacement)
                val verified = if (written == ProxySecretMutation.Succeeded) secrets.read(binding) else null
                check(verified is ProxySecretLookup.Found && verified.secret == replacement)
            }
            persist(next)
            committed = true
            val remaining = next.pendingCleanup.filterNot { deleteVerified(it) }
            if (remaining.isNotEmpty()) {
                if (remaining.size < next.pendingCleanup.size) {
                    persist(next.copy(pendingCleanup = remaining))
                }
                // Retain unverified cleanup addresses until absence is verified.
                return ProxySaveResult(
                    false,
                    "Proxy settings saved, but previous password clearance could not be verified.",
                    settingsSaved = true,
                    recoveryRequired = true,
                )
            }
            if (next.pendingCleanup.isNotEmpty()) persist(next.copy(pendingCleanup = emptyList()))
            return ProxySaveResult(true, "Proxy configuration saved.")
        } catch (cancelled: CancellationException) {
            if (!committed) rollbackBeforeRethrow(cancelled, previous, previousEncoded, staged)
            throw cancelled
        } catch (failure: Exception) {
            logProxyFailure(if (committed) "save-post-commit-cleanup" else "save-commit", failure)
            val restored = if (!committed) withContext(NonCancellable) { rollback(previous, previousEncoded, staged) } else false
            return ProxySaveResult(
                false,
                if (committed) {
                    "Proxy settings saved, but secret cleanup needs retry."
                } else {
                    "Proxy update could not be verified; settings were restored where possible. Reload before retrying."
                },
                settingsSaved = committed,
                recoveryRequired = !restored,
            )
        } catch (failure: Throwable) {
            if (!committed) rollbackBeforeRethrow(failure, previous, previousEncoded, staged)
            throw failure
        }
    }

    private suspend fun rollbackBeforeRethrow(
        primaryFailure: Throwable,
        previous: Snapshot,
        previousEncoded: String?,
        staged: ProxyCredentialBinding?,
    ) {
        try {
            withContext(NonCancellable) {
                rollback(previous, previousEncoded, staged)
            }
        } catch (rollbackFailure: Throwable) {
            if (rollbackFailure !== primaryFailure) {
                primaryFailure.addSuppressed(rollbackFailure)
            }
        }
    }

    private suspend fun rollback(
        previous: Snapshot,
        previousEncoded: String?,
        staged: ProxyCredentialBinding?,
    ): Boolean {
        val cleaned = staged == null || deleteVerified(staged)
        val restored =
            try {
                if (cleaned) {
                    if (previousEncoded == null) preferences.remove(SNAPSHOT) else preferences.put(SNAPSHOT, previousEncoded)
                    preferences.flush()
                    check(preferences.get(SNAPSHOT, null) == previousEncoded)
                } else {
                    // Keep the previous active identity and a cleanup-only staging address.
                    persist(previous.copy(pendingCleanup = (previous.pendingCleanup + listOfNotNull(staged)).distinct()))
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logProxyFailure("rollback-preferences", failure)
                false
            }
        return cleaned && restored
    }

    private fun persist(snapshot: Snapshot) {
        val encoded = encode(snapshot)
        val priorEncoded = preferences.get(SNAPSHOT, null)
        preferences.put(SNAPSHOT, encoded)
        try {
            preferences.flush()
            check(preferences.get(SNAPSHOT, null) == encoded)
        } catch (primaryFailure: Throwable) {
            preferences.restoreKeyAfterFailure(SNAPSHOT, priorEncoded, primaryFailure)
            throw primaryFailure
        }
    }

    override suspend fun clearPassword(): ProxySaveResult =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val snapshot =
                    try {
                        readSnapshot()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        logProxyFailure("clear-read-snapshot", failure)
                        return@withLock ProxySaveResult(false, "Proxy settings could not be read; password clearance was not verified.")
                    }
                val bindings = (snapshot.pendingCleanup + listOfNotNull(snapshot.binding)).distinct()
                val remaining = bindings.filterNot { deleteVerified(it) }
                if (remaining.isNotEmpty()) {
                    if (remaining.size < bindings.size) {
                        val updatedSnapshot =
                            snapshot.copy(
                                binding = snapshot.binding?.takeIf { it in remaining },
                                pendingCleanup = remaining.filterNot { it == snapshot.binding },
                            )
                        try {
                            persist(updatedSnapshot)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            logProxyFailure("clear-persist-partial-snapshot", failure)
                        }
                    }
                    return@withLock ProxySaveResult(
                        false,
                        "Stored proxy password clearance could not be verified.",
                        recoveryRequired = true,
                    )
                }
                try {
                    if (bindings.isNotEmpty()) persist(snapshot.copy(binding = null, pendingCleanup = emptyList()))
                    ProxySaveResult(true, "Stored proxy password cleared.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logProxyFailure("clear-persist-snapshot", failure)
                    ProxySaveResult(false, "Password absence was verified, but settings cleanup needs retry.", recoveryRequired = true)
                }
            }
        }

    private suspend fun deleteVerified(binding: ProxyCredentialBinding): Boolean =
        try {
            when (secrets.read(binding)) {
                ProxySecretLookup.Missing -> {
                    true
                }

                is ProxySecretLookup.Found -> {
                    secrets.clear(binding) == ProxySecretMutation.Succeeded &&
                        secrets.read(binding) == ProxySecretLookup.Missing
                }

                ProxySecretLookup.Unavailable, ProxySecretLookup.Failed -> {
                    false
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logProxyFailure("delete-verified-secret", failure)
            false
        }

    override suspend fun environmentAsync(): Map<String, String> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val snapshot = readSnapshot()
                val configuration = snapshot.configuration
                if (!configuration.enabled || configuration.validationError() != null) return@withLock emptyMap()
                // Credentials are only sent with a username, so a legacy blank-username binding is never read:
                // an unreachable keyring must not fail commands for a password that would not be used.
                val usedBinding = snapshot.binding?.takeIf { configuration.username.isNotBlank() }
                val password =
                    when (val binding = usedBinding) {
                        null -> {
                            null
                        }

                        else -> {
                            when (val lookup = secrets.read(binding)) {
                                is ProxySecretLookup.Found -> {
                                    lookup.secret
                                }

                                ProxySecretLookup.Missing -> {
                                    throw IllegalStateException(
                                        "Stored proxy credential is missing; command environment was not created.",
                                    )
                                }

                                ProxySecretLookup.Unavailable, ProxySecretLookup.Failed -> {
                                    throw IllegalStateException(
                                        "Proxy credential lookup failed; command environment was not created.",
                                    )
                                }
                            }
                        }
                    }
                val credentials =
                    when {
                        configuration.username.isBlank() -> ""
                        password == null -> "${configuration.username.urlEncoded()}@"
                        else -> "${configuration.username.urlEncoded()}:${password.urlEncoded()}@"
                    }
                val proxy = "http://$credentials${configuration.host}:${configuration.port}"
                mapOf("HTTP_PROXY" to proxy, "HTTPS_PROXY" to proxy, "http_proxy" to proxy, "https_proxy" to proxy)
            }
        }

    /** Synchronous factory callback stays source compatible, but backend work remains deadline-bound. */
    override fun environment(): Map<String, String> = runBlocking { environmentAsync() }

    private data class Snapshot(
        val configuration: ProxyConfiguration,
        val binding: ProxyCredentialBinding?,
        val pendingCleanup: List<ProxyCredentialBinding> = emptyList(),
    )

    private fun readSnapshot(): Snapshot {
        val encoded = preferences.get(SNAPSHOT, null)
        if (encoded == null) {
            // Legacy global vault entries have no trustworthy identity. Never attach them to these coordinates.
            val legacyConfiguration =
                ProxyConfiguration(
                    enabled = preferences.getBoolean("proxy-enabled", false),
                    host = preferences.get("proxy-host", ""),
                    port = preferences.getInt("proxy-port", 8080),
                    username = preferences.get("proxy-username", ""),
                )
            val sanitizedConfiguration =
                if (legacyConfiguration.validationError() == null) {
                    legacyConfiguration
                } else {
                    ProxyConfiguration()
                }
            return Snapshot(
                sanitizedConfiguration,
                null,
                if (preferences.get("proxy-host", null) != null) listOf(ProxyCredentialBinding.Legacy) else emptyList(),
            )
        }
        try {
            check(encoded.length <= Preferences.MAX_VALUE_LENGTH)
            val bytes = Base64.getDecoder().decode(encoded)
            check(Base64.getEncoder().encodeToString(bytes) == encoded)
            return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                check(input.readInt() == 1)
                val configuration = ProxyConfiguration(input.readBoolean(), input.readUTF(), input.readInt(), input.readUTF())
                val revision = input.readUTF()
                val cleanupCount = input.readInt()
                check(cleanupCount in 0..MAX_PENDING_CLEANUP)
                val cleanup =
                    List(cleanupCount) {
                        ProxyCredentialBinding(ProxyIdentity(input.readUTF(), input.readInt(), input.readUTF()), input.readUTF())
                    }
                check(input.available() == 0)
                check(configuration.validationError() == null)
                if (revision.isNotEmpty()) {
                    check(configuration.host.isNotBlank())
                    UUID.fromString(revision)
                }
                cleanup.forEach {
                    if (it != ProxyCredentialBinding.Legacy) {
                        UUID.fromString(it.revision)
                        check(ProxyConfiguration(true, it.identity.host, it.identity.port, it.identity.username).validationError() == null)
                    }
                }
                val binding = revision.takeIf { it.isNotEmpty() }?.let { ProxyCredentialBinding(ProxyIdentity.of(configuration), it) }
                check(binding !in cleanup)
                check(cleanup.distinct().size == cleanup.size)
                Snapshot(configuration, binding, cleanup)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException("Proxy settings snapshot is invalid.", failure)
        }
    }

    private fun encode(snapshot: Snapshot): String {
        check(snapshot.configuration.validationError() == null) {
            "Cannot encode invalid proxy configuration snapshot."
        }
        if (snapshot.pendingCleanup.size > MAX_PENDING_CLEANUP) {
            throw SnapshotStorageLimitException("Pending proxy credential cleanup count exceeds limit.")
        }
        val output = ByteArrayOutputStream()
        try {
            DataOutputStream(output).use {
                it.writeInt(1)
                it.writeBoolean(snapshot.configuration.enabled)
                it.writeUTF(snapshot.configuration.host)
                it.writeInt(snapshot.configuration.port)
                it.writeUTF(snapshot.configuration.username)
                it.writeUTF(snapshot.binding?.revision.orEmpty())
                it.writeInt(snapshot.pendingCleanup.size)
                snapshot.pendingCleanup.forEach { binding ->
                    it.writeUTF(binding.identity.host)
                    it.writeInt(binding.identity.port)
                    it.writeUTF(binding.identity.username)
                    it.writeUTF(binding.revision)
                }
            }
        } catch (failure: UTFDataFormatException) {
            throw SnapshotStorageLimitException("Proxy settings field exceeds UTF storage limit.", failure)
        }
        val encoded = Base64.getEncoder().encodeToString(output.toByteArray())
        if (encoded.length > Preferences.MAX_VALUE_LENGTH) {
            throw SnapshotStorageLimitException("Encoded proxy snapshot exceeds Preferences.MAX_VALUE_LENGTH.")
        }
        return encoded
    }

    private fun logProxyFailure(
        operation: String,
        failure: Throwable,
    ) {
        val exceptionType = failure::class.simpleName ?: failure.javaClass.name
        ZephyrLogger.warn("Proxy configuration $operation failed ($exceptionType).")
    }

    private class SnapshotStorageLimitException(
        message: String,
        cause: Throwable? = null,
    ) : IllegalStateException(message, cause)

    private fun String.urlEncoded(): String = URLEncoder.encode(this, StandardCharsets.UTF_8).replace("+", "%20")

    private companion object {
        const val SNAPSHOT = "proxy-snapshot-v1"
        const val MAX_PENDING_CLEANUP = 64
    }
}

fun createDesktopProxyConfigurationService(): DesktopProxyConfigurationService = JvmProxyConfigurationService()

actual fun createProxyConfigurationService(): ProxyConfigurationService = createDesktopProxyConfigurationService()
