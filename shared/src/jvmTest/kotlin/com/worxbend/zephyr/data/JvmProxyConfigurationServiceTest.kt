package com.worxbend.zephyr.data

import com.worxbend.zephyr.InMemoryPreferences
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmProxyConfigurationServiceTest {
    @Test
    fun passwordUsesSecretStoreAndOnlyEncodedProxyReachesChildEnvironment() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8443, "build user"), "p@ss word").success)
            assertEquals("http://build%20user:p%40ss%20word@proxy.example.com:8443", service.environment()["HTTPS_PROXY"])
            assertTrue(service.load().hasStoredPassword)
            assertFalse(preferences.values.values.any { it.contains("p@ss word") })
        }

    @Test
    fun changedIdentityNeverReusesPreviousCredentialWithoutReplacement() =
        runBlocking {
            val original = ProxyConfiguration(true, "proxy.example.com", 8443, "build user")
            for (changed in listOf(
                original.copy(host = "other.example.com"),
                original.copy(port = 8080),
                original.copy(username = "other"),
            )) {
                val service = JvmProxyConfigurationService(InMemoryPreferences(), RecordingProxySecrets())
                assertTrue(service.save(original, "synthetic-old-credential").success)
                assertTrue(service.save(changed, null).success)
                assertFalse(service.load().hasStoredPassword)
                assertTrue(service.environment().values.none { "synthetic-old-credential" in it })
            }
        }

    @Test
    fun unavailableSecretServiceRefusesPasswordWithoutSavingCoordinates() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val service = JvmProxyConfigurationService(preferences, RecordingProxySecrets(canWrite = false))
            assertFalse(service.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), "synthetic").success)
            assertEquals("", service.load().host)
        }

    @Test
    fun sameNormalizedIdentityKeepsPasswordAndEnableToggleIsNotIdentity() =
        runBlocking {
            val service = JvmProxyConfigurationService(InMemoryPreferences(), RecordingProxySecrets())
            val original = ProxyConfiguration(true, "PROXY.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic").success)
            assertTrue(service.save(original.copy(host = "proxy.example.com", enabled = false), null).success)
            assertTrue(service.load().hasStoredPassword)
            assertTrue(service.environment().isEmpty())
            assertTrue(service.save(original.copy(host = "proxy.example.com"), null).success)
            assertTrue(service.environment().values.all { ":synthetic@" in it })
        }

    @Test
    fun legacyUnboundSecretsAreNotReadOrAttachedToLegacyCoordinates() =
        runBlocking {
            val preferences = InMemoryPreferences()
            preferences.putBoolean("proxy-enabled", true)
            preferences.put("proxy-host", "legacy.example.com")
            preferences.put("proxy-username", "legacy-user")
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertFalse(service.load().hasStoredPassword)
            assertTrue(service.environment().values.none { ":synthetic@" in it })
            assertEquals(0, secrets.reads)
        }

    @Test
    fun failedLookupIsVisibleAndPreventsCommandEnvironmentCreation() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(InMemoryPreferences(), secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8080, "fixture-user"), "synthetic").success)
            for (lookup in listOf(ProxySecretLookup.Unavailable, ProxySecretLookup.Failed)) {
                secrets.lookupOverride = lookup
                assertEquals(lookup.status(), service.load().credentialStatus)
                assertFalse(service.load().hasStoredPassword)
                kotlin.test.assertFailsWith<IllegalStateException> { service.environment() }
                assertFalse(service.clearPassword().success)
            }
        }

    @Test
    fun successfulClearExitWithoutMissingReadbackIsNotSuccess() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(InMemoryPreferences(), secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8080, "fixture-user"), "synthetic").success)
            secrets.clearDoesNothing = true
            assertFalse(service.clearPassword().success)
            assertTrue(service.load().hasStoredPassword)
            secrets.clearDoesNothing = false
            assertTrue(service.clearPassword().success)
            assertFalse(service.load().hasStoredPassword)
        }

    @Test
    fun settingsFailureRestoresPreviousCredentialAndDeletesStagedReplacement() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)
            preferences.failOnFlush = preferences.flushCalls + 2 // Intent persisted; fail the actual settings commit.
            val failed = service.save(original.copy(host = "new.example.com"), "synthetic-new")
            assertFalse(failed.success)
            assertFalse(failed.settingsSaved)
            assertFalse(failed.recoveryRequired)
            assertEquals("old.example.com", service.load().host)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
            assertEquals(1, secrets.values.size)
        }

    @Test
    fun committedIdentityChangeWithCleanupFailureIsHonestAndRetryableAfterReload() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(service.save(ProxyConfiguration(true, "old.example.com", 8080, "fixture-user"), "synthetic-old").success)
            secrets.clearDoesNothing = true
            val changed = ProxyConfiguration(true, "new.example.com", 8080, "fixture-user")
            val result = service.save(changed, null)
            assertFalse(result.success)
            assertTrue(result.settingsSaved)
            assertTrue(result.recoveryRequired)
            assertEquals("new.example.com", service.load().host)
            assertTrue(service.environment().values.none { "synthetic-old" in it })
            secrets.clearDoesNothing = false
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(reloaded.clearPassword().success)
            assertTrue(secrets.values.isEmpty(), "Obsolete secret must remain addressable for cleanup retry")
        }

    @Test
    fun failedSettingsRollbackAndFailedStagingCleanupRequireRecovery() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(service.save(ProxyConfiguration(true, "old.example.com", 8080, "fixture-user"), "synthetic-old").success)
            preferences.failFlush = true
            secrets.clearDoesNothing = true
            val result = service.save(ProxyConfiguration(true, "new.example.com", 8080, "fixture-user"), "synthetic-new")
            assertFalse(result.success)
            assertTrue(result.recoveryRequired)
            assertFalse(result.message.contains("synthetic-new"))
        }

    @Test
    fun ambiguousSecretWriteFailureRestoresPreviousActiveCredential() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val configuration = ProxyConfiguration(true, "proxy.example.com", 8080, "fixture-user")
            assertTrue(service.save(configuration, "synthetic-old").success)
            secrets.writeAppliedButFailed = true
            val failed = service.save(configuration, "synthetic-new")
            assertFalse(failed.success)
            assertFalse(failed.recoveryRequired)
            assertEquals(1, secrets.values.size)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
        }

    @Test
    fun stagingCleanupFailureSurvivesReloadWithoutBecomingActive() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val configuration = ProxyConfiguration(true, "proxy.example.com", 8080, "fixture-user")
            assertTrue(service.save(configuration, "synthetic-old").success)
            secrets.writeAppliedButFailed = true
            secrets.clearDoesNothing = true
            val failed = service.save(configuration, "synthetic-new")
            assertFalse(failed.success)
            assertTrue(failed.recoveryRequired)
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(reloaded.load().pendingCredentialCleanup)
            assertTrue(reloaded.environment().values.all { ":synthetic-old@" in it })
            secrets.clearDoesNothing = false
            assertTrue(reloaded.clearPassword().success)
            assertTrue(secrets.values.isEmpty())
        }

    @Test
    fun cancellationDuringStagingRetainsPreviousCoordinatesAndCleansNewSecret() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val configuration = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(configuration, "synthetic-old").success)
            secrets.writeGate = kotlinx.coroutines.CompletableDeferred()
            val job =
                launch {
                    service.save(configuration.copy(host = "new.example.com"), "synthetic-new")
                    error("Cancellation was swallowed")
                }
            secrets.writeEntered.await()
            job.cancel()
            job.join()
            assertEquals(1, secrets.values.size)
            assertEquals("old.example.com", service.load().host)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
        }

    @Test
    fun passwordCannotBeStoredWithoutDestinationEvenWhenProxyDisabled() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertFalse(service.save(ProxyConfiguration(), "synthetic").success)
            assertTrue(preferences.values.isEmpty())
            assertTrue(secrets.values.isEmpty())
        }

    @Test
    fun silentSettingsWriteLossIsNotReportedAsSaved() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)
            preferences.ignoreNextPut = true
            val result = service.save(original.copy(host = "new.example.com"), null)
            assertFalse(result.success)
            assertEquals("old.example.com", service.load().host)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
        }

    @Test
    fun oversizedAndCorruptSnapshotsDoNotChangeSecrets() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertFalse(service.save(ProxyConfiguration(true, "x".repeat(9000), 8080, "fixture-user"), "synthetic").success)
            assertTrue(preferences.values.isEmpty())
            assertTrue(secrets.values.isEmpty())
            preferences.put("proxy-snapshot-v1", "corrupt-fixture")
            assertFalse(service.save(ProxyConfiguration(true, "proxy.example.com", 8080), null).success)
            assertEquals("corrupt-fixture", preferences.get("proxy-snapshot-v1", ""))
            val failure = kotlin.test.assertFailsWith<IllegalStateException> { service.environment() }
            kotlin.test.assertNotNull(failure.cause, "Corrupt snapshot failure should retain original cause")
            Unit
        }

    @Test
    fun rejectsHostDelimitersHyphenEdgesAndDelControlCharactersOnSave() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val invalidConfigs =
                listOf(
                    ProxyConfiguration(true, "proxy.example.com?a=1", 8080, "alex"),
                    ProxyConfiguration(true, "proxy.example.com#frag", 8080, "alex"),
                    ProxyConfiguration(true, "proxy\\evil", 8080, "alex"),
                    ProxyConfiguration(true, "proxy%2f.example.com", 8080, "alex"),
                    ProxyConfiguration(true, "proxy\"evil", 8080, "alex"),
                    ProxyConfiguration(true, "proxy'evil", 8080, "alex"),
                    ProxyConfiguration(true, "-proxy.example.com", 8080, "alex"),
                    ProxyConfiguration(true, "proxy.example.com-", 8080, "alex"),
                    ProxyConfiguration(true, "proxy\u007F.example.com", 8080, "alex"),
                    ProxyConfiguration(true, "proxy.example.com", 8080, "alex\u007F"),
                )
            invalidConfigs.forEach { config ->
                val result = service.save(config, "synthetic")
                assertFalse(result.success, "Expected rejection for $config")
            }
            assertTrue(preferences.values.isEmpty())
            assertTrue(secrets.values.isEmpty())
        }

    @Test
    fun rejectsPasswordControlCharactersUpfrontWithoutMutatingPreferencesOrSecrets() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            val invalidPasswords =
                listOf(
                    "secret\u0000tail",
                    "secret\r\ntail",
                    "secret\ntail",
                    "secret\u007Ftail",
                    "secret\u0085tail",
                )
            invalidPasswords.forEach { password ->
                val result = service.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), password)
                assertFalse(result.success, "Expected control-character password to be rejected")
                assertFalse(result.message.contains("secret"), "Validation error must be secret-free")
                assertFalse(result.message.contains("tail"), "Validation error must be secret-free")
            }
            assertTrue(preferences.values.isEmpty())
            assertTrue(secrets.values.isEmpty())
            assertEquals(0, secrets.reads)
        }

    @Test
    fun failedClearPasswordFlushRollsBackInMemorySnapshotSoRetryDoesNotReportFakeSuccess() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), "synthetic").success)
            val snapshotBeforeClear = preferences.get("proxy-snapshot-v1", null)

            preferences.failFlush = true
            val firstClear = service.clearPassword()
            assertFalse(firstClear.success)
            assertTrue(firstClear.recoveryRequired)
            assertEquals(snapshotBeforeClear, preferences.get("proxy-snapshot-v1", null))

            // Retrying while backing store is still failing must NOT turn into fake success.
            val secondClear = service.clearPassword()
            assertFalse(secondClear.success)
            assertTrue(secondClear.recoveryRequired)
            assertEquals(snapshotBeforeClear, preferences.get("proxy-snapshot-v1", null))

            // Once backing store recovers, retry persists the cleared snapshot cleanly.
            preferences.failFlush = false
            val recoveredClear = service.clearPassword()
            assertTrue(recoveredClear.success)
            assertFalse(service.load().hasStoredPassword)
            assertFalse(service.load().pendingCredentialCleanup)
        }

    @Test
    fun invalidLegacyProxyConfigurationIsSanitizedWhileRetainingLegacyCleanup() =
        runBlocking {
            val preferences = InMemoryPreferences()
            preferences.putBoolean("proxy-enabled", true)
            preferences.put("proxy-host", "http://bad.example.com/path")
            preferences.putInt("proxy-port", 99_999)
            preferences.put("proxy-username", "legacy\nuser")
            val secrets = RecordingProxySecrets()
            secrets.values[ProxyCredentialBinding.Legacy] = "legacy-secret"
            val service = JvmProxyConfigurationService(preferences, secrets)

            val loaded = service.load()
            assertFalse(loaded.enabled)
            assertEquals("", loaded.host)
            assertEquals(8080, loaded.port)
            assertEquals("", loaded.username)
            assertTrue(loaded.pendingCredentialCleanup)
            assertTrue(service.environment().isEmpty())

            // Clearing legacy password persists the sanitized snapshot and reads back cleanly.
            assertTrue(service.clearPassword().success)
            assertTrue(secrets.values.isEmpty())
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            val afterClear = reloaded.load()
            assertFalse(afterClear.enabled)
            assertEquals("", afterClear.host)
            assertFalse(afterClear.pendingCredentialCleanup)
        }

    private class RecordingProxySecrets(
        private val canWrite: Boolean = true,
    ) : ProxySecretStore {
        val values = mutableMapOf<ProxyCredentialBinding, String>()
        var lookupOverride: ProxySecretLookup? = null
        var clearDoesNothing = false
        var writeAppliedButFailed = false
        var writeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val writeEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        var reads = 0

        override suspend fun read(binding: ProxyCredentialBinding): ProxySecretLookup {
            reads++
            return lookupOverride ?: values[binding]?.let { ProxySecretLookup.Found(it) } ?: ProxySecretLookup.Missing
        }

        override suspend fun write(
            binding: ProxyCredentialBinding,
            secret: String,
        ): ProxySecretMutation {
            if (!canWrite) return ProxySecretMutation.Unavailable
            values[binding] = secret
            writeGate?.let {
                writeEntered.complete(Unit)
                it.await()
            }
            return if (writeAppliedButFailed) ProxySecretMutation.Failed else ProxySecretMutation.Succeeded
        }

        override suspend fun clear(binding: ProxyCredentialBinding): ProxySecretMutation {
            if (!clearDoesNothing) values.remove(binding)
            return ProxySecretMutation.Succeeded
        }
    }
}
