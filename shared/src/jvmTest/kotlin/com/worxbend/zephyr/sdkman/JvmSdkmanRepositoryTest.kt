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
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
}
