package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.StorageUnknownReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmSdkmanRepositoryTest {
    @Test
    fun detectValidatesStandaloneHomeAndFailsClosedOnSymlinksOrIoErrors() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-detect-")
            try {
                val standalone = root.resolve("standalone")
                Files.createDirectories(standalone.resolve("candidates"))
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { standalone.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertTrue(repo.detect().isInstalled)

                // Missing candidates fails closed
                val empty = root.resolve("empty")
                Files.createDirectories(empty)
                val emptyRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { empty.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertFalse(emptyRepo.detect().isInstalled)

                // Symlinked etc directory fails closed
                val outside = root.resolve("outside")
                Files.createDirectories(outside)
                val badEtc = root.resolve("bad-etc")
                Files.createDirectories(badEtc.resolve("candidates"))
                Files.createSymbolicLink(badEtc.resolve("etc"), outside)
                val badEtcRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { badEtc.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertFalse(badEtcRepo.detect().isInstalled)

                // IO error inspecting candidates fails closed
                val failingFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path.name == "candidates") throw IOException("permission denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val ioRepo =
                    JvmSdkmanRepository(
                        fileSystem = failingFs,
                        sdkmanHomeResolver = { standalone.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertFalse(ioRepo.detect().isInstalled)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun catalogCachesInMemoryAndInvalidatesAcrossMutations() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-catalog-cache-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/java/21.0.5-tem"))
                val savedDisk = mutableListOf<List<CandidateCatalogItem>>()
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache? = null

                        override fun save(items: List<CandidateCatalogItem>) {
                            savedDisk += items
                        }
                    }
                val api = StubSdkmanApiClient()
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        candidateCacheStore = cacheStore,
                        apiClient = api,
                    )

                val first = repo.catalog()
                val second = repo.catalog()
                assertEquals(first, second)
                assertEquals(1, api.calls.count { it == "fetchCandidatesCatalogRaw" })
                assertEquals(1, savedDisk.size)

                // Mutation invalidates cache
                assertTrue(repo.refreshCandidateMetadata().success)
                val third = repo.catalog()
                assertEquals(first.map { it.name }, third.map { it.name })
                assertEquals(2, api.calls.count { it == "fetchCandidatesCatalogRaw" })
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun staleCatalogLoadDoesNotOverwriteCacheAfterConcurrentMutation() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-catalog-race-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))
                val fetchStarted = CompletableDeferred<Unit>()
                val allowFetchFinish = CompletableDeferred<Unit>()
                val savedDisk = mutableListOf<List<CandidateCatalogItem>>()
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache? = null

                        override fun save(items: List<CandidateCatalogItem>) {
                            savedDisk += items
                        }
                    }
                val api =
                    object : StubSdkmanApiClient() {
                        override suspend fun fetchCandidatesCatalogRaw(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): String {
                            fetchStarted.complete(Unit)
                            allowFetchFinish.await()
                            return super.fetchCandidatesCatalogRaw(config, timeout)
                        }
                    }
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        candidateCacheStore = cacheStore,
                        apiClient = api,
                    )

                val slowLoad = async { repo.catalog() }
                fetchStarted.await()
                assertTrue(repo.refreshCandidateMetadata().success)
                allowFetchFinish.complete(Unit)
                slowLoad.await()
                assertTrue(savedDisk.isEmpty(), "Stale catalog load must not publish after generation advanced")
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun refusesCleanupWhenRemoteVersionsCannotBeVerifiedOrNotLocalOnly() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-cleanup-safety-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/8.0"))
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    home.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )

                val failingApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun fetchAllVersions(
                            candidate: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): List<String> = throw SdkmanApiException("network down")
                    }
                val failingRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = failingApi,
                    )
                val blocked = failingRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(blocked.success)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0")))

                // Available remote version is refused for local-only cleanup
                val liveApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0", "8.0")))
                val liveRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = liveApi,
                    )
                assertFalse(liveRepo.cleanLocalOnly("gradle", listOf("8.0")).success)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0")))

                // Active default is refused even if local-only
                val defaultLocalApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("10.0")))
                val defaultLocalRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = defaultLocalApi,
                    )
                assertFalse(defaultLocalRepo.cleanLocalOnly("gradle", listOf("9.0")).success)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/9.0")))

                // Confirmed non-default local-only version is cleaned
                val cleaned = defaultLocalRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertTrue(cleaned.success)
                assertFalse(Files.exists(home.resolve("candidates/gradle/8.0")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsInvalidCandidateAndVersionIdentifiersWithoutTouchingNetworkOrDisk() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-invalid-ids-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = FailingSdkmanApiClient("Invalid inputs must fail before API"),
                    )
                assertFalse(repo.install("../java", "21.0.5-tem").success)
                assertFalse(repo.install("java", "current").success)
                assertFalse(repo.uninstall("java", "../21").success)
                assertFalse(repo.setDefault("java", "bad/version").success)
                assertFalse(repo.setVersionProtected("java", "current", true).success)
                assertFalse(repo.cleanLocalOnly("java", emptyList()).success)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun commandSatisfactionVerifiesInstallUninstallAndSetDefaultPostconditions() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-postcond-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/kotlin/2.5.0"))
                Files.createSymbolicLink(
                    home.resolve("candidates/kotlin/current"),
                    java.nio.file.Path
                        .of("2.5.0"),
                )
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertEquals(
                    CommandSatisfaction.Satisfied,
                    repo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Install, "kotlin", "2.5.0")),
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    repo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Install, "kotlin", "2.4.21")),
                )
                assertEquals(
                    CommandSatisfaction.Satisfied,
                    repo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "kotlin", "2.4.21")),
                )
                assertEquals(
                    CommandSatisfaction.Satisfied,
                    repo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.5.0")),
                )
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    repo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.UpdateMetadata)),
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun integrityChecksDetectBrokenLinksMalformedEntriesAndIoFailures() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-integrity-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/java/21.0.5-tem"))
                Files.createDirectories(home.resolve("candidates/BAD_NAME"))
                Files.createSymbolicLink(
                    home.resolve("candidates/java/current"),
                    java.nio.file.Path
                        .of("missing-version"),
                )

                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                val checks = repo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Passed, checks[IntegrityCheckId.RequiredScripts]?.status)
                assertEquals(IntegrityStatus.Passed, checks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Warning, checks[IntegrityCheckId.CandidateEntries]?.status)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.DefaultLinks]?.status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun connectivityAndSelfUpdateReturnHonestStatusOnNetworkFailure(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-conn-selfupdate-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))
                val offlineApi =
                    object : StubSdkmanApiClient(healthOutcome = ConnectivityOutcome.Timeout) {
                        override suspend fun fetchCandidateIds(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): List<String> = throw SdkmanApiException("timed out", timedOut = true)
                    }
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = offlineApi,
                    )
                assertEquals(ConnectivityState.Offline, repo.checkConnectivity().state)
                assertIs<SdkmanSelfUpdateStatus.Failed>(repo.selfUpdate())
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun mergedCandidateMergesRemoteEvidenceAndLocalVersions() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-merged-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/java/21.0.5-tem"))
                Files.createDirectories(home.resolve("candidates/java/17.0.0-local"))
                Files.createSymbolicLink(
                    home.resolve("candidates/java/current"),
                    java.nio.file.Path
                        .of("21.0.5-tem"),
                )

                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )
                val candidate = assertNotNull(repo.mergedCandidate("java"))
                assertEquals(RemoteEvidenceState.LiveComplete, candidate.remoteEvidence)
                assertEquals("21.0.5-tem", candidate.defaultVersion)
                assertEquals(listOf("17.0.0-local"), candidate.localOnlyVersions)
                assertEquals(
                    RemoteAvailability.Available,
                    candidate.installedVersions.first { it.version == "25.0.5.1+2-tem" }.remoteAvailability,
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun storageMeasurementAndDiskImpactHandleEdgeCasesSafely() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-storage-measure-")
            try {
                val versionDir = root.resolve("candidates/gradle/8.14")
                Files.createDirectories(versionDir.resolve("bin"))
                Files.write(versionDir.resolve("bin/gradle"), ByteArray(40))
                Files.createSymbolicLink(
                    versionDir.resolve("bin/link"),
                    java.nio.file.Path
                        .of("gradle"),
                )

                val exact = measureStorageDirectory(FileSystem.SYSTEM, versionDir.toString().toPath())
                assertEquals(StorageMeasurement.Exact(40L), exact)

                val limitExceeded = measureStorageDirectory(FileSystem.SYSTEM, versionDir.toString().toPath(), maxEntries = 1)
                assertEquals(StorageMeasurement.Unknown(StorageUnknownReason.EntryLimit), limitExceeded)

                val missing = measureStorageDirectory(FileSystem.SYSTEM, root.resolve("absent").toString().toPath())
                assertEquals(StorageMeasurement.Unknown(StorageUnknownReason.Missing), missing)

                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { root.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                val installEstimate = repo.estimateDiskImpact(SdkmanTransaction.Install("gradle", "9.0"))
                assertEquals(DiskImpactKind.Required, installEstimate.kind)
                assertEquals(EstimateConfidence.Estimated, installEstimate.confidence)
                assertEquals(40L, installEstimate.bytes)

                val selfUpdateEstimate = repo.estimateDiskImpact(SdkmanTransaction.SelfUpdate)
                assertEquals(DiskImpactKind.None, selfUpdateEstimate.kind)
                assertEquals(0L, selfUpdateEstimate.bytes)

                val inventory = repo.storageInventory(repo.installedCandidates())
                assertEquals(1, inventory.versions.size)
                assertEquals(StorageMeasurement.Exact(40L), inventory.versions.single().measurement)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun resolveDefaultSdkmanHomeRejectsRelativeEnvAndFallsBackToUserHome() {
        assertEquals("/custom/sdkman".toPath(), resolveDefaultSdkmanHome("/custom/sdkman", "/home/alice"))
        assertEquals("/home/alice/.sdkman".toPath(), resolveDefaultSdkmanHome("relative/sdkman", "/home/alice"))
        assertEquals("/home/alice/.sdkman".toPath(), resolveDefaultSdkmanHome(null, "/home/alice"))
        assertFailsWith<IllegalArgumentException> { resolveDefaultSdkmanHome(null, "") }
    }

    @Test
    fun uninstallAndSetDefaultVerifyPreconditionsAndReturnAlreadySatisfied() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-preconds-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertEquals(CommandOutcomeStatus.AlreadySatisfied, repo.uninstall("gradle", "8.0").status)
                assertFalse(repo.setDefault("gradle", "8.0").success)
                assertTrue(repo.setDefault("gradle", "9.0").success)
                assertEquals(CommandOutcomeStatus.AlreadySatisfied, repo.setDefault("gradle", "9.0").status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun exactStorageSumGuardsNegativeAndOverflowValues() {
        assertEquals(30L, exactStorageSum(listOf(10L, 20L)))
        assertNull(exactStorageSum(listOf(10L, null)))
        assertNull(exactStorageSum(listOf(-1L, 5L)))
        assertNull(exactStorageSum(listOf(Long.MAX_VALUE, 1L)))
    }
}
