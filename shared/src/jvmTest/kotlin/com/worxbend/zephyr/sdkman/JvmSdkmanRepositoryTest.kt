package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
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
                val timedOutUpdate = assertIs<SdkmanSelfUpdateStatus.Failed>(repo.selfUpdate())
                assertTrue(timedOutUpdate.indeterminate, "Timeout failure must propagate indeterminate=true")

                val definiteFailureApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun fetchCandidateIds(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): List<String> = throw SdkmanApiException("HTTP 503", statusCode = 503, timedOut = false)
                    }
                val definiteRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = definiteFailureApi,
                    )
                val definiteFailure = assertIs<SdkmanSelfUpdateStatus.Failed>(definiteRepo.selfUpdate())
                assertFalse(definiteFailure.indeterminate, "Definite failure must keep indeterminate=false")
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

    @Test
    fun installAndRefreshCandidateMetadataBootstrapMissingHomeIncludingUnderSymlinkedParent() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-bootstrap-missing-")
            try {
                val realParent = root.resolve("real-parent")
                Files.createDirectories(realParent)
                val symlinkParent = root.resolve("symlink-parent")
                Files.createSymbolicLink(symlinkParent, realParent)

                // 1. Direct install() starting from a non-existent $SDKMAN_DIR under a symlinked parent
                val installHomeViaSymlink = symlinkParent.resolve("fresh-install")
                val installRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { installHomeViaSymlink.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )
                assertFalse(installRepo.detect().isInstalled)
                val installOutcome = installRepo.install("kotlin", "2.5.0")
                assertTrue(installOutcome.success, installOutcome.message)
                assertEquals(CommandOutcomeStatus.Applied, installOutcome.status)
                assertTrue(installRepo.detect().isInstalled)
                assertTrue(Files.isDirectory(realParent.resolve("fresh-install/candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))

                // 2. refreshCandidateMetadata() starting from a non-existent $SDKMAN_DIR under a symlinked parent
                val refreshHomeViaSymlink = symlinkParent.resolve("fresh-refresh")
                val refreshRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHomeViaSymlink.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )
                assertFalse(refreshRepo.detect().isInstalled)
                val refreshOutcome = refreshRepo.refreshCandidateMetadata()
                assertTrue(refreshOutcome.success, refreshOutcome.message)
                assertTrue(Files.isRegularFile(realParent.resolve("fresh-refresh/var/candidates")))
                assertTrue(refreshRepo.detect().isInstalled)
                // Cached env.home must now be canonical so subsequent install succeeds cleanly
                val postRefreshInstall = refreshRepo.install("gradle", "9.0")
                assertTrue(postRefreshInstall.success, postRefreshInstall.message)

                // 3. Regular file and dangling symlink homes fail closed on install without calling API
                val fileHome = root.resolve("file-home")
                Files.writeString(fileHome, "not-a-directory")
                val fileRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { fileHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient("File home must fail closed before API"),
                    )
                assertEquals(CommandOutcomeStatus.Indeterminate, fileRepo.install("kotlin", "2.5.0").status)

                val danglingHome = root.resolve("dangling-home")
                Files.createSymbolicLink(danglingHome, root.resolve("nowhere"))
                val danglingRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { danglingHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient("Dangling symlink home must fail closed before API"),
                    )
                assertEquals(CommandOutcomeStatus.Indeterminate, danglingRepo.install("kotlin", "2.5.0").status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun installDispatchesChecksumOnIoDispatcherAndAbortsBeforePromotionOnCancellation() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-io-cancel-")
            val ioExecutor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "zephyr-test-io-thread")
                }
            val testIoDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                // 1. Verify blocking checksum runs on ioDispatcher
                val ioHome = root.resolve("io-home")
                val checksumThreadName = AtomicReference<String?>(null)
                val ioRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { ioHome.toString().toPath() },
                        ioDispatcher = testIoDispatcher,
                        apiClient = StubSdkmanApiClient(),
                        checksumVerifier = { artifact, checksums, enabled ->
                            checksumThreadName.set(Thread.currentThread().name)
                            SdkmanChecksumVerifier.verify(artifact, checksums, enabled)
                        },
                    )
                val outcome = ioRepo.install("kotlin", "2.5.0")
                assertTrue(outcome.success, outcome.message)
                val observedThread = checksumThreadName.get()
                assertTrue(
                    observedThread?.startsWith("zephyr-test-io-thread") == true,
                    "Expected checksum verification to run on ioDispatcher thread, but ran on '$observedThread'",
                )

                // 2. Verify late cancellation right before promotion aborts and cleans staging
                val cancelHome = root.resolve("cancel-home")
                Files.createDirectories(cancelHome.resolve("candidates"))
                lateinit var installJob: Job
                val cancelRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { cancelHome.toString().toPath() },
                        ioDispatcher = testIoDispatcher,
                        apiClient = StubSdkmanApiClient(),
                        hookNormalizer = { candidate, version, platform, extractDir ->
                            val normalized = SdkmanHookNormalizer.normalize(candidate, version, platform, extractDir)
                            installJob.cancel()
                            normalized
                        },
                    )
                installJob = launch { cancelRepo.install("kotlin", "2.5.0") }
                installJob.join()
                assertTrue(installJob.isCancelled)
                assertFalse(Files.exists(cancelHome.resolve("candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))
                val remainingStage = Files.list(cancelHome.resolve("tmp/stage")).use { it.toList() }
                assertTrue(remainingStage.isEmpty(), "Cancelled install must clean staging directory, found $remainingStage")
            } finally {
                testIoDispatcher.close()
                ioExecutor.shutdownNow()
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun repositoryMutationsSweepAbandonedStagingAndTempLinks() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-repo-sweep-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                Files.createDirectories(home.resolve("tmp/stage/op-stale"))
                Files.writeString(home.resolve("tmp/stage/op-stale/partial.bin"), "stale")
                Files.createDirectories(home.resolve("tmp/stage/uninstall-stale"))
                Files.writeString(home.resolve("tmp/stage/uninstall-stale/old.bin"), "stale")
                Files.createSymbolicLink(
                    home.resolve("candidates/gradle/.current.stale-1.tmp"),
                    java.nio.file.Path
                        .of("9.0"),
                )

                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                val outcome = repo.setDefault("gradle", "9.0")
                assertTrue(outcome.success, outcome.message)
                assertFalse(Files.exists(home.resolve("tmp/stage/op-stale"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(home.resolve("tmp/stage/uninstall-stale"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(home.resolve("candidates/gradle/.current.stale-1.tmp"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isSymbolicLink(home.resolve("candidates/gradle/current")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cleanLocalOnlyEmitsIndeterminateHonestlyWhenIoErrorLeavesUncertainOutcome() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-clean-indeterminate-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/8.0"))
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    home.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val api = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")))

                // Case 1: IOException before deletion (version still intact) -> honest Failed
                val failingReadManager =
                    SdkmanFilesystemManager(
                        readSymbolicLink = { throw IOException("simulated current link read failure") },
                    )
                val intactRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = api,
                        filesystemManager = failingReadManager,
                    )
                val failedOutcome = intactRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(failedOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, failedOutcome.status)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // Case 2: IOException during post-check or when state cannot be confirmed -> honest Indeterminate
                var failPostCheck = false
                val postCheckFailingFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failPostCheck && path.name == "8.0") {
                                throw IOException("unable to stat after error")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val uncertainManager =
                    SdkmanFilesystemManager(
                        readSymbolicLink = {
                            failPostCheck = true
                            throw IOException("simulated uninstall I/O error")
                        },
                    )
                val indeterminateRepo =
                    JvmSdkmanRepository(
                        fileSystem = postCheckFailingFs,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = api,
                        filesystemManager = uncertainManager,
                    )
                val uncertainOutcome = indeterminateRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(uncertainOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, uncertainOutcome.status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun setVersionProtectedHandlesStoreLoadFailureAndCleanLocalOnlyRefusesProtectedVersions() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-protected-guards-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/8.0"))
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    home.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val localOnlyApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")))

                // 1. Store load failure fails closed on setVersionProtected, uninstall, and cleanLocalOnly
                val brokenStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> = throw IllegalStateException("preferences backing store unavailable")

                        override fun save(versions: Set<ProtectedVersion>) = error("must not save when load fails")
                    }
                val brokenRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        protectedVersionStore = brokenStore,
                        apiClient = localOnlyApi,
                    )
                val pinFailure = brokenRepo.setVersionProtected("gradle", "8.0", true)
                assertFalse(pinFailure.success)
                assertTrue("preferences backing store unavailable" in pinFailure.message)
                assertFalse(brokenRepo.uninstall("gradle", "8.0").success)
                assertFalse(brokenRepo.cleanLocalOnly("gradle", listOf("8.0")).success)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // 2. Protected local-only version is refused by cleanLocalOnly until unpinned
                val store = InMemoryProtectedVersionStore(setOf(ProtectedVersion("gradle", "8.0")))
                val protectedRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        protectedVersionStore = store,
                        apiClient = localOnlyApi,
                    )
                val refused = protectedRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(refused.success)
                assertTrue("Unpin" in refused.message)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun recanonicalizesMissingHomeUnderSymlinkedParentAfterExternalCreation() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-external-create-")
            try {
                val realParent = root.resolve("real-parent")
                Files.createDirectories(realParent)
                val symlinkParent = root.resolve("symlink-parent")
                Files.createSymbolicLink(symlinkParent, realParent)
                val homeViaSymlink = symlinkParent.resolve("sdkman-external")

                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { homeViaSymlink.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )

                // Initial detect() caches non-canonical path because home does not exist yet
                assertFalse(repo.detect().isInstalled)

                // External process creates $SDKMAN_DIR under the symlinked parent
                Files.createDirectories(realParent.resolve("sdkman-external/candidates/gradle/8.0"))

                // Without calling detect() again, installedCandidates() and install() must re-canonicalize
                val installed = repo.installedCandidates()
                assertEquals(listOf("gradle"), installed.map { it.name })
                assertEquals(listOf("8.0"), installed.single().installedVersions.map { it.version })

                val installOutcome = repo.install("kotlin", "2.5.0")
                assertTrue(installOutcome.success, installOutcome.message)
                assertEquals(CommandOutcomeStatus.Applied, installOutcome.status)
                assertTrue(
                    Files.isDirectory(realParent.resolve("sdkman-external/candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS),
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun installIoExceptionClassifiesIndeterminateUnlessTargetConfirmedAbsent() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-install-io-postcond-")
            try {
                // Case 1: IOException while target is confirmed absent -> honest Failed
                val absentHome = root.resolve("absent-home")
                Files.createDirectories(absentHome.resolve("candidates"))
                val absentRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { absentHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                        hookNormalizer = { _, _, _, _ -> throw IOException("simulated staging disk error") },
                    )
                val failedOutcome = absentRepo.install("kotlin", "2.5.0")
                assertFalse(failedOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, failedOutcome.status)

                // Case 2: IOException when target directory is present on disk -> honest Indeterminate
                val satisfiedHome = root.resolve("satisfied-home")
                Files.createDirectories(satisfiedHome.resolve("candidates"))
                val satisfiedRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { satisfiedHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                        hookNormalizer = { candidate, version, _, _ ->
                            Files.createDirectories(satisfiedHome.resolve("candidates/$candidate/$version"))
                            throw IOException("simulated I/O failure after version appeared")
                        },
                    )
                val satisfiedOutcome = satisfiedRepo.install("kotlin", "2.5.0")
                assertFalse(satisfiedOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, satisfiedOutcome.status)

                // Case 3: IOException when postcondition inspection itself cannot verify state -> honest Indeterminate
                val unverifiableHome = root.resolve("unverifiable-home")
                Files.createDirectories(unverifiableHome.resolve("candidates/kotlin"))
                var failTargetStat = false
                val statFailingFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failTargetStat && path.name == "2.5.0") {
                                throw IOException("unable to stat installed target")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val unverifiableRepo =
                    JvmSdkmanRepository(
                        fileSystem = statFailingFs,
                        sdkmanHomeResolver = { unverifiableHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                        hookNormalizer = { _, _, _, _ ->
                            failTargetStat = true
                            throw IOException("simulated filesystem error")
                        },
                    )
                val unverifiableOutcome = unverifiableRepo.install("kotlin", "2.5.0")
                assertFalse(unverifiableOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, unverifiableOutcome.status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun cleanLocalOnlyReverifiesProtectedVersionsAfterVersionReportBeforeDeleting() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-clean-recheck-pin-")
            try {
                // Case 1: Version gets pinned while versionReport() is in flight
                val pinHome = root.resolve("pin-home")
                Files.createDirectories(pinHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(pinHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    pinHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val store = InMemoryProtectedVersionStore()
                val pinDuringFetchApi =
                    StubSdkmanApiClient(
                        versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")),
                        onFetchAllVersions = {
                            store.save(setOf(ProtectedVersion("gradle", "8.0")))
                        },
                    )
                val pinRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { pinHome.toString().toPath() },
                        protectedVersionStore = store,
                        apiClient = pinDuringFetchApi,
                    )
                val pinOutcome = pinRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(pinOutcome.success)
                assertTrue("Unpin" in pinOutcome.message, pinOutcome.message)
                assertTrue(Files.isDirectory(pinHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // Case 2: Protected version store becomes unreadable after versionReport()
                val unreadableHome = root.resolve("unreadable-home")
                Files.createDirectories(unreadableHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(unreadableHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    unreadableHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                var failProtectedLoad = false
                val flakyStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> {
                            if (failProtectedLoad) {
                                throw IllegalStateException("protected store locked")
                            }
                            return emptySet()
                        }

                        override fun save(versions: Set<ProtectedVersion>) = Unit
                    }
                val failDuringFetchApi =
                    StubSdkmanApiClient(
                        versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")),
                        onFetchAllVersions = {
                            failProtectedLoad = true
                        },
                    )
                val unreadableRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { unreadableHome.toString().toPath() },
                        protectedVersionStore = flakyStore,
                        apiClient = failDuringFetchApi,
                    )
                val unreadableOutcome = unreadableRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(unreadableOutcome.success)
                assertTrue("protected store locked" in unreadableOutcome.message, unreadableOutcome.message)
                assertTrue(Files.isDirectory(unreadableHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun setDefaultAndUninstallClassifyIoExceptionsHonestlyAsFailedOrIndeterminate() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-io-honest-")
            try {
                // --- setDefault() IOException cases ---
                // 1. Prior default intact and target still unsatisfied -> honest Failed
                val intactHome = root.resolve("set-default-intact")
                Files.createDirectories(intactHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(intactHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    intactHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("8.0"),
                )
                var deleteTargetBeforeSetDefault = false
                val preSetDefaultFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun canonicalize(path: Path): Path {
                            val result = super.canonicalize(path)
                            if (deleteTargetBeforeSetDefault && path.name == "current") {
                                deleteTargetBeforeSetDefault = false
                                Files.delete(intactHome.resolve("candidates/gradle/9.0"))
                            }
                            return result
                        }
                    }
                val intactRepo =
                    JvmSdkmanRepository(
                        fileSystem = preSetDefaultFs,
                        sdkmanHomeResolver = { intactHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                deleteTargetBeforeSetDefault = true
                val failedDefault = intactRepo.setDefault("gradle", "9.0")
                assertFalse(failedDefault.success)
                assertEquals(CommandOutcomeStatus.Failed, failedDefault.status)

                // 2. Prior default altered (removed) during failed setDefault -> honest Indeterminate
                val alteredHome = root.resolve("set-default-altered")
                Files.createDirectories(alteredHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(alteredHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    alteredHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("8.0"),
                )
                var alterCurrentAndTarget = false
                val alteredFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun canonicalize(path: Path): Path {
                            val result = super.canonicalize(path)
                            if (alterCurrentAndTarget && path.name == "current") {
                                alterCurrentAndTarget = false
                                // Remove current (altering prior default from 8.0 -> Absent) and remove 9.0 so setDefaultLink throws IOException
                                Files.delete(alteredHome.resolve("candidates/gradle/current"))
                                Files.delete(alteredHome.resolve("candidates/gradle/9.0"))
                            }
                            return result
                        }
                    }
                val alteredRepo =
                    JvmSdkmanRepository(
                        fileSystem = alteredFs,
                        sdkmanHomeResolver = { alteredHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                alterCurrentAndTarget = true
                val alteredOutcome = alteredRepo.setDefault("gradle", "9.0")
                assertFalse(alteredOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, alteredOutcome.status)

                // 3. Post-error default lookup unverifiable (stat IOException) -> honest Indeterminate
                val unverifiedHome = root.resolve("set-default-unverified")
                Files.createDirectories(unverifiedHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(unverifiedHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    unverifiedHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("8.0"),
                )
                var triggerUnverified = false
                var failCurrentStat = false
                val unverifiedFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failCurrentStat && path.name == "current") {
                                throw IOException("cannot stat current after error")
                            }
                            return super.metadataOrNull(path)
                        }

                        override fun canonicalize(path: Path): Path {
                            val result = super.canonicalize(path)
                            if (triggerUnverified && path.name == "current") {
                                triggerUnverified = false
                                failCurrentStat = true
                                Files.delete(unverifiedHome.resolve("candidates/gradle/9.0"))
                            }
                            return result
                        }
                    }
                val unverifiedRepo =
                    JvmSdkmanRepository(
                        fileSystem = unverifiedFs,
                        sdkmanHomeResolver = { unverifiedHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                triggerUnverified = true
                val unverifiedOutcome = unverifiedRepo.setDefault("gradle", "9.0")
                assertFalse(unverifiedOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, unverifiedOutcome.status)

                // --- uninstall() IOException cases ---
                // 4. IOException before moving version (version intact) -> honest Failed
                val uninstallHome = root.resolve("uninstall-io")
                Files.createDirectories(uninstallHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(uninstallHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    uninstallHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val failingMoveManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { _, _ -> throw IOException("simulated move failure") },
                    )
                val failedUninstallRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { uninstallHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                        filesystemManager = failingMoveManager,
                    )
                val failedUninstall = failedUninstallRepo.uninstall("gradle", "8.0")
                assertFalse(failedUninstall.success)
                assertEquals(CommandOutcomeStatus.Failed, failedUninstall.status)
                assertTrue(Files.isDirectory(uninstallHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // 5. IOException after version moved out (or unverifiable post-check) -> honest Indeterminate
                val indeterminateUninstallManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            Files.move(src, dst)
                            throw IOException("simulated post-move I/O failure")
                        },
                    )
                val indeterminateUninstallRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { uninstallHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                        filesystemManager = indeterminateUninstallManager,
                    )
                val indeterminateUninstall = indeterminateUninstallRepo.uninstall("gradle", "8.0")
                assertFalse(indeterminateUninstall.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, indeterminateUninstall.status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun multiVersionCleanLocalOnlyAggregatesSuccessPartialFailIndeterminateAndAlreadySatisfied() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-clean-multi-")
            try {
                // 1. All succeed
                val okHome = root.resolve("ok-home")
                Files.createDirectories(okHome.resolve("candidates/gradle/7.0"))
                Files.createDirectories(okHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(okHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    okHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val api = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")))
                val okRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { okHome.toString().toPath() },
                        apiClient = api,
                    )
                val allOk = okRepo.cleanLocalOnly("gradle", listOf("7.0", "8.0"))
                assertTrue(allOk.success, allOk.message)
                assertEquals(CommandOutcomeStatus.Applied, allOk.status)
                assertFalse(Files.exists(okHome.resolve("candidates/gradle/7.0"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(okHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // 2. Partial fail (one succeeds, one fails with Failed -> overall Failed)
                val partialHome = root.resolve("partial-home")
                Files.createDirectories(partialHome.resolve("candidates/gradle/7.0"))
                Files.createDirectories(partialHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(partialHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    partialHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val partialMoveManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            if (src.fileName.toString() == "8.0") {
                                throw IOException("cannot move 8.0")
                            }
                            Files.move(src, dst)
                        },
                    )
                val partialRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { partialHome.toString().toPath() },
                        apiClient = api,
                        filesystemManager = partialMoveManager,
                    )
                val partialOutcome = partialRepo.cleanLocalOnly("gradle", listOf("7.0", "8.0"))
                assertFalse(partialOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, partialOutcome.status)
                assertFalse(Files.exists(partialHome.resolve("candidates/gradle/7.0"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.exists(partialHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // 3. Failed + Indeterminate escalates aggregate status to Indeterminate
                val escalateHome = root.resolve("escalate-home")
                Files.createDirectories(escalateHome.resolve("candidates/gradle/7.0"))
                Files.createDirectories(escalateHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(escalateHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    escalateHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val escalateMoveManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            when (src.fileName.toString()) {
                                "7.0" -> {
                                    throw IOException("intact fail on 7.0")
                                }

                                "8.0" -> {
                                    Files.move(src, dst)
                                    throw IOException("post-move indeterminate on 8.0")
                                }

                                else -> {
                                    Files.move(src, dst)
                                }
                            }
                        },
                    )
                val escalateRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { escalateHome.toString().toPath() },
                        apiClient = api,
                        filesystemManager = escalateMoveManager,
                    )
                val escalateOutcome = escalateRepo.cleanLocalOnly("gradle", listOf("7.0", "8.0"))
                assertFalse(escalateOutcome.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, escalateOutcome.status)

                // 4. All AlreadySatisfied (both removed externally while versionReport is in flight)
                val absentHome = root.resolve("already-absent-home")
                Files.createDirectories(absentHome.resolve("candidates/gradle/7.0"))
                Files.createDirectories(absentHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(absentHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    absentHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val deletingDuringFetchApi =
                    StubSdkmanApiClient(
                        versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")),
                        onFetchAllVersions = {
                            Files.deleteIfExists(absentHome.resolve("candidates/gradle/7.0"))
                            Files.deleteIfExists(absentHome.resolve("candidates/gradle/8.0"))
                        },
                    )
                val alreadyRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { absentHome.toString().toPath() },
                        apiClient = deletingDuringFetchApi,
                    )
                val alreadyOutcome = alreadyRepo.cleanLocalOnly("gradle", listOf("7.0", "8.0"))
                assertTrue(alreadyOutcome.success, alreadyOutcome.message)
                assertEquals(CommandOutcomeStatus.AlreadySatisfied, alreadyOutcome.status)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun installHandlesValidationRejectionUnsupportedArchivesApiRedactionAndVersionsAndCachedCatalog(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-install-edges-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))

                // 1. validateVersion = false stops before resolveBrokerDownload
                val unavailableApi =
                    StubSdkmanApiClient(
                        onValidateVersion = { _, _ -> false },
                    )
                val unavailableRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = unavailableApi,
                    )
                val notAvailable = unavailableRepo.install("kotlin", "2.5.0")
                assertFalse(notAvailable.success)
                assertTrue("not available" in notAvailable.message, notAvailable.message)
                assertFalse(unavailableApi.calls.any { it.startsWith("resolveBrokerDownload") })

                // 2. Unsupported archive type in BrokerDownloadSpec (TarBz2)
                val bz2SpecApi =
                    StubSdkmanApiClient(
                        archiveProvider = { _, _ -> SdkmanArchiveType.TarBz2 to "bz2-bytes".toByteArray() },
                    )
                val bz2Repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = bz2SpecApi,
                    )
                val bz2Outcome = bz2Repo.install("kotlin", "2.5.0")
                assertFalse(bz2Outcome.success)
                assertTrue("not supported" in bz2Outcome.message, bz2Outcome.message)
                assertFalse(bz2SpecApi.calls.any { it.startsWith("downloadArtifact") })

                // 3. Unsupported archive type resolved after download (BrokerDownloadSpec Unknown -> DownloadedArtifact TarBz2)
                val unknownThenBz2Api =
                    object : StubSdkmanApiClient() {
                        override suspend fun resolveBrokerDownload(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): BrokerDownloadSpec =
                            super.resolveBrokerDownload(candidate, version, platform, config, timeout).copy(
                                archiveType = SdkmanArchiveType.Unknown,
                            )

                        override suspend fun downloadArtifact(
                            spec: BrokerDownloadSpec,
                            destination: java.nio.file.Path,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                            maxBytes: Long,
                        ): DownloadedArtifact =
                            super.downloadArtifact(spec, destination, config, timeout, maxBytes).copy(
                                resolvedArchiveType = SdkmanArchiveType.TarBz2,
                            )
                    }
                val postDownloadUnsupportedRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = unknownThenBz2Api,
                    )
                val postDownloadOutcome = postDownloadUnsupportedRepo.install("kotlin", "2.5.0")
                assertFalse(postDownloadOutcome.success)
                assertTrue("Unsupported archive format" in postDownloadOutcome.message, postDownloadOutcome.message)

                // 4. SdkmanApiException redacts sensitive SDKMAN home path and credentials
                val leakyApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun resolveBrokerDownload(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): BrokerDownloadSpec =
                            throw SdkmanApiException(
                                "Failed fetching https://user:secretpass@proxy.example/dl for $home",
                            )
                    }
                val leakyRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = leakyApi,
                    )
                val redactedOutcome = leakyRepo.install("kotlin", "2.5.0")
                assertFalse(redactedOutcome.success)
                assertFalse("secretpass" in redactedOutcome.message, "Credentials must be redacted: ${redactedOutcome.message}")
                assertFalse(home.toString() in redactedOutcome.message, "Home path must be redacted: ${redactedOutcome.message}")

                // 5. versions(candidate) and cachedCatalog()
                val cachedEntry =
                    CandidateMetadataCache(
                        items =
                            listOf(
                                CandidateCatalogItem(
                                    name = "kotlin",
                                    displayName = "Kotlin",
                                    stableVersion = "2.5.0",
                                    description = "JVM language",
                                    websiteUrl = "https://kotlinlang.org",
                                    kind = CandidateKind.Sdk,
                                    isInstalled = false,
                                ),
                            ),
                        cachedAtEpochMillis = 1_700_000_000_000L,
                    )
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache = cachedEntry

                        override fun save(items: List<CandidateCatalogItem>) = Unit
                    }
                val readRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        candidateCacheStore = cacheStore,
                        apiClient = StubSdkmanApiClient(),
                    )
                assertEquals(cachedEntry, readRepo.cachedCatalog())
                val kotlinVersions = readRepo.versions("kotlin")
                assertTrue(kotlinVersions.any { it.version == "2.5.0" })

                val emptyVersionsRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("kotlin" to emptyList())),
                    )
                assertFailsWith<IllegalStateException> { emptyVersionsRepo.versions("kotlin") }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun uninstallPreventsProtectedVersionToctouDuringSweep() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-uninstall-pin-toctou-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates/gradle/8.0"))
                Files.createDirectories(home.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    home.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("9.0"),
                )
                val store = InMemoryProtectedVersionStore()
                var loads = 0
                val racingStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> {
                            loads += 1
                            // 1st load: initial pre-check sees unpinned; 2nd load: final check under protectedVersionsMutex sees concurrent pin
                            return if (loads >= 2) setOf(ProtectedVersion("gradle", "8.0")) else store.load()
                        }

                        override fun save(versions: Set<ProtectedVersion>) = store.save(versions)
                    }
                val repo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        protectedVersionStore = racingStore,
                        apiClient = FailingSdkmanApiClient(),
                    )
                val outcome = repo.uninstall("gradle", "8.0")
                assertFalse(outcome.success)
                assertTrue("Unpin" in outcome.message, outcome.message)
                assertTrue(Files.isDirectory(home.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serializesOperationsPreventsProtectedLostUpdatesAndInvalidatesCacheOnHomeSwitch() =
        runTest {
            val root = sdkmanTestDirectory("sdkman-concurrency-r10-03-")
            try {
                val testDispatcher = StandardTestDispatcher(testScheduler)

                // 1. operationMutex serialization preserves active sibling staging directory during concurrent sweep
                val homeA = root.resolve("home-a")
                Files.createDirectories(homeA.resolve("candidates/gradle/9.0"))
                val installEnteredChecksum = CompletableDeferred<Unit>()
                val allowInstallFinish = CompletableDeferred<Unit>()
                val setDefaultEntered = CompletableDeferred<Unit>()
                val installRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { homeA.toString().toPath() },
                        ioDispatcher = testDispatcher,
                        apiClient = StubSdkmanApiClient(),
                        checksumVerifier = { artifact, checksums, enabled ->
                            installEnteredChecksum.complete(Unit)
                            allowInstallFinish.await()
                            SdkmanChecksumVerifier.verify(artifact, checksums, enabled)
                        },
                    )
                val installDeferred = async { installRepo.install("kotlin", "2.5.0") }
                runCurrent()
                assertTrue(installEnteredChecksum.isCompleted, "Install must reach checksum verification while holding operationMutex")
                val activeStageBeforeConcurrent = Files.list(homeA.resolve("tmp/stage")).use { it.toList() }
                assertTrue(activeStageBeforeConcurrent.isNotEmpty(), "Expected active op-* staging directory during install")

                // While install holds operationMutex with an active tmp/stage/op-* dir, launch setDefault (which sweeps tmp/stage/op-*)
                val setDefaultDeferred =
                    async {
                        setDefaultEntered.complete(Unit)
                        installRepo.setDefault("gradle", "9.0")
                    }
                runCurrent()
                assertTrue(setDefaultEntered.isCompleted, "Concurrent setDefault coroutine must have started and attempted operationMutex")
                assertFalse(setDefaultDeferred.isCompleted, "Concurrent setDefault must suspend on operationMutex")
                val activeStageDirs = Files.list(homeA.resolve("tmp/stage")).use { it.toList() }
                assertEquals(
                    activeStageBeforeConcurrent,
                    activeStageDirs,
                    "Active op-* staging directory must not be swept by concurrent operation",
                )

                allowInstallFinish.complete(Unit)
                runCurrent()
                val installRes = installDeferred.await()
                val defaultRes = setDefaultDeferred.await()
                assertTrue(installRes.success, installRes.message)
                assertTrue(defaultRes.success, defaultRes.message)
                assertTrue(Files.isDirectory(homeA.resolve("candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))

                // 2. protectedVersionsMutex prevents lost updates across concurrent setVersionProtected calls
                val pinIoQueue = ArrayDeque<Runnable>()
                val pin1IoDispatched = CompletableDeferred<Unit>()
                val pinIoDispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(
                            context: CoroutineContext,
                            block: Runnable,
                        ) {
                            pinIoQueue.addLast(block)
                            pin1IoDispatched.complete(Unit)
                        }
                    }
                val pin1Entered = CompletableDeferred<Unit>()
                val pin2Entered = CompletableDeferred<Unit>()
                val backingPins = AtomicReference(emptySet<ProtectedVersion>())
                var loadCount = 0
                val synchronizedStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> {
                            loadCount += 1
                            return backingPins.get()
                        }

                        override fun save(versions: Set<ProtectedVersion>) {
                            backingPins.set(versions)
                        }
                    }
                val pinRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { homeA.toString().toPath() },
                        protectedVersionStore = synchronizedStore,
                        ioDispatcher = pinIoDispatcher,
                        apiClient = FailingSdkmanApiClient(),
                    )
                val pin1 =
                    async {
                        pin1Entered.complete(Unit)
                        pinRepo.setVersionProtected("gradle", "9.0", true)
                    }
                runCurrent()
                assertTrue(pin1Entered.isCompleted)
                assertTrue(pin1IoDispatched.isCompleted)
                assertFalse(pin1.isCompleted, "pin1 must be paused inside protectedVersionsMutex awaiting pinIoDispatcher")
                assertEquals(1, pinIoQueue.size)
                assertEquals(0, loadCount)

                val pin2 =
                    async {
                        pin2Entered.complete(Unit)
                        pinRepo.setVersionProtected("kotlin", "2.5.0", true)
                    }
                runCurrent()
                assertTrue(pin2Entered.isCompleted)
                assertFalse(pin2.isCompleted, "pin2 must suspend on protectedVersionsMutex while pin1 holds it")
                assertEquals(1, pinIoQueue.size, "pin2 must not dispatch to pinIoDispatcher until pin1 releases protectedVersionsMutex")

                // Only pin1 executes on pinIoDispatcher while pin2 remains excluded by protectedVersionsMutex
                pinIoQueue.removeFirst().run()
                assertEquals(1, loadCount, "Only pin1 may load protected versions while holding protectedVersionsMutex")
                runCurrent()
                assertTrue(pin1.isCompleted)
                assertFalse(pin2.isCompleted, "pin2 should now hold protectedVersionsMutex and wait on pinIoDispatcher")
                assertEquals(1, pinIoQueue.size)

                // Now pin2 runs on pinIoDispatcher, observes pin1's saved state, and saves the merged set
                pinIoQueue.removeFirst().run()
                assertEquals(2, loadCount)
                runCurrent()
                assertTrue(pin1.await().success)
                assertTrue(pin2.await().success)

                val pinsDeferred = async { pinRepo.protectedVersions() }
                runCurrent()
                pinIoQueue.removeFirst().run()
                runCurrent()
                assertEquals(
                    setOf(ProtectedVersion("gradle", "9.0"), ProtectedVersion("kotlin", "2.5.0")),
                    pinsDeferred.await(),
                )

                // 3. Injected sdkmanHomeResolver switching from homeA to homeB invalidates catalog cache
                val homeB = root.resolve("home-b")
                Files.createDirectories(homeB.resolve("candidates/java/21.0.5-tem"))
                val activeHome = AtomicReference(homeA.toString().toPath())
                val switchApi = StubSdkmanApiClient()
                val switchRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { activeHome.get() },
                        ioDispatcher = testDispatcher,
                        apiClient = switchApi,
                    )
                val catalogA = switchRepo.catalog()
                assertEquals(1, switchApi.calls.count { it == "fetchCandidatesCatalogRaw" })
                assertTrue(catalogA.first { it.name == "kotlin" }.isInstalled)

                // Switch resolver from homeA to homeB and refresh environment via detect()
                activeHome.set(homeB.toString().toPath())
                assertTrue(switchRepo.detect().isInstalled)
                val catalogB = switchRepo.catalog()
                assertEquals(2, switchApi.calls.count { it == "fetchCandidatesCatalogRaw" })
                assertFalse(catalogB.first { it.name == "kotlin" }.isInstalled)
                assertTrue(catalogB.first { it.name == "java" }.isInstalled)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun catalogRefreshErrorsConnectivitySelfUpdateMissingHomeBootstrapEmptyAndCurrentLinkEdgeCases(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-repo-r10-05-")
            try {
                // 1. catalog(refreshMetadata = true) success & failure continuation
                val refreshHome = root.resolve("refresh-home")
                Files.createDirectories(refreshHome.resolve("candidates"))
                val refreshOkApi = StubSdkmanApiClient()
                val refreshOkRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHome.toString().toPath() },
                        apiClient = refreshOkApi,
                    )
                val refreshedCatalog = refreshOkRepo.catalog(refreshMetadata = true)
                assertTrue(refreshedCatalog.any { it.name == "kotlin" })
                assertTrue("fetchCandidateIds" in refreshOkApi.calls)
                assertEquals("java,kotlin,gradle", Files.readString(refreshHome.resolve("var/candidates")))

                val refreshFailContinueApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun fetchCandidateIds(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): List<String> = throw SdkmanApiException("metadata endpoint down", statusCode = 502)
                    }
                val refreshContinueRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHome.toString().toPath() },
                        apiClient = refreshFailContinueApi,
                    )
                val continuedCatalog = refreshContinueRepo.catalog(refreshMetadata = true)
                assertTrue(continuedCatalog.any { it.name == "java" })

                // 2. catalog() API error & unparseable response
                val failingCatalogApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun fetchCandidatesCatalogRaw(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): String = throw SdkmanApiException("Failed https://u:secretpass@api.example for $refreshHome")
                    }
                val apiErrorRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHome.toString().toPath() },
                        apiClient = failingCatalogApi,
                    )
                val apiFailure = assertFailsWith<IllegalStateException> { apiErrorRepo.catalog() }
                assertFalse("secretpass" in apiFailure.message.orEmpty())
                assertFalse(refreshHome.toString() in apiFailure.message.orEmpty())

                val unparseableRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(catalogRaw = "<html>unexpected proxy page</html>"),
                    )
                val parseFailure = assertFailsWith<IllegalStateException> { unparseableRepo.catalog() }
                assertTrue("no parseable packages" in parseFailure.message.orEmpty())

                // 3. checkConnectivity() unexpected exception -> Indeterminate
                val throwingHealthApi =
                    object : StubSdkmanApiClient() {
                        override suspend fun probeHealth(
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): com.worxbend.zephyr.domain.ConnectivityDiagnostic = throw IllegalStateException("TLS context error")
                    }
                val healthRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { refreshHome.toString().toPath() },
                        apiClient = throwingHealthApi,
                    )
                val connStatus = healthRepo.checkConnectivity()
                assertEquals(ConnectivityState.Offline, connStatus.state)
                assertEquals(ConnectivityOutcome.Indeterminate, connStatus.diagnostic?.outcome)

                // 4. selfUpdate() on missing home returns Failed without calling API
                val missingHome = root.resolve("missing-self-update")
                val missingHomeRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { missingHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient("selfUpdate on missing home must not call API"),
                    )
                val selfUpdateMissing = assertIs<SdkmanSelfUpdateStatus.Failed>(missingHomeRepo.selfUpdate())
                assertFalse(selfUpdateMissing.indeterminate)

                // 5. install() bootstrapping an existing empty $SDKMAN_DIR (no candidates/ yet)
                val emptyExistingHome = root.resolve("empty-existing-home")
                Files.createDirectories(emptyExistingHome)
                val emptyHomeRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { emptyExistingHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )
                assertFalse(emptyHomeRepo.detect().isInstalled)
                val bootstrapInstall = emptyHomeRepo.install("kotlin", "2.5.0")
                assertTrue(bootstrapInstall.success, bootstrapInstall.message)
                assertTrue(emptyHomeRepo.detect().isInstalled)
                assertTrue(Files.isDirectory(emptyExistingHome.resolve("candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isRegularFile(emptyExistingHome.resolve("var/platform"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isRegularFile(emptyExistingHome.resolve("etc/config"), LinkOption.NOFOLLOW_LINKS))

                // 6. Broken vs unverifiable `current` links in setDefault() and cleanLocalOnly()
                val brokenLinkHome = root.resolve("broken-current-home")
                Files.createDirectories(brokenLinkHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(brokenLinkHome.resolve("candidates/gradle/9.0"))
                Files.createSymbolicLink(
                    brokenLinkHome.resolve("candidates/gradle/current"),
                    java.nio.file.Path
                        .of("deleted-version"),
                )
                val localOnlyApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")))
                val brokenLinkRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { brokenLinkHome.toString().toPath() },
                        apiClient = localOnlyApi,
                    )
                // Broken current link allows cleaning confirmed local-only version and repairing via setDefault
                val cleanedWithBrokenLink = brokenLinkRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertTrue(cleanedWithBrokenLink.success, cleanedWithBrokenLink.message)
                assertFalse(Files.exists(brokenLinkHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
                val repairedDefault = brokenLinkRepo.setDefault("gradle", "9.0")
                assertTrue(repairedDefault.success, repairedDefault.message)
                assertEquals(
                    java.nio.file.Path
                        .of("9.0"),
                    Files.readSymbolicLink(brokenLinkHome.resolve("candidates/gradle/current")),
                )

                val unverifiableHome = root.resolve("unverifiable-current-home")
                Files.createDirectories(unverifiableHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(unverifiableHome.resolve("candidates/gradle/9.0"))
                Files.writeString(unverifiableHome.resolve("candidates/gradle/current"), "regular-file-not-symlink")
                val unverifiableRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { unverifiableHome.toString().toPath() },
                        apiClient = localOnlyApi,
                    )
                assertEquals(CommandOutcomeStatus.Indeterminate, unverifiableRepo.setDefault("gradle", "9.0").status)
                assertEquals(CommandOutcomeStatus.Indeterminate, unverifiableRepo.cleanLocalOnly("gradle", listOf("8.0")).status)
                assertTrue(Files.isDirectory(unverifiableHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))

                // 7. Untrusted remote evidence (empty remote version list) blocks cleanLocalOnly
                val untrustedHome = root.resolve("untrusted-evidence-home")
                Files.createDirectories(untrustedHome.resolve("candidates/gradle/8.0"))
                val emptyRemoteApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to emptyList()))
                val untrustedRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { untrustedHome.toString().toPath() },
                        apiClient = emptyRemoteApi,
                    )
                val untrustedOutcome = untrustedRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(untrustedOutcome.success)
                assertTrue("incomplete" in untrustedOutcome.message, untrustedOutcome.message)
                assertTrue(Files.isDirectory(untrustedHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun detectPerformsZeroChildProbesOnUnsafeOrNonCanonicalHome(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-detect-zero-probe-r05-05-")
            try {
                fun assertZeroChildProbes(
                    home: Path,
                    baseFs: FileSystem = FileSystem.SYSTEM,
                    canonicalizeOverride: ((Path) -> Path)? = null,
                    metadataOverride: ((Path) -> FileMetadata?)? = null,
                ) = runBlocking {
                    val probedChildren = mutableListOf<Path>()
                    val homePrefix = "$home/"
                    val recordingFs =
                        object : ForwardingFileSystem(baseFs) {
                            override fun metadataOrNull(path: Path): FileMetadata? {
                                if (path.toString().startsWith(homePrefix)) {
                                    probedChildren += path
                                }
                                return if (metadataOverride != null) metadataOverride(path) else super.metadataOrNull(path)
                            }

                            override fun canonicalize(path: Path): Path =
                                if (canonicalizeOverride != null) canonicalizeOverride(path) else super.canonicalize(path)
                        }
                    val repo =
                        JvmSdkmanRepository(
                            fileSystem = recordingFs,
                            sdkmanHomeResolver = { home },
                            apiClient = FailingSdkmanApiClient("detect must not call API"),
                        )
                    val status = repo.detect()
                    assertFalse(status.isInstalled, "Expected detect() to fail closed for $home")
                    assertTrue(
                        probedChildren.isEmpty(),
                        "Expected zero child probes for unsafe home $home, but probed: $probedChildren",
                    )
                }

                // 1. Missing home
                assertZeroChildProbes(root.resolve("missing-home").toString().toPath())

                // 2. Regular-file home
                val fileHome = root.resolve("file-home")
                Files.writeString(fileHome, "not-a-dir")
                assertZeroChildProbes(fileHome.toString().toPath())

                // 3. Dangling-symlink home
                val danglingHome = root.resolve("dangling-home")
                Files.createSymbolicLink(danglingHome, root.resolve("nowhere"))
                assertZeroChildProbes(danglingHome.toString().toPath())

                // 4. Non-canonical home (e.g. symlinked/relocated after locateHome) triggers zero child probes
                val realHome = root.resolve("real-home")
                val otherHome = root.resolve("other-home")
                Files.createDirectories(realHome.resolve("candidates"))
                Files.createDirectories(otherHome.resolve("candidates"))
                var canonicalizeCalls = 0
                assertZeroChildProbes(
                    home = realHome.toString().toPath(),
                    canonicalizeOverride = { path ->
                        canonicalizeCalls += 1
                        // 1st call is locateHome() -> returns realHome; 2nd call is detect() canonicality check -> returns otherHome
                        if (canonicalizeCalls == 1) {
                            FileSystem.SYSTEM.canonicalize(path)
                        } else {
                            otherHome.toRealPath().toString().toPath()
                        }
                    },
                )

                // 5. Symlinked home observed by metadataOrNull triggers zero child probes
                assertZeroChildProbes(
                    home = realHome.toString().toPath(),
                    metadataOverride = { path ->
                        if (path == realHome.toRealPath().toString().toPath()) {
                            FileMetadata(
                                isRegularFile = false,
                                isDirectory = true,
                                symlinkTarget = otherHome.toString().toPath(),
                            )
                        } else {
                            FileSystem.SYSTEM.metadataOrNull(path)
                        }
                    },
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun refreshCandidateMetadataFailsClosedBeforeApiOnUnsafeHomeOrVarPaths(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-refresh-preflight-r05-07-")
            try {
                val outside = root.resolve("outside")
                Files.createDirectories(outside)
                val outsideFile = root.resolve("outside-file.txt")
                Files.writeString(outsideFile, "external")

                suspend fun assertRefreshRejectedBeforeApi(home: java.nio.file.Path) {
                    val repo =
                        JvmSdkmanRepository(
                            fileSystem = FileSystem.SYSTEM,
                            sdkmanHomeResolver = { home.toString().toPath() },
                            apiClient = FailingSdkmanApiClient("refreshCandidateMetadata must fail before API for $home"),
                        )
                    val outcome = repo.refreshCandidateMetadata()
                    assertFalse(outcome.success, "Expected failure for $home")
                    assertEquals(CommandOutcomeStatus.Indeterminate, outcome.status, outcome.message)
                }

                // 1. Regular-file home
                val fileHome = root.resolve("file-home")
                Files.writeString(fileHome, "not-a-dir")
                assertRefreshRejectedBeforeApi(fileHome)

                // 2. Dangling-symlink home
                val danglingHome = root.resolve("dangling-home")
                Files.createSymbolicLink(danglingHome, root.resolve("nowhere"))
                assertRefreshRejectedBeforeApi(danglingHome)

                // 3. Symlinked var directory
                val symlinkVarHome = root.resolve("symlink-var-home")
                Files.createDirectories(symlinkVarHome.resolve("candidates"))
                Files.createSymbolicLink(symlinkVarHome.resolve("var"), outside)
                assertRefreshRejectedBeforeApi(symlinkVarHome)

                // 4. Regular-file var entry
                val fileVarHome = root.resolve("file-var-home")
                Files.createDirectories(fileVarHome.resolve("candidates"))
                Files.writeString(fileVarHome.resolve("var"), "not-a-dir")
                assertRefreshRejectedBeforeApi(fileVarHome)

                // 5. Symlinked var/candidates file
                val symlinkCandidatesCacheHome = root.resolve("symlink-var-candidates-home")
                Files.createDirectories(symlinkCandidatesCacheHome.resolve("candidates"))
                Files.createDirectories(symlinkCandidatesCacheHome.resolve("var"))
                Files.createSymbolicLink(symlinkCandidatesCacheHome.resolve("var/candidates"), outsideFile)
                assertRefreshRejectedBeforeApi(symlinkCandidatesCacheHome)

                // 6. Symlinked var/metadata directory
                val symlinkMetadataHome = root.resolve("symlink-var-metadata-home")
                Files.createDirectories(symlinkMetadataHome.resolve("candidates"))
                Files.createDirectories(symlinkMetadataHome.resolve("var"))
                Files.createSymbolicLink(symlinkMetadataHome.resolve("var/metadata"), outside)
                assertRefreshRejectedBeforeApi(symlinkMetadataHome)
                assertEquals("external", Files.readString(outsideFile))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun mutationPostconditionsAndCommandSatisfactionCoverUnsatisfiedIndeterminateAndInvalidCases(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-postcond-r10-05-")
            try {
                // 1. install() postcondition Unsatisfied (moveDirectory no-op leaves target absent) -> Failed
                val installUnsatHome = root.resolve("install-unsat")
                Files.createDirectories(installUnsatHome.resolve("candidates"))
                val noOpMoveManager = SdkmanFilesystemManager(moveDirectory = { _, _ -> })
                val installUnsatRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { installUnsatHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                        filesystemManager = noOpMoveManager,
                    )
                val installUnsat = installUnsatRepo.install("kotlin", "2.5.0")
                assertFalse(installUnsat.success)
                assertEquals(CommandOutcomeStatus.Failed, installUnsat.status)
                assertTrue("not present" in installUnsat.message, installUnsat.message)

                // 2. install() postcondition Indeterminate (IOException during post-install stat) -> Indeterminate
                val installIndetHome = root.resolve("install-indet")
                Files.createDirectories(installIndetHome.resolve("candidates"))
                var failInstallPostStat = false
                val installIndetFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failInstallPostStat && path.name == "2.5.0") {
                                throw IOException("post-install stat failure")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val installIndetManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            Files.move(src, dst)
                            failInstallPostStat = true
                        },
                    )
                val installIndetRepo =
                    JvmSdkmanRepository(
                        fileSystem = installIndetFs,
                        sdkmanHomeResolver = { installIndetHome.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                        filesystemManager = installIndetManager,
                    )
                val installIndet = installIndetRepo.install("kotlin", "2.5.0")
                assertFalse(installIndet.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, installIndet.status)

                // 3. uninstall() postcondition Unsatisfied (moveDirectory no-op leaves version installed) -> Failed
                val uninstallUnsatHome = root.resolve("uninstall-unsat")
                Files.createDirectories(uninstallUnsatHome.resolve("candidates/gradle/8.0"))
                val uninstallUnsatRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { uninstallUnsatHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                        filesystemManager = noOpMoveManager,
                    )
                val uninstallUnsat = uninstallUnsatRepo.uninstall("gradle", "8.0")
                assertFalse(uninstallUnsat.success)
                assertEquals(CommandOutcomeStatus.Failed, uninstallUnsat.status)
                assertTrue("still installed" in uninstallUnsat.message, uninstallUnsat.message)

                // 4. uninstall() postcondition Indeterminate (IOException on post-uninstall stat) -> Indeterminate
                val uninstallIndetHome = root.resolve("uninstall-indet")
                Files.createDirectories(uninstallIndetHome.resolve("candidates/gradle/8.0"))
                var failUninstallPostStat = false
                val uninstallIndetFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failUninstallPostStat && path.name == "8.0") {
                                throw IOException("post-uninstall stat failure")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val uninstallIndetManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            Files.move(src, dst)
                            failUninstallPostStat = true
                        },
                    )
                val uninstallIndetRepo =
                    JvmSdkmanRepository(
                        fileSystem = uninstallIndetFs,
                        sdkmanHomeResolver = { uninstallIndetHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                        filesystemManager = uninstallIndetManager,
                    )
                val uninstallIndet = uninstallIndetRepo.uninstall("gradle", "8.0")
                assertFalse(uninstallIndet.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, uninstallIndet.status)

                // 5. setDefault() postcondition Unsatisfied & Indeterminate
                val setDefaultHome = root.resolve("set-default-postcond")
                Files.createDirectories(setDefaultHome.resolve("candidates/gradle/8.0"))
                Files.createDirectories(setDefaultHome.resolve("candidates/gradle/9.0"))
                var postSetDefaultMode = "unsatisfied"
                var currentMetadataCalls = 0
                val setDefaultPostFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path.name == "current") {
                                currentMetadataCalls += 1
                                // Call 1: pre-check priorDefault; Call 2: post-check after setDefaultLink
                                if (currentMetadataCalls == 2) {
                                    when (postSetDefaultMode) {
                                        "unsatisfied" -> return null
                                        "indeterminate" -> throw IOException("post-default stat failure")
                                    }
                                }
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val setDefaultRepo =
                    JvmSdkmanRepository(
                        fileSystem = setDefaultPostFs,
                        sdkmanHomeResolver = { setDefaultHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                val defaultUnsat = setDefaultRepo.setDefault("gradle", "9.0")
                assertFalse(defaultUnsat.success)
                assertEquals(CommandOutcomeStatus.Failed, defaultUnsat.status)
                assertTrue("default is not 9.0" in defaultUnsat.message, defaultUnsat.message)

                Files.deleteIfExists(setDefaultHome.resolve("candidates/gradle/current"))
                postSetDefaultMode = "indeterminate"
                currentMetadataCalls = 0
                val defaultIndet = setDefaultRepo.setDefault("gradle", "9.0")
                assertFalse(defaultIndet.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, defaultIndet.status)

                // 6. cleanLocalOnly() postcondition Unsatisfied, Indeterminate, and per-version pre-check Indeterminate
                val localOnlyApi = StubSdkmanApiClient(versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")))

                val cleanUnsatHome = root.resolve("clean-unsat")
                Files.createDirectories(cleanUnsatHome.resolve("candidates/gradle/8.0"))
                val cleanUnsatRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { cleanUnsatHome.toString().toPath() },
                        apiClient = localOnlyApi,
                        filesystemManager = noOpMoveManager,
                    )
                val cleanUnsat = cleanUnsatRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(cleanUnsat.success)
                assertEquals(CommandOutcomeStatus.Failed, cleanUnsat.status)
                assertTrue("still installed after cleanup" in cleanUnsat.message, cleanUnsat.message)

                val cleanIndetHome = root.resolve("clean-indet")
                Files.createDirectories(cleanIndetHome.resolve("candidates/gradle/8.0"))
                var failCleanPostStat = false
                val cleanIndetFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (failCleanPostStat && path.name == "8.0") {
                                throw IOException("post-clean stat failure")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val cleanIndetManager =
                    SdkmanFilesystemManager(
                        moveDirectory = { src, dst ->
                            Files.move(src, dst)
                            failCleanPostStat = true
                        },
                    )
                val cleanIndetRepo =
                    JvmSdkmanRepository(
                        fileSystem = cleanIndetFs,
                        sdkmanHomeResolver = { cleanIndetHome.toString().toPath() },
                        apiClient = localOnlyApi,
                        filesystemManager = cleanIndetManager,
                    )
                val cleanIndet = cleanIndetRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(cleanIndet.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, cleanIndet.status)

                // Pre-check Indeterminate inside cleanLocalOnly (version replaced by regular file during versionReport)
                val cleanPreIndetHome = root.resolve("clean-pre-indet")
                Files.createDirectories(cleanPreIndetHome.resolve("candidates/gradle/8.0"))
                val replaceWithFileApi =
                    StubSdkmanApiClient(
                        versionsByCandidate = mutableMapOf("gradle" to listOf("9.0")),
                        onFetchAllVersions = {
                            Files.delete(cleanPreIndetHome.resolve("candidates/gradle/8.0"))
                            Files.writeString(cleanPreIndetHome.resolve("candidates/gradle/8.0"), "not-a-dir")
                        },
                    )
                val cleanPreIndetRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { cleanPreIndetHome.toString().toPath() },
                        apiClient = replaceWithFileApi,
                    )
                val cleanPreIndet = cleanPreIndetRepo.cleanLocalOnly("gradle", listOf("8.0"))
                assertFalse(cleanPreIndet.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, cleanPreIndet.status)

                // 7. commandSatisfaction() invalid-input guard, SelfUpdate, Indeterminate, and Unsatisfied cases
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.Install, "../kotlin", "2.5.0")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.Install, "kotlin", "current")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "../kotlin", "2.5.0")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "kotlin", "bad/ver")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "../kotlin", "2.5.0")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "current")
                }
                assertFailsWith<IllegalArgumentException> {
                    PlannedSdkmanCommand(SdkmanCommandAction.SelfUpdate, "kotlin", "2.5.0")
                }

                val satHome = root.resolve("command-sat")
                Files.createDirectories(satHome.resolve("candidates/kotlin/2.5.0"))
                Files.createDirectories(satHome.resolve("candidates/kotlin/2.4.21"))
                Files.writeString(satHome.resolve("candidates/kotlin/2.3.0"), "not-a-directory")
                Files.createSymbolicLink(
                    satHome.resolve("candidates/kotlin/current"),
                    java.nio.file.Path
                        .of("2.5.0"),
                )
                val satRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { satHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SelfUpdate)),
                )
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Install, "kotlin", "2.3.0")),
                )
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "kotlin", "2.3.0")),
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, "kotlin", "2.5.0")),
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.4.21")),
                )

                // Regular-file `current` yields Indeterminate for SetDefault commandSatisfaction
                Files.delete(satHome.resolve("candidates/kotlin/current"))
                Files.writeString(satHome.resolve("candidates/kotlin/current"), "not-a-symlink")
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    satRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "kotlin", "2.5.0")),
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }
}
