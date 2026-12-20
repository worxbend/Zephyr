package com.worxbend.zephyr.data

import com.worxbend.zephyr.InMemoryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.prefs.AbstractPreferences
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun passwordCannotBeStoredWithoutUsername() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)
            for (username in listOf("", "   ")) {
                val result = service.save(ProxyConfiguration(true, "proxy.example.com", 8080, username), "synthetic")
                assertFalse(result.success)
                assertFalse(result.settingsSaved)
                assertEquals("Enter a proxy username to store a password.", result.message)
            }
            assertTrue(preferences.values.isEmpty())
            assertTrue(secrets.values.isEmpty())
            assertEquals(0, secrets.reads)

            // Coordinates without a username still save when no password is supplied.
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8080, ""), null).success)
            assertTrue(secrets.values.isEmpty())
        }

    @Test
    fun legacyBlankUsernameBindingIsNotReadWhenBuildingEnvironment() =
        runBlocking {
            val expected = "http://proxy.example.com:8080"
            for (lookup in listOf(ProxySecretLookup.Unavailable, ProxySecretLookup.Failed, ProxySecretLookup.Missing)) {
                val preferences = InMemoryPreferences()
                preferences.put("proxy-snapshot-v1", encodedSnapshot("proxy.example.com", 8080, "", "6f1c2b9e-0d2a-4c55-9a51-8d1b3f0e7a42"))
                val secrets = RecordingProxySecrets()
                secrets.lookupOverride = lookup
                val service = JvmProxyConfigurationService(preferences, secrets)

                val environment = service.environmentAsync()

                assertEquals(
                    mapOf("HTTP_PROXY" to expected, "HTTPS_PROXY" to expected, "http_proxy" to expected, "https_proxy" to expected),
                    environment,
                )
                assertEquals(environment, service.environment())
                assertEquals(0, secrets.reads, "A password that is never sent must not be looked up ($lookup)")
            }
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

    @Test
    fun errorBeforeCommitRollsBackStagedSecretAndPreferencesAndRethrows() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val preferences =
                flushControlledPreferences { flushNumber ->
                    // Flushes 1-2: initial save; flush 3: intent; flush 4: commit.
                    if (flushNumber == 4) {
                        throw AssertionError("fatal commit error")
                    }
                }
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)

            val failure =
                assertFailsWith<AssertionError> {
                    service.save(original.copy(host = "new.example.com"), "synthetic-new")
                }
            assertEquals("fatal commit error", failure.message)
            assertEquals(1, secrets.values.size)
            assertEquals("old.example.com", service.load().host)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
        }

    @Test
    fun errorBeforeCommitAttachesSecondaryRollbackThrowableAsSuppressed() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val primaryError = AssertionError("primary commit error")
            val preferences =
                flushControlledPreferences { flushNumber ->
                    if (flushNumber == 4) {
                        secrets.clearError = AssertionError("rollback clear error")
                        throw primaryError
                    }
                }
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)

            val failure =
                assertFailsWith<AssertionError> {
                    service.save(original.copy(host = "new.example.com"), "synthetic-new")
                }
            assertEquals("primary commit error", failure.message)
            assertEquals(listOf("rollback clear error"), primaryError.suppressed.map { it.message })
        }

    @Test
    fun exceptionDuringSaveCompletesRollbackEvenWhenCoroutineIsCancelled() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val commitEntered = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            val preferences =
                flushControlledPreferences { flushNumber ->
                    if (flushNumber == 4) {
                        commitEntered.complete(Unit)
                        runBlocking { releaseCommit.await() }
                        throw java.util.prefs.BackingStoreException("commit failed after cancellation")
                    }
                }
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)

            val job =
                launch {
                    service.save(original.copy(host = "new.example.com"), "synthetic-new")
                }
            commitEntered.await()
            job.cancel()
            releaseCommit.complete(Unit)
            job.join()

            assertEquals(1, secrets.values.size)
            assertEquals("old.example.com", service.load().host)
            assertTrue(service.environment().values.all { ":synthetic-old@" in it })
        }

    @Test
    fun cancellationThrownInsideRollbackPreferencesIsRethrownRatherThanSwallowed() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val preferences =
                flushControlledPreferences { flushNumber ->
                    when (flushNumber) {
                        4 -> throw java.util.prefs.BackingStoreException("commit failure")
                        6 -> throw CancellationException("rollback cancelled")
                    }
                }
            val service = JvmProxyConfigurationService(preferences, secrets)
            val original = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(original, "synthetic-old").success)

            val failure =
                assertFailsWith<CancellationException> {
                    service.save(original.copy(host = "new.example.com"), "synthetic-new")
                }
            assertEquals("rollback cancelled", failure.message)
        }

    @Test
    fun missingBoundCredentialFailsClosedInEnvironmentAndEnvironmentAsync() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(InMemoryPreferences(), secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8443, "fixture-user"), "synthetic").success)

            // Simulate the stored secret disappearing out-of-band while the snapshot still holds a binding.
            secrets.values.clear()

            val asyncFailure = assertFailsWith<IllegalStateException> { service.environmentAsync() }
            assertEquals("Stored proxy credential is missing; command environment was not created.", asyncFailure.message)
            val syncFailure = assertFailsWith<IllegalStateException> { service.environment() }
            assertEquals("Stored proxy credential is missing; command environment was not created.", syncFailure.message)
        }

    @Test
    fun unboundUsernameOnlyProxyBuildsEnvironmentWithoutReadingSecrets() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(InMemoryPreferences(), secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8443, "build user"), null).success)
            assertEquals(0, secrets.reads)

            val asyncEnv = service.environmentAsync()
            val syncEnv = service.environment()

            assertEquals("http://build%20user@proxy.example.com:8443", asyncEnv["HTTPS_PROXY"])
            assertEquals(asyncEnv, syncEnv)
            assertEquals(0, secrets.reads)
        }

    @Test
    fun environmentAsyncHonoursCancellationWhileWaitingForSecretRead() =
        runBlocking {
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(InMemoryPreferences(), secrets)
            assertTrue(service.save(ProxyConfiguration(true, "proxy.example.com", 8443, "fixture-user"), "synthetic").success)

            secrets.readGate = CompletableDeferred()
            val job =
                launch {
                    service.environmentAsync()
                    error("Cancellation was swallowed")
                }
            secrets.readEntered.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            secrets.readGate = null
            assertEquals(
                "http://fixture-user:synthetic@proxy.example.com:8443",
                service.environmentAsync()["HTTPS_PROXY"],
            )
        }

    @Test
    fun cancellationExceptionPropagatesFromSaveAndClearPassword() =
        runBlocking {
            val cancellingGetPreferences =
                object : AbstractPreferences(null, "") {
                    override fun get(
                        key: String,
                        def: String?,
                    ): String? = throw CancellationException("read cancelled")

                    override fun putSpi(
                        key: String,
                        value: String,
                    ) = Unit

                    override fun getSpi(key: String): String? = null

                    override fun removeSpi(key: String) = Unit

                    override fun removeNodeSpi() = Unit

                    override fun keysSpi(): Array<String> = emptyArray()

                    override fun childrenNamesSpi(): Array<String> = emptyArray()

                    override fun childSpi(name: String): AbstractPreferences = this

                    override fun syncSpi() = Unit

                    override fun flushSpi() = Unit
                }
            val readCancellingService = JvmProxyConfigurationService(cancellingGetPreferences, RecordingProxySecrets())
            val saveFailure =
                assertFailsWith<CancellationException> {
                    readCancellingService.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), null)
                }
            assertEquals("read cancelled", saveFailure.message)
            val clearReadFailure =
                assertFailsWith<CancellationException> {
                    readCancellingService.clearPassword()
                }
            assertEquals("read cancelled", clearReadFailure.message)

            val secrets = RecordingProxySecrets()
            val persistCancellingPreferences =
                flushControlledPreferences { flushNumber ->
                    // Flushes 1-2: initial save (intent + commit); flush 3: clearPassword persist.
                    if (flushNumber == 3) {
                        throw CancellationException("clear persist cancelled")
                    }
                }
            val clearPersistService = JvmProxyConfigurationService(persistCancellingPreferences, secrets)
            assertTrue(clearPersistService.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), "synthetic").success)
            val clearPersistFailure =
                assertFailsWith<CancellationException> {
                    clearPersistService.clearPassword()
                }
            assertEquals("clear persist cancelled", clearPersistFailure.message)
        }

    @Test
    fun clearPasswordPersistsPartialProgressAndUnbindsDeletedActiveSecretWhenObsoleteCleanupFails() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)

            val first = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(first, "synthetic-old").success)
            val obsoleteBinding = secrets.values.keys.single()

            // Leave obsoleteBinding stuck in pendingCleanup while binding a new active secret.
            secrets.clearDoesNothingFor += obsoleteBinding
            val second = ProxyConfiguration(true, "new.example.com", 8080, "fixture-user")
            val saveResult = service.save(second, "synthetic-new")
            assertFalse(saveResult.success)
            assertTrue(saveResult.settingsSaved)
            assertTrue(saveResult.recoveryRequired)
            assertEquals(2, secrets.values.size)

            // clearPassword deletes the active secret, while obsoleteBinding still cannot be verified deleted.
            val clearResult = service.clearPassword()
            assertFalse(clearResult.success)
            assertTrue(clearResult.recoveryRequired)
            assertEquals(setOf(obsoleteBinding), secrets.values.keys)

            // Active secret must be unbound in persisted state so environment creation does NOT fail closed.
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            val loaded = reloaded.load()
            assertFalse(loaded.hasStoredPassword)
            assertTrue(loaded.pendingCredentialCleanup)
            val env = reloaded.environmentAsync()
            assertEquals("http://fixture-user@new.example.com:8080", env["HTTPS_PROXY"])
            assertEquals(env, reloaded.environment())

            // Once the obsolete binding can be deleted, retry completes cleanly.
            secrets.clearDoesNothingFor.clear()
            assertTrue(reloaded.clearPassword().success)
            assertTrue(secrets.values.isEmpty())
            assertFalse(reloaded.load().pendingCredentialCleanup)
        }

    @Test
    fun clearPasswordPersistsPartialProgressWhenObsoleteCleanupSucceedsButActiveDeletionFails() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)

            val first = ProxyConfiguration(true, "old.example.com", 8080, "fixture-user")
            assertTrue(service.save(first, "synthetic-old").success)
            val obsoleteBinding = secrets.values.keys.single()

            secrets.clearDoesNothingFor += obsoleteBinding
            val second = ProxyConfiguration(true, "new.example.com", 8080, "fixture-user")
            assertFalse(service.save(second, "synthetic-new").success)
            val activeBinding = secrets.values.keys.single { it != obsoleteBinding }

            // Now allow obsoleteBinding to be deleted, while activeBinding fails deletion.
            secrets.clearDoesNothingFor.clear()
            secrets.clearDoesNothingFor += activeBinding

            val clearResult = service.clearPassword()
            assertFalse(clearResult.success)
            assertTrue(clearResult.recoveryRequired)
            assertEquals(setOf(activeBinding), secrets.values.keys)

            // Persisted snapshot must have pruned obsoleteBinding while preserving activeBinding.
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            val loaded = reloaded.load()
            assertTrue(loaded.hasStoredPassword)
            assertFalse(loaded.pendingCredentialCleanup)
            assertEquals("http://fixture-user:synthetic-new@new.example.com:8080", reloaded.environmentAsync()["HTTPS_PROXY"])
        }

    @Test
    fun savePersistsPartialPendingCleanupProgressWhileStillReportingRecoveryRequired() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)

            // Save #1 creates binding1.
            assertTrue(service.save(ProxyConfiguration(true, "first.example.com", 8080, "fixture-user"), "synthetic-1").success)
            val binding1 = secrets.values.keys.single()

            // Save #2 fails to delete binding1, leaving [binding1] in pendingCleanup and binding2 active.
            secrets.clearDoesNothingFor += binding1
            val secondSave = service.save(ProxyConfiguration(true, "second.example.com", 8080, "fixture-user"), "synthetic-2")
            assertFalse(secondSave.success)
            assertTrue(secondSave.settingsSaved)
            assertTrue(secondSave.recoveryRequired)
            val binding2 = secrets.values.keys.single { it != binding1 }

            // Save #3 makes binding2 obsolete too: pendingCleanup has [binding1, binding2].
            // binding2 deletes cleanly while binding1 still fails -> partial progress must be persisted.
            val thirdSave = service.save(ProxyConfiguration(true, "third.example.com", 8080, "fixture-user"), null)
            assertFalse(thirdSave.success)
            assertTrue(thirdSave.settingsSaved)
            assertTrue(thirdSave.recoveryRequired)
            assertEquals(setOf(binding1), secrets.values.keys)

            // Reload and retry clearPassword: only binding1 should remain in persisted pendingCleanup (never binding2).
            secrets.clearDoesNothingFor.clear()
            secrets.readBindings.clear()
            val reloaded = JvmProxyConfigurationService(preferences, secrets)
            assertTrue(reloaded.clearPassword().success)
            assertTrue(binding1 in secrets.readBindings)
            assertFalse(binding2 in secrets.readBindings, "Already-deleted binding2 must be pruned from persisted pendingCleanup")
            assertFalse(reloaded.load().pendingCredentialCleanup)
        }

    @Test
    fun rejectsBlankHostActiveBindingNonCanonicalBase64AndOversizedSnapshots() =
        runBlocking {
            val revision = "6f1c2b9e-0d2a-4c55-9a51-8d1b3f0e7a42"

            // Disabled blank-host snapshot with a non-empty active binding revision must be rejected.
            val blankHostPrefs = InMemoryPreferences()
            blankHostPrefs.put(
                "proxy-snapshot-v1",
                encodedSnapshot(host = "", port = 8080, username = "alex", revision = revision, enabled = false),
            )
            val blankHostService = JvmProxyConfigurationService(blankHostPrefs, RecordingProxySecrets())
            assertFailsWith<IllegalStateException> { blankHostService.load() }
            assertFailsWith<IllegalStateException> { blankHostService.environmentAsync() }
            assertFalse(blankHostService.save(ProxyConfiguration(true, "proxy.example.com", 8080, "alex"), null).success)

            // Non-canonical Base64 (stripped '=' padding) must be rejected even though Java's decoder accepts it.
            val canonical = encodedSnapshot("proxy.example.com", 8080, "alex", revision)
            val unpadded = canonical.trimEnd('=')
            assertTrue(unpadded.length < canonical.length, "Expected fixture Base64 snapshot to have '=' padding")
            val nonCanonicalPrefs = InMemoryPreferences()
            nonCanonicalPrefs.put("proxy-snapshot-v1", unpadded)
            val nonCanonicalService = JvmProxyConfigurationService(nonCanonicalPrefs, RecordingProxySecrets())
            assertFailsWith<IllegalStateException> { nonCanonicalService.load() }
            assertFailsWith<IllegalStateException> { nonCanonicalService.environmentAsync() }

            // Oversized snapshot exceeding Preferences.MAX_VALUE_LENGTH must be rejected before decoding.
            val oversizedPrefs = InMemoryPreferences()
            oversizedPrefs.values["proxy-snapshot-v1"] = "A".repeat(Preferences.MAX_VALUE_LENGTH + 4)
            val oversizedService = JvmProxyConfigurationService(oversizedPrefs, RecordingProxySecrets())
            assertFailsWith<IllegalStateException> { oversizedService.load() }
            assertFailsWith<IllegalStateException> { oversizedService.environmentAsync() }
            Unit
        }

    @Test
    fun saveTrimsHostAndUsernameBeforeValidationWhileRejectingControlCharsAndInternalHostWhitespace() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val secrets = RecordingProxySecrets()
            val service = JvmProxyConfigurationService(preferences, secrets)

            val trimmedSave = service.save(ProxyConfiguration(true, "  proxy.example.com  ", 8443, "  alex  "), "synthetic")
            assertTrue(trimmedSave.success, trimmedSave.message)
            val loaded = service.load()
            assertEquals("proxy.example.com", loaded.host)
            assertEquals("alex", loaded.username)
            assertEquals("http://alex:synthetic@proxy.example.com:8443", service.environmentAsync()["HTTPS_PROXY"])

            // Internal host whitespace and leading/trailing control characters must still be rejected.
            val rejected =
                listOf(
                    ProxyConfiguration(true, "proxy example.com", 8443, "alex"),
                    ProxyConfiguration(true, "\nproxy.example.com", 8443, "alex"),
                    ProxyConfiguration(true, "proxy.example.com\t", 8443, "alex"),
                    ProxyConfiguration(true, "proxy.example.com", 8443, "alex\n"),
                    ProxyConfiguration(true, "proxy.example.com", 8443, "\ralex"),
                )
            rejected.forEach { config ->
                assertFalse(service.save(config, "synthetic").success, "Expected rejection for $config")
            }
            assertEquals("proxy.example.com", service.load().host)
            assertEquals("alex", service.load().username)
        }

    /** Writes a version-1 snapshot directly, e.g. one saved before blank-username passwords were rejected. */
    private fun encodedSnapshot(
        host: String,
        port: Int,
        username: String,
        revision: String,
        enabled: Boolean = true,
    ): String {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use {
            it.writeInt(1)
            it.writeBoolean(enabled)
            it.writeUTF(host)
            it.writeInt(port)
            it.writeUTF(username)
            it.writeUTF(revision)
            it.writeInt(0)
        }
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun flushControlledPreferences(onFlush: (Int) -> Unit): InMemoryPreferences {
        var lastSeenFlush = 0
        lateinit var preferences: InMemoryPreferences
        preferences =
            InMemoryPreferences(
                failure = {
                    if (preferences.flushCalls != lastSeenFlush) {
                        lastSeenFlush = preferences.flushCalls
                        onFlush(lastSeenFlush)
                    }
                },
            )
        return preferences
    }

    private class RecordingProxySecrets(
        private val canWrite: Boolean = true,
    ) : ProxySecretStore {
        val values = mutableMapOf<ProxyCredentialBinding, String>()
        var lookupOverride: ProxySecretLookup? = null
        var clearDoesNothing = false
        val clearDoesNothingFor = mutableSetOf<ProxyCredentialBinding>()
        var clearError: Throwable? = null
        var writeAppliedButFailed = false
        var writeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val writeEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        var readGate: CompletableDeferred<Unit>? = null
        val readEntered = CompletableDeferred<Unit>()
        var reads = 0
        val readBindings = mutableListOf<ProxyCredentialBinding>()

        override suspend fun read(binding: ProxyCredentialBinding): ProxySecretLookup {
            reads++
            readBindings += binding
            readGate?.let {
                readEntered.complete(Unit)
                it.await()
            }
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
            clearError?.let { throw it }
            if (!clearDoesNothing && binding !in clearDoesNothingFor) values.remove(binding)
            return ProxySecretMutation.Succeeded
        }
    }
}
