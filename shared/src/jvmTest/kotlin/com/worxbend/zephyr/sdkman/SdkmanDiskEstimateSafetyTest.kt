package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.StorageUnknownReason
import com.worxbend.zephyr.domain.UninstallTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdkmanDiskEstimateSafetyTest {
    @Test
    fun mixedKnownAndMissingBatchUninstallIsUnknown() =
        runBlocking {
            withInstallations { home ->
                val repository = repository(FileSystem.SYSTEM, home)
                val estimate =
                    repository.estimateDiskImpact(
                        SdkmanTransaction.BatchUninstall(
                            listOf(
                                UninstallTarget("gradle", "8.0"),
                                UninstallTarget("gradle", "missing"),
                            ),
                        ),
                    )
                assertEquals(DiskImpactKind.Unknown, estimate.kind)
                assertEquals(EstimateConfidence.Unknown, estimate.confidence)
                assertNull(estimate.bytes)
            }
        }

    @Test
    fun everyAggregatePreservesOverflowAsUnknown() =
        runBlocking {
            withInstallations { home ->
                val fileSystem =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? =
                            if (path.name == "payload") {
                                FileMetadata(isRegularFile = true, isDirectory = false, size = Long.MAX_VALUE)
                            } else {
                                super.metadataOrNull(path)
                            }
                    }
                val repository = repository(fileSystem, home)
                val transactions =
                    listOf(
                        SdkmanTransaction.BatchUninstall(listOf(UninstallTarget("gradle", "8.0"), UninstallTarget("gradle", "9.0"))),
                        SdkmanTransaction.CleanLocalOnly("gradle", listOf("8.0", "9.0")),
                        SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "10.0"), InstallTarget("gradle", "11.0"))),
                        SdkmanTransaction.SnapshotRestore(
                            listOf(
                                PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "10.0"),
                                PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "11.0"),
                            ),
                        ),
                    )
                for (transaction in transactions) {
                    val estimate = repository.estimateDiskImpact(transaction)
                    assertEquals(EstimateConfidence.Unknown, estimate.confidence, transaction.toString())
                    assertNull(estimate.bytes, transaction.toString())
                }
            }
        }

    @Test
    fun estimateDiskImpactHonorsCooperativeCoroutineCancellation() =
        runBlocking {
            withInstallations { home ->
                // Create enough files to cross STORAGE_SCAN_CANCELLATION_CHECK_INTERVAL (256)
                val heavyVersion = home / "candidates" / "gradle" / "8.0"
                val sub = heavyVersion / "many"
                FileSystem.SYSTEM.createDirectories(sub)
                for (i in 0 until 300) {
                    FileSystem.SYSTEM.write(sub / "f-$i.bin") { write(ByteArray(4)) }
                }

                for (transaction in listOf(
                    SdkmanTransaction.Install("gradle", "10.0"),
                    SdkmanTransaction.Uninstall("gradle", "8.0"),
                    SdkmanTransaction.CleanLocalOnly("gradle", listOf("8.0", "9.0")),
                )) {
                    val scanStarted = CompletableDeferred<Unit>()
                    lateinit var job: Job
                    val cancellingFs =
                        object : ForwardingFileSystem(FileSystem.SYSTEM) {
                            override fun list(dir: Path): List<Path> {
                                if (dir.name == "many") {
                                    scanStarted.complete(Unit)
                                    job.cancel()
                                }
                                return super.list(dir)
                            }
                        }
                    val repo = repository(cancellingFs, home)
                    var sawCancellation = false
                    job =
                        launch {
                            try {
                                repo.estimateDiskImpact(transaction)
                            } catch (cancelled: CancellationException) {
                                sawCancellation = true
                                throw cancelled
                            }
                        }
                    scanStarted.await()
                    job.join()
                    assertTrue(job.isCancelled, "Expected estimateDiskImpact($transaction) to be cancelled")
                    assertTrue(sawCancellation, "Expected CancellationException for $transaction")
                }

                // Direct checkActive callback cancellation inside SdkmanStorageAndIntegrity.estimateDiskImpact
                val storage = SdkmanStorageAndIntegrity(FileSystem.SYSTEM)
                assertFailsWith<CancellationException> {
                    storage.estimateDiskImpact(
                        sdkmanHome = home,
                        transaction = SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "10.0"))),
                        installedVersionsFor = { _, _ -> listOf("8.0") },
                        versionPathState = { _, _ -> PathPostcondition.Satisfied },
                        checkActive = { throw CancellationException("cancelled") },
                    )
                }
            }
        }

    @Test
    fun measureStorageDirectoryCoversChangedDuringScanSymlinkNotDirectoryUnreadableAndUnsupported() {
        val rootNio = sdkmanTestDirectory("sdkman-measure-reasons-")
        try {
            val root = rootNio.toString().toPath()
            val dir = root / "version"
            FileSystem.SYSTEM.createDirectories(dir)
            val file = dir / "data.bin"
            FileSystem.SYSTEM.write(file) { write(ByteArray(16)) }

            val regularFilePath = root / "plain.txt"
            FileSystem.SYSTEM.write(regularFilePath) { writeUtf8("not-a-dir") }
            val symlinkPath = rootNio.resolve("link-to-dir")
            Files.createSymbolicLink(symlinkPath, rootNio.resolve("version"))

            // 1. SymbolicLink & NotDirectory
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.SymbolicLink),
                measureStorageDirectory(FileSystem.SYSTEM, symlinkPath.toString().toPath()),
            )
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.NotDirectory),
                measureStorageDirectory(FileSystem.SYSTEM, regularFilePath),
            )

            // 2. ChangedDuringScan: file disappears during walk
            val vanishingFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? =
                        if (path.name == "data.bin") null else super.metadataOrNull(path)
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.ChangedDuringScan),
                measureStorageDirectory(vanishingFs, dir),
            )

            // 3. ChangedDuringScan: file size changes on fingerprint re-verification pass
            val dataStatCalls = AtomicInteger(0)
            val mutatingFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? {
                        val base = super.metadataOrNull(path) ?: return null
                        if (path.name == "data.bin" && dataStatCalls.incrementAndGet() >= 2) {
                            return base.copy(size = (base.size ?: 0L) + 10L)
                        }
                        return base
                    }
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.ChangedDuringScan),
                measureStorageDirectory(mutatingFs, dir),
            )

            // 4. Unreadable: root metadata IOException, list IOException, child metadata IOException, negative/null file size
            val rootErrorFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? = throw IOException("stat failed")
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(rootErrorFs, dir),
            )

            val listErrorFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun list(dir: Path): List<Path> = throw IOException("list failed")
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(listErrorFs, dir),
            )

            val childErrorFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? {
                        if (path.name == "data.bin") throw IOException("child stat failed")
                        return super.metadataOrNull(path)
                    }
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(childErrorFs, dir),
            )

            val negativeSizeFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? =
                        if (path.name == "data.bin") {
                            FileMetadata(isRegularFile = true, isDirectory = false, size = -5L)
                        } else {
                            super.metadataOrNull(path)
                        }
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(negativeSizeFs, dir),
            )

            // 5. UnsupportedEntry (e.g., FIFO/socket: neither regular file, directory, nor symlink)
            val unsupportedFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? =
                        if (path.name == "data.bin") {
                            FileMetadata(isRegularFile = false, isDirectory = false)
                        } else {
                            super.metadataOrNull(path)
                        }
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.UnsupportedEntry),
                measureStorageDirectory(unsupportedFs, dir),
            )

            // 6. Overflow when two files exceed Long.MAX_VALUE
            FileSystem.SYSTEM.write(dir / "data2.bin") { write(ByteArray(16)) }
            val overflowFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? =
                        if (path.name.endsWith(".bin")) {
                            FileMetadata(isRegularFile = true, isDirectory = false, size = Long.MAX_VALUE)
                        } else {
                            super.metadataOrNull(path)
                        }
                }
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Overflow),
                measureStorageDirectory(overflowFs, dir),
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(rootNio.toString().toPath())
        }
    }

    @Test
    fun integrityChecksReportIoFailuresAcrossLayoutCandidatesAndVersionEntries() =
        runBlocking {
            val rootNio = sdkmanTestDirectory("sdkman-integrity-io-")
            try {
                val homeNio = rootNio.resolve("sdkman")
                Files.createDirectories(homeNio.resolve("candidates/gradle/8.0"))
                Files.createDirectories(homeNio.resolve("candidates/kotlin/2.5.0"))
                Files.createDirectories(homeNio.resolve("candidates/kotlin/BAD VERSION"))
                Files.createDirectories(homeNio.resolve("bin"))
                Files.writeString(homeNio.resolve("bin/sdkman-init.sh"), "# init\n")
                val home = homeNio.toString().toPath()

                // 1. IOException inspecting optional core dir and bin/sdkman-init.sh -> Core layout Failed
                val badLayoutFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path.name == "etc" || path.name == "sdkman-init.sh") {
                                throw IOException("simulated layout stat error")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val layoutChecks = repository(badLayoutFs, home).integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, layoutChecks[IntegrityCheckId.RequiredScripts]?.status)
                assertTrue("etc" in layoutChecks[IntegrityCheckId.RequiredScripts]?.detail.orEmpty())
                assertTrue("bin/sdkman-init.sh" in layoutChecks[IntegrityCheckId.RequiredScripts]?.detail.orEmpty())

                // 2. IOException listing candidates directory -> CandidatesDirectory and dependent checks Failed
                val unreadableCandidatesFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir.name == "candidates") throw IOException("candidates unreadable")
                            return super.list(dir)
                        }
                    }
                val candRootChecks = repository(unreadableCandidatesFs, home).integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, candRootChecks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Failed, candRootChecks[IntegrityCheckId.CandidateEntries]?.status)
                assertEquals(IntegrityStatus.Failed, candRootChecks[IntegrityCheckId.VersionEntries]?.status)
                assertEquals(IntegrityStatus.Failed, candRootChecks[IntegrityCheckId.DefaultLinks]?.status)

                // 3. IOException on candidate entry metadata, listing candidate dir, and version entry metadata
                val granularIoFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path.name == "gradle" && path.parent?.name == "candidates") {
                                throw IOException("cannot stat candidate")
                            }
                            if (path.name == "2.5.0") {
                                throw IOException("cannot stat version")
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val granularChecks = repository(granularIoFs, home).integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, granularChecks[IntegrityCheckId.CandidateEntries]?.status)
                assertTrue("gradle" in granularChecks[IntegrityCheckId.CandidateEntries]?.detail.orEmpty())
                assertEquals(IntegrityStatus.Failed, granularChecks[IntegrityCheckId.VersionEntries]?.status)
                assertTrue("kotlin/2.5.0" in granularChecks[IntegrityCheckId.VersionEntries]?.detail.orEmpty())
                assertTrue("BAD VERSION" in granularChecks[IntegrityCheckId.VersionEntries]?.detail.orEmpty())

                // 4. IOException listing a specific candidate directory
                val listCandidateFailFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir.name == "gradle") throw IOException("cannot list gradle")
                            return super.list(dir)
                        }
                    }
                val listCandChecks = repository(listCandidateFailFs, home).integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, listCandChecks[IntegrityCheckId.VersionEntries]?.status)
                assertTrue("gradle" in listCandChecks[IntegrityCheckId.VersionEntries]?.detail.orEmpty())
            } finally {
                FileSystem.SYSTEM.deleteRecursively(rootNio.toString().toPath())
            }
        }

    @Test
    fun integrityChecksFailClosedAndSkipChildProbesForMissingFileOrSymlinkedSdkmanHome() {
        val rootNio = sdkmanTestDirectory("sdkman-integrity-home-guard-")
        try {
            val missingHome = rootNio.resolve("does-not-exist").toString().toPath()
            val regularFileHome = rootNio.resolve("regular-home")
            Files.writeString(regularFileHome, "not-a-dir")
            val realTarget = rootNio.resolve("real-target")
            Files.createDirectories(realTarget.resolve("candidates/gradle/8.0"))
            Files.createDirectories(realTarget.resolve("bin"))
            Files.writeString(realTarget.resolve("bin/sdkman-init.sh"), "# init\n")
            val symlinkHome = rootNio.resolve("symlink-home")
            Files.createSymbolicLink(symlinkHome, realTarget)

            val aliasParent = rootNio.resolve("alias-parent")
            val realParent = rootNio.resolve("real-parent")
            Files.createDirectories(realParent.resolve("home/candidates"))
            Files.createSymbolicLink(aliasParent, realParent)
            val homeUnderSymlinkParent = aliasParent.resolve("home")

            val cases =
                listOf(
                    "missing" to missingHome,
                    "regular-file" to regularFileHome.toString().toPath(),
                    "direct-symlink" to symlinkHome.toString().toPath(),
                    "symlink-parent" to homeUnderSymlinkParent.toString().toPath(),
                )
            for ((label, badHome) in cases) {
                val probedPaths = mutableListOf<Path>()
                val recordingFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            probedPaths += path
                            return super.metadataOrNull(path)
                        }

                        override fun list(dir: Path): List<Path> {
                            probedPaths += dir
                            return super.list(dir)
                        }
                    }
                val checks =
                    SdkmanStorageAndIntegrity(recordingFs)
                        .integrityChecks(badHome) { _, _, _ -> error("inspectCurrentLink must not run for invalid home ($label)") }
                        .associateBy { it.id }

                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.RequiredScripts]?.status, label)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.CandidatesDirectory]?.status, label)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.CandidateEntries]?.status, label)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.VersionEntries]?.status, label)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.DefaultLinks]?.status, label)
                assertTrue(
                    probedPaths.all { it == badHome },
                    "Expected no child probes for $label sdkmanHome, but probed: $probedPaths",
                )
            }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(rootNio.toString().toPath())
        }
    }

    @Test
    fun storageInventoryDeduplicatesDuplicateCandidateVersionRowsFailClosed() =
        runBlocking {
            withInstallations { home ->
                val storage = SdkmanStorageAndIntegrity(FileSystem.SYSTEM)
                val candidatesWithDuplicates =
                    listOf(
                        Candidate(
                            name = "gradle",
                            displayName = "Gradle",
                            kind = CandidateKind.Sdk,
                            installedVersions =
                                listOf(
                                    CandidateVersion(
                                        version = "8.0",
                                        isInstalled = true,
                                        isDefault = false,
                                        remoteAvailability = RemoteAvailability.LocalOnly,
                                    ),
                                    CandidateVersion(
                                        version = "8.0",
                                        isInstalled = true,
                                        isDefault = false,
                                        remoteAvailability = RemoteAvailability.Available,
                                    ),
                                    CandidateVersion(
                                        version = "9.0",
                                        isInstalled = true,
                                        isDefault = false,
                                        remoteAvailability = RemoteAvailability.LocalOnly,
                                    ),
                                ),
                            defaultVersion = null,
                            hasLocalOnlyVersions = true,
                            localOnlyVersionCount = 2,
                            localOnlyVersions = listOf("8.0", "9.0"),
                        ),
                        Candidate(
                            name = "gradle",
                            displayName = "Gradle",
                            kind = CandidateKind.Sdk,
                            installedVersions =
                                listOf(
                                    CandidateVersion(
                                        version = "8.0",
                                        isInstalled = true,
                                        isDefault = true,
                                        remoteAvailability = RemoteAvailability.LocalOnly,
                                    ),
                                    CandidateVersion(
                                        version = "9.0",
                                        isInstalled = true,
                                        isDefault = false,
                                        remoteAvailability = RemoteAvailability.LocalOnly,
                                    ),
                                ),
                            defaultVersion = "8.0",
                            hasLocalOnlyVersions = true,
                            localOnlyVersionCount = 2,
                            localOnlyVersions = listOf("8.0", "9.0"),
                        ),
                    )
                val inventory =
                    storage.storageInventory(
                        sdkmanHome = home,
                        candidates = candidatesWithDuplicates,
                        protected = setOf(ProtectedVersion("gradle", "9.0")),
                        versionPathState = { _, _ -> PathPostcondition.Satisfied },
                        checkActive = {},
                    )
                assertEquals(2, inventory.versions.size)
                val byVersion = inventory.versions.associateBy { it.version }

                val v8 = byVersion.getValue("8.0")
                assertTrue(v8.isDefault, "Duplicate row with isDefault=true must be preserved fail-closed")
                assertEquals(
                    RemoteAvailability.Unknown,
                    v8.remoteAvailability,
                    "Disagreeing LocalOnly vs Available duplicates must fail closed to Unknown",
                )
                assertEquals(StorageMeasurement.Exact(17L), v8.measurement)

                val v9 = byVersion.getValue("9.0")
                assertTrue(v9.isProtected)
                assertEquals(
                    RemoteAvailability.LocalOnly,
                    v9.remoteAvailability,
                    "Agreeing LocalOnly duplicates preserve LocalOnly",
                )
                assertEquals(StorageMeasurement.Exact(17L), v9.measurement)
            }
        }

    @Test
    fun estimateDiskImpactCoversHappyPathSizingMediansMultiCleanAndInvalidIdentifierGuard() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-disk-happy-").toString().toPath()
            try {
                // Gradle: 3 siblings (10, 30, 100 bytes) -> odd median = 30
                for ((ver, size) in listOf("7.0" to 10, "8.0" to 30, "9.0" to 100)) {
                    val dir = root / "candidates" / "gradle" / ver
                    FileSystem.SYSTEM.createDirectories(dir)
                    FileSystem.SYSTEM.write(dir / "payload") { write(ByteArray(size)) }
                }
                // Kotlin: 2 siblings (20, 40 bytes) -> even median = 30
                for ((ver, size) in listOf("2.4.0" to 20, "2.5.0" to 40)) {
                    val dir = root / "candidates" / "kotlin" / ver
                    FileSystem.SYSTEM.createDirectories(dir)
                    FileSystem.SYSTEM.write(dir / "payload") { write(ByteArray(size)) }
                }

                val repo = repository(FileSystem.SYSTEM, root)

                // 1. Install with zero siblings -> Unknown
                val zeroSiblingInstall = repo.estimateDiskImpact(SdkmanTransaction.Install("maven", "3.9.9"))
                assertEquals(DiskImpactKind.Unknown, zeroSiblingInstall.kind)
                assertEquals(EstimateConfidence.Unknown, zeroSiblingInstall.confidence)
                assertNull(zeroSiblingInstall.bytes)

                // 2. BatchInstall sibling median across odd + even sibling counts (30 + 30 = 60)
                val batchInstall =
                    repo.estimateDiskImpact(
                        SdkmanTransaction.BatchInstall(
                            listOf(
                                InstallTarget("gradle", "10.0"),
                                InstallTarget("kotlin", "2.6.0"),
                            ),
                        ),
                    )
                assertEquals(DiskImpactKind.Required, batchInstall.kind)
                assertEquals(EstimateConfidence.Estimated, batchInstall.confidence)
                assertEquals(60L, batchInstall.bytes)

                // 3. BatchUninstall happy-path exact sum (10 + 40 = 50)
                val batchUninstall =
                    repo.estimateDiskImpact(
                        SdkmanTransaction.BatchUninstall(
                            listOf(
                                UninstallTarget("gradle", "7.0"),
                                UninstallTarget("kotlin", "2.5.0"),
                            ),
                        ),
                    )
                assertEquals(DiskImpactKind.Reclaimable, batchUninstall.kind)
                assertEquals(EstimateConfidence.Exact, batchUninstall.confidence)
                assertEquals(50L, batchUninstall.bytes)

                // 4. Multi-version CleanLocalOnly happy-path exact sum (10 + 30 = 40)
                val multiClean = repo.estimateDiskImpact(SdkmanTransaction.CleanLocalOnly("gradle", listOf("7.0", "8.0")))
                assertEquals(DiskImpactKind.Reclaimable, multiClean.kind)
                assertEquals(EstimateConfidence.Exact, multiClean.confidence)
                assertEquals(40L, multiClean.bytes)
                assertTrue("2 selected local version directories" in multiClean.explanation, multiClean.explanation)

                // 5. Invalid identifier guard in reclaimableEstimate
                val storage = SdkmanStorageAndIntegrity(FileSystem.SYSTEM)
                val badCandidate =
                    storage.reclaimableEstimate(
                        sdkmanHome = root,
                        candidate = "../gradle",
                        versions = listOf("8.0"),
                        availableBytes = 1024L,
                        versionPathState = { _, _ -> PathPostcondition.Satisfied },
                    )
                assertEquals(DiskImpactKind.Unknown, badCandidate.kind)
                assertEquals(EstimateConfidence.Unknown, badCandidate.confidence)
                assertNull(badCandidate.bytes)

                val badVersion =
                    storage.reclaimableEstimate(
                        sdkmanHome = root,
                        candidate = "gradle",
                        versions = listOf("8.0", "../9.0"),
                        availableBytes = 1024L,
                        versionPathState = { _, _ -> PathPostcondition.Satisfied },
                    )
                assertEquals(DiskImpactKind.Unknown, badVersion.kind)
                assertEquals(EstimateConfidence.Unknown, badVersion.confidence)
                assertNull(badVersion.bytes)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(root)
            }
        }

    private fun repository(
        fileSystem: FileSystem,
        home: Path,
    ) = JvmSdkmanRepository(
        fileSystem = fileSystem,
        sdkmanHomeResolver = { home },
        apiClient = FailingSdkmanApiClient("Disk estimates must not invoke SDKMAN API"),
    )

    private suspend fun withInstallations(block: suspend (Path) -> Unit) {
        val root = sdkmanTestDirectory("sdkman-size-").toString().toPath()
        try {
            for (version in listOf("8.0", "9.0")) {
                FileSystem.SYSTEM.createDirectories(root / "candidates" / "gradle" / version)
                FileSystem.SYSTEM.write(root / "candidates" / "gradle" / version / "payload") { write(ByteArray(17)) }
            }
            block(root)
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root)
        }
    }
}
