package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.InMemoryPreferences
import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageCleanupDisposition
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.StorageUnknownReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmSdkmanRepositoryTest {
    @Test
    fun measuresLogicalPayloadWithoutFollowingNestedSymlinks() {
        val root = sdkmanTestDirectory("zephyr-storage-test-").toString().toPath()
        val external = sdkmanTestDirectory("zephyr-storage-external-").toString().toPath()
        try {
            val fileSystem = FileSystem.SYSTEM
            fileSystem.createDirectories(root / "nested")
            fileSystem.write(root / "runtime.bin") { write(ByteArray(1_024)) }
            fileSystem.write(root / "nested" / "metadata.bin") { write(ByteArray(512)) }
            fileSystem.write(external / "large.bin") { write(ByteArray(65_536)) }

            assertEquals(StorageMeasurement.Exact(1_536), measureStorageDirectory(fileSystem, root))

            // Temurin JDKs ship relative links under legal/; they add no payload bytes and are never followed.
            fileSystem.createSymlink(root / "nested" / "relative-link", "../runtime.bin".toPath())
            fileSystem.createSymlink(root / "nested" / "dangling", root / "missing.bin")
            fileSystem.createSymlink(root / "external-directory", external)
            assertEquals(StorageMeasurement.Exact(1_536), measureStorageDirectory(fileSystem, root))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
            FileSystem.SYSTEM.deleteRecursively(external, mustExist = false)
        }
    }

    @Test
    fun symlinkedStorageRootRemainsUnknown() {
        val parent = sdkmanTestDirectory("zephyr-storage-root-link-").toString().toPath()
        try {
            val fileSystem = FileSystem.SYSTEM
            val real = parent / "real"
            fileSystem.createDirectories(real)
            fileSystem.write(real / "runtime.bin") { write(ByteArray(1_024)) }
            val linkedRoot = parent / "linked"
            fileSystem.createSymlink(linkedRoot, real)

            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.SymbolicLink),
                measureStorageDirectory(fileSystem, linkedRoot),
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(parent, mustExist = false)
        }
    }

    @Test
    fun marksPayloadUnknownWhenSafeTraversalCapIsExceeded() {
        val root = sdkmanTestDirectory("zephyr-storage-cap-test-").toString().toPath()
        try {
            FileSystem.SYSTEM.write(root / "one.bin") { writeByte(1) }
            FileSystem.SYSTEM.write(root / "two.bin") { writeByte(2) }

            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.EntryLimit),
                measureStorageDirectory(FileSystem.SYSTEM, root, maxEntries = 1),
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun storageInventoryPreservesDefaultProtectionAndRemoteEvidence() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-storage-inventory-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val protected = ProtectedVersion("java", "17.0.1-tem")
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home },
                        protectedVersionStore = InMemoryProtectedVersionStore(setOf(protected)),
                    ) { RecordingRunner(home) }
                repository.detect()
                val candidate = requireNotNull(repository.mergedCandidate("java"))

                val inventory = repository.storageInventory(listOf(candidate))
                val byVersion = inventory.versions.associateBy { it.version }

                assertTrue(requireNotNull(byVersion["17.0.1-tem"]).isProtected)
                assertEquals(StorageCleanupDisposition.BlockedProtected, byVersion["17.0.1-tem"]?.cleanupDisposition)
                assertTrue(requireNotNull(byVersion["21.0.5-tem"]).isDefault)
                assertEquals(StorageCleanupDisposition.BlockedDefault, byVersion["21.0.5-tem"]?.cleanupDisposition)
                assertTrue(inventory.total.isExact)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun rejectsUnsafeCommandIdentifiersBeforeInvokingSdkman() =
        runBlocking {
            val runner = RecordingRunner()
            val repository = JvmSdkmanRepository(FileSystem.SYSTEM) { runner }

            val unsafeCandidate = repository.install("../java", "21.0.1-tem")
            val unsafeVersion = repository.uninstall("java", "21; rm -rf /")
            val emptyCleanRequest = repository.cleanLocalOnly("java", emptyList())

            assertFalse(unsafeCandidate.success)
            assertFalse(unsafeVersion.success)
            assertFalse(emptyCleanRequest.success)
            assertEquals(0, runner.commands.size)
        }

    @Test
    fun rejectsUnsafeCandidateBeforeAccessingFilesystem() =
        runBlocking {
            val repository = JvmSdkmanRepository(FileSystem.SYSTEM) { RecordingRunner() }

            assertFailsWith<IllegalArgumentException> { repository.mergedCandidate("../../etc") }
            Unit
        }

    @Test
    fun invalidatesTheCatalogAfterMetadataRefresh() =
        runBlocking {
            val runner = RecordingRunner()
            val home = sdkmanTestDirectory("zephyr-catalog-refresh-").toString().toPath()
            try {
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }
                repository.catalog(refreshMetadata = false)
                repository.catalog(refreshMetadata = false)
                repository.refreshCandidateMetadata()
                repository.catalog(refreshMetadata = false)
                assertEquals(2, runner.commands.count { it == SdkmanCommand.ListCandidates })
                assertEquals(1, runner.commands.count { it == SdkmanCommand.UpdateCandidateMetadata })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home)
            }
        }

    @Test
    fun acceptsStandardSdkmanIdentifiers() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val outcome = repository.install("java", "25.0.1-tem")

                assertTrue(outcome.success)
                assertEquals(CommandOutcomeStatus.Applied, outcome.status)
                assertEquals(SdkmanCommand.Install("java", "25.0.1-tem"), runner.commands.single())
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun mergesFilesystemVersionsAndProtectsTheDefaultVersionDuringCleanup() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                assertTrue(repository.detect().isInstalled)
                val installed = repository.installedCandidates()
                val merged = repository.mergedCandidate("java")
                val cleanup = repository.cleanLocalOnly("java", listOf("21.0.5-tem"))

                assertEquals(listOf("java"), installed.map { it.name })
                assertEquals("21.0.5-tem", installed.single().defaultVersion)
                assertEquals(listOf("17.0.1-tem"), merged?.localOnlyVersions)
                assertTrue(merged?.installedVersions?.first { it.version == "17.0.1-tem" }?.isInstalled == true)
                assertFalse(cleanup.success)
                assertFalse(runner.commands.any { it is SdkmanCommand.Uninstall })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun ignoresMalformedOrSymlinkedSdkmanEntriesDuringFilesystemDiscovery() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val fileSystem = FileSystem.SYSTEM
                fileSystem.createDirectories(home / "candidates" / "invalid;candidate" / "1.0")
                fileSystem.createDirectories(home / "candidates" / "java" / "invalid;version")
                fileSystem.createDirectories(home / "outside" / "99.0")
                fileSystem.createSymlink(home / "candidates" / "evil-link", home / "candidates" / "java")
                fileSystem.createDirectories(home / "candidates" / "gradle" / "8.0")
                fileSystem.createSymlink(home / "candidates" / "gradle" / "current", home / "outside" / "99.0")
                val repository = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner() }

                val installed = repository.installedCandidates()

                assertEquals(listOf("java", "gradle"), installed.map { it.name })
                assertEquals(listOf("17.0.1-tem", "21.0.5-tem"), installed.first { it.name == "java" }.installedVersions.map { it.version })
                assertNull(installed.first { it.name == "gradle" }.defaultVersion)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun cleansOnlyVersionsVerifiedAsLocalOnly() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val unverified = repository.cleanLocalOnly("java", listOf("19.0.0-tem"))
                val verified = repository.cleanLocalOnly("java", listOf("17.0.1-tem"))

                assertFalse(unverified.success)
                assertEquals("Only versions confirmed as local-only can be cleaned.", unverified.message)
                assertTrue(verified.success)
                assertEquals(
                    listOf(SdkmanCommand.Uninstall("java", "17.0.1-tem")),
                    runner.commands.filterIsInstance<SdkmanCommand.Uninstall>(),
                )
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun estimatesExactCleanupAndMedianInstallDiskImpact() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val fileSystem = FileSystem.SYSTEM
                fileSystem.write(home / "candidates" / "java" / "17.0.1-tem" / "runtime.bin") {
                    write(ByteArray(1_024))
                }
                fileSystem.write(home / "candidates" / "java" / "21.0.5-tem" / "runtime.bin") {
                    write(ByteArray(3_072))
                }
                val repository = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner() }

                val cleanup =
                    repository.estimateDiskImpact(
                        SdkmanTransaction.CleanLocalOnly("java", listOf("17.0.1-tem", "21.0.5-tem")),
                    )
                val install =
                    repository.estimateDiskImpact(
                        SdkmanTransaction.Install("java", "25.0.1-tem"),
                    )

                assertEquals(DiskImpactKind.Reclaimable, cleanup.kind)
                assertEquals(4_096L, cleanup.bytes)
                assertEquals(EstimateConfidence.Exact, cleanup.confidence)
                assertEquals(DiskImpactKind.Required, install.kind)
                assertEquals(2_048L, install.bytes)
                assertEquals(EstimateConfidence.Estimated, install.confidence)
                assertTrue((install.availableBytes ?: 0) > 0)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun repositoryBoundaryBlocksProtectedCleanupAndUninstall() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val protected = ProtectedVersion("java", "17.0.1-tem")
                val store = InMemoryProtectedVersionStore(setOf(protected))
                val runner = RecordingRunner(home)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }, store) { runner }

                val uninstall = repository.uninstall("java", "17.0.1-tem")
                val cleanup = repository.cleanLocalOnly("java", listOf("17.0.1-tem"))

                assertFalse(uninstall.success)
                assertFalse(cleanup.success)
                assertTrue(uninstall.message.contains("Unpin"))
                assertTrue(cleanup.message.contains("Unpin"))
                assertFalse(runner.commands.any { it is SdkmanCommand.Uninstall })

                assertTrue(repository.setVersionProtected("java", "17.0.1-tem", false).success)
                assertTrue(repository.cleanLocalOnly("java", listOf("17.0.1-tem")).success)
                assertEquals(
                    listOf(SdkmanCommand.Uninstall("java", "17.0.1-tem")),
                    runner.commands.filterIsInstance<SdkmanCommand.Uninstall>(),
                )
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun repositoryBoundaryBlocksDefaultUninstall() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner()
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val outcome = repository.uninstall("java", "21.0.5-tem")

                assertFalse(outcome.success)
                assertTrue(outcome.message.contains("another default"))
                assertFalse(runner.commands.any { it is SdkmanCommand.Uninstall })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun protectedVersionsPersistAcrossStoreInstances() {
        val preferences = InMemoryPreferences()
        val protected =
            setOf(
                ProtectedVersion("java", "21.0.5-tem"),
                ProtectedVersion("gradle", "9.0.0"),
            )
        PreferencesProtectedVersionStore(preferences).save(protected)
        assertEquals(protected, PreferencesProtectedVersionStore(preferences).load())
    }

    @Test
    fun connectivityDiagnosticUsesTheReadOnlyRunnerBoundaryWithoutMutations() =
        runBlocking {
            val runner =
                object : SdkmanCommandRunner {
                    val commands = mutableListOf<SdkmanCommand>()

                    override suspend fun run(
                        command: SdkmanCommand,
                        timeout: kotlin.time.Duration,
                    ): SdkmanCommandResult {
                        commands += command
                        error("Connectivity diagnostics must not invoke a normal SDKMAN command.")
                    }

                    override suspend fun diagnoseConnectivity(timeout: kotlin.time.Duration): ConnectivityDiagnostic =
                        ConnectivityDiagnostic(
                            route = ConnectivityRouteKind.Proxy,
                            checkedAtEpochMillis = 321,
                            latencyMillis = 17,
                            outcome = ConnectivityOutcome.Online,
                        )
                }
            val repository =
                JvmSdkmanRepository(
                    fileSystem = FileSystem.SYSTEM,
                    commandRunnerFactory = { runner },
                )

            val status = repository.checkConnectivity()

            assertEquals(ConnectivityState.Online, status.state)
            assertEquals(ConnectivityRouteKind.Proxy, status.diagnostic?.route)
            assertEquals(17, status.diagnostic?.latencyMillis)
            assertTrue(runner.commands.isEmpty())
        }

    @Test
    fun connectivityCancellationPropagates() =
        runBlocking {
            val runner =
                object : SdkmanCommandRunner {
                    override suspend fun run(
                        command: SdkmanCommand,
                        timeout: kotlin.time.Duration,
                    ) = error("No normal command expected.")

                    override suspend fun diagnoseConnectivity(timeout: kotlin.time.Duration): ConnectivityDiagnostic =
                        throw CancellationException("cancel diagnostic")
                }
            val repository =
                JvmSdkmanRepository(
                    fileSystem = FileSystem.SYSTEM,
                    commandRunnerFactory = { runner },
                )

            assertFailsWith<CancellationException> {
                repository.checkConnectivity()
            }
            Unit
        }

    @Test
    fun reportsIntegrityBoundariesIndependentlyAndRejectsEscapingCurrentLinks() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val fileSystem = FileSystem.SYSTEM
                REQUIRED_TEST_SCRIPTS.forEach { relative ->
                    val path = home / relative
                    fileSystem.createDirectories(path.parent!!)
                    fileSystem.write(path) { writeUtf8("# test") }
                }
                fileSystem.createDirectories(home / "candidates" / "invalid;candidate" / "1.0")
                fileSystem.createDirectories(home / "candidates" / "java" / "invalid;version")
                fileSystem.createDirectories(home / "outside" / "21.0.5-tem")
                fileSystem.delete(home / "candidates" / "java" / "current")
                fileSystem.createSymlink(
                    home / "candidates" / "java" / "current",
                    home / "outside" / "21.0.5-tem",
                )
                val repository = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner() }

                val checks = repository.integrityChecks().associateBy { it.id }
                val installed = repository.installedCandidates()

                assertEquals(IntegrityStatus.Passed, checks[IntegrityCheckId.RequiredScripts]?.status)
                assertEquals(IntegrityStatus.Passed, checks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Warning, checks[IntegrityCheckId.CandidateEntries]?.status)
                assertEquals(IntegrityStatus.Warning, checks[IntegrityCheckId.VersionEntries]?.status)
                assertEquals(IntegrityStatus.Failed, checks[IntegrityCheckId.DefaultLinks]?.status)
                assertNull(installed.first { it.name == "java" }.defaultVersion)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun refusesCleanupWhenRemoteVersionsCannotBeVerified() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = FailingVersionsRunner()
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                assertFailsWith<IllegalStateException> { repository.mergedCandidate("java") }
                val cleanup = repository.cleanLocalOnly("java", listOf("17.0.1-tem"))

                assertFalse(cleanup.success)
                assertEquals("Unable to verify local-only versions. Try scanning again.", cleanup.message)
                assertFalse(runner.commands.any { it is SdkmanCommand.Uninstall })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun blocksCleanupWhenVersionOutputIsOnlyPartiallyParsed() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner =
                    object : SdkmanCommandRunner {
                        val commands = mutableListOf<SdkmanCommand>()

                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult {
                            commands += command
                            return SdkmanCommandResult(
                                exitCode = 0,
                                stdout = if (command is SdkmanCommand.ListVersions) PARTIAL_JAVA_VERSIONS_OUTPUT else "completed",
                                stderr = "",
                            )
                        }
                    }
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val merged = repository.mergedCandidate("java")
                val outcome = repository.cleanLocalOnly("java", listOf("17.0.1-tem"))

                assertTrue(merged?.localOnlyVersions.isNullOrEmpty())
                assertFalse(outcome.success)
                assertEquals("Cleanup is blocked because live SDKMAN version evidence is incomplete.", outcome.message)
                assertFalse(runner.commands.any { it is SdkmanCommand.Uninstall })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun doesNotTrustSuccessfulExitWithoutInstallPostcondition() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home, applyMutations = false)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val outcome = repository.install("java", "25.0.1-tem")

                assertFalse(outcome.success)
                assertEquals(CommandOutcomeStatus.Failed, outcome.status)
                assertTrue(outcome.message.contains("not installed"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun reportsAppliedWithWarningWhenFilesystemChangedDespiteNonzeroExit() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home, mutationExitCode = 7)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val outcome = repository.install("java", "25.0.1-tem")

                assertTrue(outcome.success)
                assertEquals(CommandOutcomeStatus.AppliedWithWarning, outcome.status)
                assertTrue(outcome.message.contains("code 7"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun verifiesDefaultAndUninstallPostconditions() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-test-").toString().toPath()
            try {
                createSdkmanHome(home)
                val runner = RecordingRunner(home)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val changedDefault = repository.setDefault("java", "17.0.1-tem")
                val removedPrevious = repository.uninstall("java", "21.0.5-tem")

                assertEquals(CommandOutcomeStatus.Applied, changedDefault.status)
                assertEquals(CommandOutcomeStatus.Applied, removedPrevious.status)
                assertFalse(FileSystem.SYSTEM.exists(home / "candidates" / "java" / "21.0.5-tem"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun timedOutMutationsAndMetadataRefreshReturnIndeterminate() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-timeout-").toString().toPath()
            try {
                createSdkmanHome(home)
                val partialRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult {
                            if (command is SdkmanCommand.Install && command.version == "25.0.1-tem") {
                                // Simulate partial directory creation before timeout.
                                FileSystem.SYSTEM.createDirectories(home / "candidates" / command.candidate / command.version)
                            }
                            return SdkmanCommandResult(
                                exitCode = 124,
                                stdout = "",
                                stderr = "timed out",
                                timedOut = true,
                            )
                        }
                    }
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { partialRunner }

                val partialInstall = repository.install("java", "25.0.1-tem")
                val absentInstall = repository.install("java", "26.0.1-tem")
                val refresh = repository.refreshCandidateMetadata()

                assertFalse(partialInstall.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, partialInstall.status)
                assertFalse(absentInstall.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, absentInstall.status)
                assertFalse(refresh.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, refresh.status)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun redactsSensitivePathsAndCredentialsInCatalogSelfUpdateAndToOutcome() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-redact-").toString().toPath()
            try {
                createSdkmanHome(home)
                val secretLeak =
                    "Error under /home/customer-private/secret/sdkman; home=$home/candidates/java; Authorization: Bearer super-secret-token"
                val leakingRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                SdkmanCommand.ListCandidates -> {
                                    SdkmanCommandResult(exitCode = 1, stdout = "", stderr = secretLeak)
                                }

                                SdkmanCommand.SelfUpdate -> {
                                    SdkmanCommandResult(exitCode = 1, stdout = "", stderr = secretLeak)
                                }

                                SdkmanCommand.UpdateCandidateMetadata -> {
                                    SdkmanCommandResult(exitCode = 1, stdout = "", stderr = secretLeak)
                                }

                                else -> {
                                    SdkmanCommandResult(exitCode = 0, stdout = "", stderr = "")
                                }
                            }
                    }
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { leakingRunner }
                repository.detect()

                val catalogFailure = assertFailsWith<IllegalStateException> { repository.catalog(refreshMetadata = false) }
                val selfUpdateResult = assertIs<SdkmanSelfUpdateStatus.Failed>(repository.selfUpdate())
                val metadataResult = repository.refreshCandidateMetadata()

                for (message in listOf(catalogFailure.message.orEmpty(), selfUpdateResult.message, metadataResult.message)) {
                    assertFalse("customer-private" in message, message)
                    assertFalse("super-secret-token" in message, message)
                    assertFalse(home.toString() in message, message)
                    assertTrue("<redacted-path>" in message, message)
                    assertTrue("<redacted-credentials>" in message, message)
                }
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun detectRejectsSymlinkedInitScript() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-init-link-").toString().toPath()
            try {
                createSdkmanHome(home)
                val outside = home / "outside-init.sh"
                FileSystem.SYSTEM.write(outside) { writeUtf8("# external script") }
                FileSystem.SYSTEM.delete(home / "bin" / "sdkman-init.sh")
                FileSystem.SYSTEM.createSymlink(home / "bin" / "sdkman-init.sh", outside)
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { RecordingRunner() }

                val status = repository.detect()

                assertFalse(status.isInstalled)
                assertTrue(status.reason.orEmpty().contains("Unsafe SDKMAN init script"))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun measureStorageDirectoryReportsUnreadableOnIoException() {
        val root = sdkmanTestDirectory("zephyr-storage-io-").toString().toPath()
        try {
            FileSystem.SYSTEM.write(root / "file.bin") { writeByte(1) }
            val failingRootFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? {
                        if (path == root) throw IOException("permission denied")
                        return super.metadataOrNull(path)
                    }
                }
            val failingChildFs =
                object : ForwardingFileSystem(FileSystem.SYSTEM) {
                    override fun metadataOrNull(path: Path): FileMetadata? {
                        if (path == root / "file.bin") throw IOException("permission denied")
                        return super.metadataOrNull(path)
                    }
                }

            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(failingRootFs, root),
            )
            assertEquals(
                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable),
                measureStorageDirectory(failingChildFs, root),
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun preferencesProtectedVersionStoreSkipsBlankLinesAndRejectsCorruptEntries() {
        val preferences = InMemoryPreferences()
        preferences.put(
            "protected-versions",
            "\n  \njava\t21.0.5-tem\ncorrupt-without-tab\ngradle\t8.14\textra\n../bad\t1.0\ngradle\t9.0.0\n",
        )
        assertEquals(
            setOf(
                ProtectedVersion("java", "21.0.5-tem"),
                ProtectedVersion("gradle", "9.0.0"),
            ),
            PreferencesProtectedVersionStore(preferences).load(),
        )
    }

    @Test
    fun preferencesProtectedVersionStoreRollsBackAndSuppressesRollbackFailureOnFlushError() {
        val preferences = InMemoryPreferences()
        val store = PreferencesProtectedVersionStore(preferences)
        val first = setOf(ProtectedVersion("java", "21.0.5-tem"))
        val second = setOf(ProtectedVersion("java", "21.0.5-tem"), ProtectedVersion("gradle", "9.0.0"))

        // Previously absent key must be removed on flush failure.
        preferences.failOnFlush = 1
        assertFailsWith<java.util.prefs.BackingStoreException> { store.save(first) }
        assertEquals(null, preferences.get("protected-versions", null))
        assertEquals(emptySet(), store.load())

        // Persist initial value, then fail next flush and verify prior value is restored.
        preferences.failOnFlush = 0
        store.save(first)
        assertEquals(first, store.load())

        preferences.failOnFlush = preferences.flushCalls + 1
        assertFailsWith<java.util.prefs.BackingStoreException> { store.save(second) }
        assertEquals(first, store.load())

        // When rollback flush also fails, primary failure retains it as suppressed and in-memory value is still restored.
        preferences.failOnFlush = 0
        preferences.failFlush = true
        val failure = assertFailsWith<java.util.prefs.BackingStoreException> { store.save(second) }
        assertEquals(1, failure.suppressed.size)
        assertEquals(first, store.load())
    }

    @Test
    fun setVersionProtectedHandlesLoadFailureAndRethrowsCancellation() =
        runBlocking {
            val failingLoadStore =
                object : ProtectedVersionStore {
                    override fun load(): Set<ProtectedVersion> = throw IllegalStateException("backing store unavailable")

                    override fun save(versions: Set<ProtectedVersion>) = Unit
                }
            val cancellingStore =
                object : ProtectedVersionStore {
                    override fun load(): Set<ProtectedVersion> = throw CancellationException("cancelled")

                    override fun save(versions: Set<ProtectedVersion>) = Unit
                }

            val failedOutcome =
                JvmSdkmanRepository(FileSystem.SYSTEM, protectedVersionStore = failingLoadStore) { RecordingRunner() }
                    .setVersionProtected("java", "21.0.5-tem", true)
            assertFalse(failedOutcome.success)

            assertFailsWith<CancellationException> {
                JvmSdkmanRepository(FileSystem.SYSTEM, protectedVersionStore = cancellingStore) { RecordingRunner() }
                    .setVersionProtected("java", "21.0.5-tem", true)
            }
            Unit
        }

    @Test
    fun batchInstallEstimateMemoizesPerCandidateSiblingScans() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-memo-").toString().toPath()
            try {
                createSdkmanHome(home)
                FileSystem.SYSTEM.write(home / "candidates" / "java" / "17.0.1-tem" / "runtime.bin") { write(ByteArray(1_024)) }
                FileSystem.SYSTEM.write(home / "candidates" / "java" / "21.0.5-tem" / "runtime.bin") { write(ByteArray(3_072)) }
                val versionListCalls = AtomicInteger(0)
                val countingFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir == home / "candidates" / "java" / "17.0.1-tem") {
                                versionListCalls.incrementAndGet()
                            }
                            return super.list(dir)
                        }
                    }
                val repository = JvmSdkmanRepository(countingFs, { home }) { RecordingRunner() }

                val estimate =
                    repository.estimateDiskImpact(
                        SdkmanTransaction.BatchInstall(
                            listOf(
                                InstallTarget("java", "25.0.1-tem"),
                                InstallTarget("java", "25.0.2-tem"),
                                InstallTarget("java", "25.0.3-tem"),
                            ),
                        ),
                    )

                assertEquals(DiskImpactKind.Required, estimate.kind)
                assertEquals(6_144L, estimate.bytes)
                assertEquals(1, versionListCalls.get())
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun incompleteOutputBlocksTrustedVersionReportAndCatalogCaching() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-incomplete-").toString().toPath()
            try {
                createSdkmanHome(home)
                val savedCatalogs = mutableListOf<List<CandidateCatalogItem>>()
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache? = null

                        override fun save(items: List<CandidateCatalogItem>) {
                            savedCatalogs += items
                        }
                    }
                val listCandidatesCalls = AtomicInteger(0)
                val runner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                SdkmanCommand.ListCandidates -> {
                                    listCandidatesCalls.incrementAndGet()
                                    SdkmanCommandResult(
                                        exitCode = 0,
                                        stdout = CATALOG_OUTPUT,
                                        stderr = "",
                                        outputIncomplete = true,
                                    )
                                }

                                is SdkmanCommand.ListVersions -> {
                                    SdkmanCommandResult(
                                        exitCode = 0,
                                        stdout = JAVA_VERSIONS_OUTPUT,
                                        stderr = "",
                                        outputIncomplete = true,
                                    )
                                }

                                else -> {
                                    SdkmanCommandResult(exitCode = 0, stdout = "", stderr = "")
                                }
                            }
                    }
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home },
                        candidateCacheStore = cacheStore,
                    ) { runner }

                val merged = repository.mergedCandidate("java")
                val cleanup = repository.cleanLocalOnly("java", listOf("17.0.1-tem"))
                assertEquals(RemoteEvidenceState.LivePartial, merged?.remoteEvidence)
                assertTrue(merged?.localOnlyVersions.isNullOrEmpty())
                assertFalse(cleanup.success)
                assertEquals("Cleanup is blocked because live SDKMAN version evidence is incomplete.", cleanup.message)

                assertFailsWith<IllegalStateException> { repository.catalog(refreshMetadata = false) }
                assertFailsWith<IllegalStateException> { repository.catalog(refreshMetadata = false) }
                assertEquals(2, listCandidatesCalls.get(), "Incomplete catalog output must not populate in-memory cache")
                assertTrue(savedCatalogs.isEmpty(), "Incomplete catalog output must not persist to cache store")
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun catalogRedactsCredentialUrlStraddlingPreviewBoundary() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-straddle-").toString().toPath()
            try {
                createSdkmanHome(home)
                val prefix = "x".repeat(285)
                val straddlingUrl = "https://proxy-user:straddling-secret-password@proxy.internal:8080/catalog"
                val runner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            SdkmanCommandResult(
                                exitCode = 0,
                                stdout = "$prefix $straddlingUrl",
                                stderr = "",
                            )
                    }
                val repository = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { runner }

                val failure = assertFailsWith<IllegalStateException> { repository.catalog(refreshMetadata = false) }
                val message = failure.message.orEmpty()

                assertFalse("proxy-user" in message, message)
                assertFalse("straddling-secret-password" in message, message)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun cliVersionReturnsNullOnNonZeroExitAndRedactsReturnedLine() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-cliversion-").toString().toPath()
            try {
                createSdkmanHome(home)
                val failingRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            SdkmanCommandResult(
                                exitCode = 1,
                                stdout = "SDKMAN! 5.18.2",
                                stderr = "command failed",
                            )
                    }
                val failingRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { failingRunner }
                assertNull(failingRepo.cliVersion())

                val leakingRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            SdkmanCommandResult(
                                exitCode = 0,
                                stdout = "SDKMAN! 5.18.2 https://alice:topsecret@proxy.internal:8080 $home/bin",
                                stderr = "",
                            )
                    }
                val leakingRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { leakingRunner }
                val version = requireNotNull(leakingRepo.cliVersion())
                assertFalse("topsecret" in version, version)
                assertFalse(home.toString() in version, version)
                assertTrue("<redacted-credentials>" in version, version)
                assertTrue("<redacted-path>" in version, version)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun catalogCacheHandlesMutationRacesHomeChangesAndFinallyInvalidation() =
        runBlocking {
            val home1 = sdkmanTestDirectory("zephyr-sdkman-cache-race-1-").toString().toPath()
            val home2 = sdkmanTestDirectory("zephyr-sdkman-cache-race-2-").toString().toPath()
            try {
                createSdkmanHome(home1)
                createSdkmanHome(home2)

                // 1. In-flight catalog() cannot publish pre-mutation results after install() completes.
                val firstCatalogStarted = CompletableDeferred<Unit>()
                val releaseFirstCatalog = CompletableDeferred<Unit>()
                val catalogCalls = AtomicInteger(0)
                val savedCatalogs = mutableListOf<List<CandidateCatalogItem>>()
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache? = null

                        override fun save(items: List<CandidateCatalogItem>) {
                            savedCatalogs += items
                        }
                    }
                val racingRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                SdkmanCommand.ListCandidates -> {
                                    val callNumber = catalogCalls.incrementAndGet()
                                    if (callNumber == 1) {
                                        firstCatalogStarted.complete(Unit)
                                        releaseFirstCatalog.await()
                                    }
                                    SdkmanCommandResult(exitCode = 0, stdout = CATALOG_OUTPUT, stderr = "")
                                }

                                is SdkmanCommand.Install -> {
                                    FileSystem.SYSTEM.createDirectories(home1 / "candidates" / command.candidate / command.version)
                                    SdkmanCommandResult(exitCode = 0, stdout = "Installed", stderr = "")
                                }

                                is SdkmanCommand.Uninstall -> {
                                    throw IllegalStateException("simulated uninstall crash")
                                }

                                else -> {
                                    SdkmanCommandResult(exitCode = 0, stdout = "", stderr = "")
                                }
                            }
                    }
                val activeHome = AtomicReference(home1)
                val home2CatalogCalls = AtomicInteger(0)
                val home2Runner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult {
                            if (command == SdkmanCommand.ListCandidates) home2CatalogCalls.incrementAndGet()
                            return SdkmanCommandResult(exitCode = 0, stdout = CATALOG_OUTPUT, stderr = "")
                        }
                    }
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = activeHome::get,
                        candidateCacheStore = cacheStore,
                    ) { home ->
                        if (home == FileSystem.SYSTEM.canonicalize(home1)) racingRunner else home2Runner
                    }

                val inFlightCatalog = async(Dispatchers.Default) { repository.catalog(refreshMetadata = false) }
                firstCatalogStarted.await()
                val installOutcome = repository.install("java", "25.0.1-tem")
                assertTrue(installOutcome.success)
                releaseFirstCatalog.complete(Unit)
                inFlightCatalog.await()

                assertTrue(savedCatalogs.isEmpty(), "Stale pre-mutation catalog must not be persisted")
                repository.catalog(refreshMetadata = false)
                assertEquals(2, catalogCalls.get(), "Next catalog() must miss cache after in-flight mutation race")
                assertEquals(1, savedCatalogs.size)

                // 2. Mutation exception still clears catalogCache in finally.
                assertFailsWith<IllegalStateException> { repository.uninstall("java", "17.0.1-tem") }
                repository.catalog(refreshMetadata = false)
                assertEquals(3, catalogCalls.get(), "Failed uninstall must invalidate catalogCache in finally")

                // 3. Home change in detect()/refreshEnvironment() invalidates catalogCache.
                activeHome.set(home2)
                assertTrue(repository.detect().isInstalled)
                repository.catalog(refreshMetadata = false)
                assertEquals(1, home2CatalogCalls.get(), "Home change must invalidate prior home's catalogCache")
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home1, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(home2, mustExist = false)
            }
        }

    @Test
    fun unreadableCandidatesDirectorySurfacesFailureInsteadOfEmptyOrPassing() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-unreadable-").toString().toPath()
            try {
                createSdkmanHome(home)
                val canonicalHome = FileSystem.SYSTEM.canonicalize(home)
                val unreadableRootFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir == canonicalHome / "candidates") throw IOException("permission denied")
                            return super.list(dir)
                        }
                    }
                val rootRepo = JvmSdkmanRepository(unreadableRootFs, { home }) { RecordingRunner() }

                assertFailsWith<IllegalStateException> { rootRepo.installedCandidates() }
                val rootChecks = rootRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, rootChecks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Failed, rootChecks[IntegrityCheckId.CandidateEntries]?.status)
                assertEquals(IntegrityStatus.Failed, rootChecks[IntegrityCheckId.VersionEntries]?.status)
                assertEquals(IntegrityStatus.Failed, rootChecks[IntegrityCheckId.DefaultLinks]?.status)

                val unreadableCandidateFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir == canonicalHome / "candidates" / "java") throw IOException("permission denied")
                            return super.list(dir)
                        }
                    }
                val candidateRepo = JvmSdkmanRepository(unreadableCandidateFs, { home }) { RecordingRunner() }

                assertFailsWith<IllegalStateException> { candidateRepo.installedCandidates() }
                val candidateChecks = candidateRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Passed, candidateChecks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Failed, candidateChecks[IntegrityCheckId.VersionEntries]?.status)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun integrityChecksRejectSymlinkedScriptParentsAndNonRegularScripts() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-script-integrity-").toString().toPath()
            val externalSrc = sdkmanTestDirectory("zephyr-sdkman-ext-src-").toString().toPath()
            try {
                createSdkmanHome(home)
                REQUIRED_TEST_SCRIPTS.forEach { relative ->
                    val name = relative.substringAfter('/')
                    FileSystem.SYSTEM.write(externalSrc / name) { writeUtf8("# test") }
                }
                FileSystem.SYSTEM.createSymlink(home / "src", externalSrc)

                val symlinkedSrcRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { RecordingRunner() }
                val symlinkedChecks = symlinkedSrcRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, symlinkedChecks[IntegrityCheckId.RequiredScripts]?.status)

                // Replace symlinked src with a real directory and simulate a non-regular special file for one script.
                FileSystem.SYSTEM.delete(home / "src")
                FileSystem.SYSTEM.createDirectories(home / "src")
                REQUIRED_TEST_SCRIPTS.forEach { relative ->
                    FileSystem.SYSTEM.write(home / relative) { writeUtf8("# test") }
                }
                val canonicalHome = FileSystem.SYSTEM.canonicalize(home)
                val specialFileFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == canonicalHome / "src" / "sdkman-main.sh") {
                                return FileMetadata(isRegularFile = false, isDirectory = false)
                            }
                            return super.metadataOrNull(path)
                        }
                    }
                val specialFileRepo = JvmSdkmanRepository(specialFileFs, { home }) { RecordingRunner() }
                val specialChecks = specialFileRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, specialChecks[IntegrityCheckId.RequiredScripts]?.status)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
                FileSystem.SYSTEM.deleteRecursively(externalSrc, mustExist = false)
            }
        }

    @Test
    fun resolveDefaultSdkmanHomeRejectsBlankOrNullUserHome() {
        assertFailsWith<IllegalArgumentException> { resolveDefaultSdkmanHome(sdkmanDir = null, userHome = null) }
        assertFailsWith<IllegalArgumentException> { resolveDefaultSdkmanHome(sdkmanDir = "  ", userHome = "   ") }
        assertFailsWith<IllegalArgumentException> { resolveDefaultSdkmanHome(sdkmanDir = "relative/.sdkman", userHome = null) }
        assertEquals(
            "/home/tester/.sdkman".toPath(),
            resolveDefaultSdkmanHome(sdkmanDir = null, userHome = "/home/tester"),
        )
        assertEquals(
            "/home/tester/.sdkman".toPath(),
            resolveDefaultSdkmanHome(sdkmanDir = "relative/.sdkman", userHome = "/home/tester"),
        )
        assertEquals(
            "/home/tester/.sdkman".toPath(),
            resolveDefaultSdkmanHome(sdkmanDir = "./.sdkman", userHome = "/home/tester"),
        )
        assertEquals(
            "/custom/sdkman".toPath(),
            resolveDefaultSdkmanHome(sdkmanDir = "/custom/sdkman", userHome = null),
        )
    }

    @Test
    fun integrityChecksFailClosedOnMissingCandidatesRootMetadataIoErrorsAndCombinedVersionDefects() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-integrity-failclosed-").toString().toPath()
            try {
                createSdkmanHome(home)
                val canonicalHome = FileSystem.SYSTEM.canonicalize(home)
                FileSystem.SYSTEM.createDirectories(home / "candidates" / "gradle" / "8.14")
                FileSystem.SYSTEM.createDirectories(home / "candidates" / "java" / "invalid;version")

                // 1. Metadata IOException on candidate entry fails CandidateEntries instead of warning.
                val failingCandidateMetaFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == canonicalHome / "candidates" / "gradle") throw IOException("candidate stat denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val candidateMetaChecks =
                    JvmSdkmanRepository(failingCandidateMetaFs, { home }) { RecordingRunner() }
                        .integrityChecks()
                        .associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, candidateMetaChecks[IntegrityCheckId.CandidateEntries]?.status)
                assertTrue(candidateMetaChecks[IntegrityCheckId.CandidateEntries]?.detail.orEmpty().contains("gradle"))

                // 2. Metadata IOException on version entry fails VersionEntries and keeps malformed version detail.
                val failingVersionMetaFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == canonicalHome / "candidates" / "gradle" / "8.14") throw IOException("version stat denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val versionMetaChecks =
                    JvmSdkmanRepository(failingVersionMetaFs, { home }) { RecordingRunner() }
                        .integrityChecks()
                        .associateBy { it.id }
                val versionMetaDetail = versionMetaChecks[IntegrityCheckId.VersionEntries]?.detail.orEmpty()
                assertEquals(IntegrityStatus.Failed, versionMetaChecks[IntegrityCheckId.VersionEntries]?.status)
                assertTrue("gradle/8.14" in versionMetaDetail, versionMetaDetail)
                assertTrue("java/invalid;version" in versionMetaDetail, versionMetaDetail)

                // 3. Unreadable candidate directory AND invalid version in another candidate both appear in VersionEntries.
                val failingCandidateListFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir == canonicalHome / "candidates" / "gradle") throw IOException("permission denied")
                            return super.list(dir)
                        }
                    }
                val combinedChecks =
                    JvmSdkmanRepository(failingCandidateListFs, { home }) { RecordingRunner() }
                        .integrityChecks()
                        .associateBy { it.id }
                val combinedDetail = combinedChecks[IntegrityCheckId.VersionEntries]?.detail.orEmpty()
                assertEquals(IntegrityStatus.Failed, combinedChecks[IntegrityCheckId.VersionEntries]?.status)
                assertTrue("gradle" in combinedDetail, combinedDetail)
                assertTrue("java/invalid;version" in combinedDetail, combinedDetail)

                // 4. Missing candidates directory fails CandidatesDirectory, CandidateEntries, VersionEntries, and DefaultLinks.
                FileSystem.SYSTEM.deleteRecursively(home / "candidates")
                val missingRootChecks =
                    JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { RecordingRunner() }
                        .integrityChecks()
                        .associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, missingRootChecks[IntegrityCheckId.CandidatesDirectory]?.status)
                assertEquals(IntegrityStatus.Failed, missingRootChecks[IntegrityCheckId.CandidateEntries]?.status)
                assertEquals(IntegrityStatus.Failed, missingRootChecks[IntegrityCheckId.VersionEntries]?.status)
                assertEquals(IntegrityStatus.Failed, missingRootChecks[IntegrityCheckId.DefaultLinks]?.status)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun inspectCurrentLinkRejectsMultiHopAndExternalRedirectSymlinkChains() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-current-chains-").toString().toPath()
            try {
                createSdkmanHome(home)
                val fileSystem = FileSystem.SYSTEM
                val javaDir = home / "candidates" / "java"
                val currentPath = javaDir / "current"
                val realVersion = javaDir / "21.0.5-tem"

                // 1. Multi-hop local symlink chain: current -> 21.0.5-alias -> 21.0.5-tem.
                val localAlias = javaDir / "21.0.5-alias"
                fileSystem.createSymlink(localAlias, realVersion)
                fileSystem.delete(currentPath)
                fileSystem.createSymlink(currentPath, localAlias)

                val multiHopRepo = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner(home) }
                assertNull(multiHopRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Failed,
                    multiHopRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    multiHopRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")),
                )

                // 2. External-redirect bounce-back chain: current -> outside/redirect -> candidates/java/21.0.5-tem.
                fileSystem.delete(localAlias)
                fileSystem.createDirectories(home / "outside")
                val externalRedirect = home / "outside" / "21.0.5-tem"
                fileSystem.createSymlink(externalRedirect, realVersion)
                fileSystem.delete(currentPath)
                fileSystem.createSymlink(currentPath, externalRedirect)

                val redirectRepo = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner(home) }
                assertNull(redirectRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Failed,
                    redirectRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    redirectRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")),
                )
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun inspectCurrentLinkRejectsParentTraversalSegmentsAndPreservesTrustedHomeAlias() =
        runBlocking {
            val root = sdkmanTestDirectory("zephyr-sdkman-current-dotdot-").toString().toPath()
            val home = root / "real-sdkman"
            val homeAlias = root / "sdkman-alias"
            try {
                createSdkmanHome(home)
                val fileSystem = FileSystem.SYSTEM
                val javaDir = home / "candidates" / "java"
                val currentPath = javaDir / "current"

                // 1. Escaping subdir/../<version> where subdir is a symlink outside candidateDir.
                fileSystem.createDirectories(root / "outside" / "nested")
                fileSystem.createDirectories(root / "outside" / "21.0.5-tem")
                fileSystem.createSymlink(javaDir / "subdir", root / "outside" / "nested")
                fileSystem.delete(currentPath)
                fileSystem.createSymlink(currentPath, "subdir/../21.0.5-tem".toPath())

                val escapingDotDotRepo = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner(home) }
                assertNull(escapingDotDotRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Failed,
                    escapingDotDotRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    escapingDotDotRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")),
                )

                // 2. Ordinary subdir/../<version> is also rejected before lexical normalization.
                fileSystem.delete(javaDir / "subdir")
                fileSystem.createDirectories(javaDir / "subdir")
                val localDotDotRepo = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner(home) }
                assertNull(localDotDotRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Failed,
                    localDotDotRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )

                // 3. Broken nonexistent/../<version> is rejected instead of normalizing to a valid sibling.
                fileSystem.delete(javaDir / "subdir")
                fileSystem.delete(currentPath)
                fileSystem.createSymlink(currentPath, "nonexistent/../21.0.5-tem".toPath())
                val nonexistentDotDotRepo = JvmSdkmanRepository(fileSystem, { home }) { RecordingRunner(home) }
                assertNull(nonexistentDotDotRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Failed,
                    nonexistentDotDotRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    nonexistentDotDotRepo.commandSatisfaction(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem"),
                    ),
                )

                // 4. Trusted home-alias absolute current symlink remains valid.
                fileSystem.createSymlink(homeAlias, home)
                fileSystem.delete(currentPath)
                fileSystem.createSymlink(currentPath, homeAlias / "candidates" / "java" / "21.0.5-tem")
                val aliasRepo = JvmSdkmanRepository(fileSystem, { homeAlias }) { RecordingRunner(home) }
                assertEquals("21.0.5-tem", aliasRepo.installedCandidates().first { it.name == "java" }.defaultVersion)
                assertEquals(
                    IntegrityStatus.Passed,
                    aliasRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertEquals(
                    CommandSatisfaction.Satisfied,
                    aliasRepo.commandSatisfaction(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")),
                )
            } finally {
                FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
            }
        }

    @Test
    fun preDispatchGuardFailuresReturnFailedWithoutDispatchingSdkman() =
        runBlocking {
            val root = sdkmanTestDirectory("zephyr-sdkman-predispatch-").toString().toPath()
            val home = root / "real-sdkman"
            val homeAlias = root / "sdkman-alias"
            try {
                createSdkmanHome(home)
                FileSystem.SYSTEM.createSymlink(homeAlias, home)

                // 1. Pre-dispatch protectedVersions() failure returns Failed with redacted detail in uninstall and cleanLocalOnly.
                val failingProtectedStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> =
                            throw IllegalStateException("prefs backing store unavailable at $homeAlias/prefs")

                        override fun save(versions: Set<ProtectedVersion>) = Unit
                    }
                val resolverCalls = AtomicInteger(0)
                val protectedRunner = RecordingRunner(home)
                val protectedRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = {
                            resolverCalls.incrementAndGet()
                            homeAlias
                        },
                        protectedVersionStore = failingProtectedStore,
                    ) { protectedRunner }

                val uninstallOutcome = protectedRepo.uninstall("java", "17.0.1-tem")
                val cleanOutcome = protectedRepo.cleanLocalOnly("java", listOf("17.0.1-tem"))
                assertFalse(uninstallOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, uninstallOutcome.status)
                assertFalse(homeAlias.toString() in uninstallOutcome.message, uninstallOutcome.message)
                assertTrue("<redacted-path>" in uninstallOutcome.message, uninstallOutcome.message)
                assertFalse(cleanOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, cleanOutcome.status)
                assertFalse(homeAlias.toString() in cleanOutcome.message, cleanOutcome.message)
                assertTrue("<redacted-path>" in cleanOutcome.message, cleanOutcome.message)
                assertTrue(protectedRunner.commands.isEmpty(), "Pre-dispatch protectedVersions failure must not invoke SDKMAN")
                assertEquals(1, resolverCalls.get(), "redactErrorOutput must reuse cached ResolvedSdkmanEnvironment homes")

                // 2. CancellationException from protectedVersions() still propagates.
                val cancellingProtectedStore =
                    object : ProtectedVersionStore {
                        override fun load(): Set<ProtectedVersion> = throw CancellationException("cancelled protected read")

                        override fun save(versions: Set<ProtectedVersion>) = Unit
                    }
                val cancellingRepo =
                    JvmSdkmanRepository(FileSystem.SYSTEM, { home }, cancellingProtectedStore) { RecordingRunner(home) }
                assertFailsWith<CancellationException> { cancellingRepo.uninstall("java", "17.0.1-tem") }
                assertFailsWith<CancellationException> { cancellingRepo.cleanLocalOnly("java", listOf("17.0.1-tem")) }

                // 3. Pre-dispatch installedVersionsFor() IllegalStateException returns Failed without invoking Uninstall.
                val canonicalHome = FileSystem.SYSTEM.canonicalize(home)
                val unreadableCandidateFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun list(dir: Path): List<Path> {
                            if (dir == canonicalHome / "candidates" / "java") {
                                throw IOException("permission denied reading $home/candidates/java")
                            }
                            return super.list(dir)
                        }
                    }
                val cleanRunner = RecordingRunner(home)
                val unreadableRepo = JvmSdkmanRepository(unreadableCandidateFs, { home }) { cleanRunner }
                val unreadableOutcome = unreadableRepo.cleanLocalOnly("java", listOf("17.0.1-tem"))
                assertFalse(unreadableOutcome.success)
                assertEquals(CommandOutcomeStatus.Failed, unreadableOutcome.status)
                assertFalse(home.toString() in unreadableOutcome.message, unreadableOutcome.message)
                assertFalse(cleanRunner.commands.any { it is SdkmanCommand.Uninstall })
            } finally {
                FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
            }
        }

    @Test
    fun cleanLocalOnlyPreservesSingleVersionOutcomeAndDistinguishesBatchFailureFromIndeterminate() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-clean-outcomes-").toString().toPath()
            try {
                createSdkmanHome(home)
                FileSystem.SYSTEM.createDirectories(home / "candidates" / "java" / "11.0.2-tem")

                val multiLocalOnlyOutput =
                    """
                    Available Java Versions for Linux 64bit
                    ================================================================================
                     Vendor        | Use | Version      | Dist    | Status     | Identifier
                    --------------------------------------------------------------------------------
                     Temurin       | >>> | 21.0.5       | tem     |            | 21.0.5-tem
                     Temurin       |     | 17.0.1       | tem     | local only | 17.0.1-tem
                     Temurin       |     | 11.0.2       | tem     | local only | 11.0.2-tem
                    ================================================================================
                    """.trimIndent()

                // 1. Single-version failure preserves concrete postcondition failure message.
                val stillPresentRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                is SdkmanCommand.ListVersions -> SdkmanCommandResult(0, multiLocalOnlyOutput, "")
                                is SdkmanCommand.Uninstall -> SdkmanCommandResult(0, "finished without deleting", "")
                                else -> SdkmanCommandResult(0, "", "")
                            }
                    }
                val singleStillPresent =
                    JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { stillPresentRunner }
                        .cleanLocalOnly("java", listOf("17.0.1-tem"))
                assertFalse(singleStillPresent.success)
                assertEquals(CommandOutcomeStatus.Failed, singleStillPresent.status)
                assertEquals("17.0.1-tem is still installed after cleanup.", singleStillPresent.message)

                // 2. Multi-version verified failure reports "Cleanup failed for ..." instead of "could not verify".
                val batchFailed =
                    JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { stillPresentRunner }
                        .cleanLocalOnly("java", listOf("17.0.1-tem", "11.0.2-tem"))
                assertFalse(batchFailed.success)
                assertEquals(CommandOutcomeStatus.Failed, batchFailed.status)
                assertEquals("Cleanup failed for 2 of 2 version(s).", batchFailed.message)

                // 3. Single-version timeout preserves concrete indeterminate timeout message,
                //    and multi-version batch with a timeout reports "Cleanup could not verify ...".
                val timeoutRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                is SdkmanCommand.ListVersions -> {
                                    SdkmanCommandResult(0, multiLocalOnlyOutput, "")
                                }

                                is SdkmanCommand.Uninstall -> {
                                    if (command.version == "17.0.1-tem") {
                                        SdkmanCommandResult(124, "", "timed out", timedOut = true)
                                    } else {
                                        SdkmanCommandResult(1, "", "failed")
                                    }
                                }

                                else -> {
                                    SdkmanCommandResult(0, "", "")
                                }
                            }
                    }
                val timeoutRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { timeoutRunner }
                val singleTimeout = timeoutRepo.cleanLocalOnly("java", listOf("17.0.1-tem"))
                assertFalse(singleTimeout.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, singleTimeout.status)
                assertTrue("timed out" in singleTimeout.message, singleTimeout.message)

                val batchIndeterminate = timeoutRepo.cleanLocalOnly("java", listOf("17.0.1-tem", "11.0.2-tem"))
                assertFalse(batchIndeterminate.success)
                assertEquals(CommandOutcomeStatus.Indeterminate, batchIndeterminate.status)
                assertEquals("Cleanup could not verify 2 of 2 version(s).", batchIndeterminate.message)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun ioExceptionsFailClosedAcrossDetectDiscoveryAndDefaultVerification() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-io-failclosed-").toString().toPath()
            try {
                createSdkmanHome(home)
                val canonicalHome = FileSystem.SYSTEM.canonicalize(home)
                val candidatesPath = canonicalHome / "candidates"
                val javaPath = candidatesPath / "java"
                val currentPath = javaPath / "current"
                val targetVersionPath = javaPath / "21.0.5-tem"

                // 1. detect() reports isInstalled=false instead of throwing raw IOException.
                val failingBinFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == canonicalHome / "bin") throw IOException("bin unreadable")
                            return super.metadataOrNull(path)
                        }
                    }
                val failingBinStatus = JvmSdkmanRepository(failingBinFs, { home }) { RecordingRunner() }.detect()
                assertFalse(failingBinStatus.isInstalled)

                // 2. safeRoot() IOException surfaces IllegalStateException(cause) in installedCandidates() and fails detect().
                val failingCandidatesMetaFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == candidatesPath) throw IOException("candidates stat denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val failingRootRepo = JvmSdkmanRepository(failingCandidatesMetaFs, { home }) { RecordingRunner() }
                assertFalse(failingRootRepo.detect().isInstalled)
                val rootDiscoveryFailure = assertFailsWith<IllegalStateException> { failingRootRepo.installedCandidates() }
                assertTrue(
                    generateSequence<Throwable>(rootDiscoveryFailure) { it.cause }.any { it is IOException },
                    "Expected IOException cause in chain: $rootDiscoveryFailure",
                )

                // 3. safeCandidate() IOException surfaces IllegalStateException(cause) in installedVersionsFor()/mergedCandidate().
                val failingCandidateMetaFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == javaPath) throw IOException("candidate stat denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val failingCandidateRepo = JvmSdkmanRepository(failingCandidateMetaFs, { home }) { RecordingRunner() }
                val candidateDiscoveryFailure = assertFailsWith<IllegalStateException> { failingCandidateRepo.mergedCandidate("java") }
                assertTrue(
                    generateSequence<Throwable>(candidateDiscoveryFailure) { it.cause }.any { it is IOException },
                    "Expected IOException cause in chain: $candidateDiscoveryFailure",
                )

                // 4. IOException on current metadata or canonicalize yields Indeterminate for defaultPostcondition, uninstall, cleanLocalOnly.
                val failingCurrentMetaFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun metadataOrNull(path: Path): FileMetadata? {
                            if (path == currentPath) throw IOException("current stat denied")
                            return super.metadataOrNull(path)
                        }
                    }
                val failingCurrentRunner = RecordingRunner(home)
                val failingCurrentRepo = JvmSdkmanRepository(failingCurrentMetaFs, { home }) { failingCurrentRunner }
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    failingCurrentRepo.commandSatisfaction(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem"),
                    ),
                )
                assertEquals(CommandOutcomeStatus.Indeterminate, failingCurrentRepo.uninstall("java", "17.0.1-tem").status)
                assertEquals(CommandOutcomeStatus.Indeterminate, failingCurrentRepo.cleanLocalOnly("java", listOf("17.0.1-tem")).status)
                assertEquals(CommandOutcomeStatus.Indeterminate, failingCurrentRepo.setDefault("java", "17.0.1-tem").status)
                assertTrue(failingCurrentRunner.commands.isEmpty(), "Unverifiable default must block mutations before invoking SDKMAN")

                val failingCanonicalizeFs =
                    object : ForwardingFileSystem(FileSystem.SYSTEM) {
                        override fun canonicalize(path: Path): Path {
                            if (path == targetVersionPath) throw IOException("canonicalize I/O error")
                            return super.canonicalize(path)
                        }
                    }
                val failingCanonicalizeRepo = JvmSdkmanRepository(failingCanonicalizeFs, { home }) { RecordingRunner(home) }
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    failingCanonicalizeRepo.commandSatisfaction(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem"),
                    ),
                )
                assertEquals(CommandOutcomeStatus.Indeterminate, failingCanonicalizeRepo.uninstall("java", "17.0.1-tem").status)
                assertEquals(
                    CommandOutcomeStatus.Indeterminate,
                    failingCanonicalizeRepo.cleanLocalOnly("java", listOf("17.0.1-tem")).status,
                )

                // 5. Non-symlink regular directory at `current` yields Indeterminate and fails DefaultLinks integrity.
                FileSystem.SYSTEM.delete(currentPath)
                FileSystem.SYSTEM.createDirectories(currentPath)
                val nonSymlinkRunner = RecordingRunner(home)
                val nonSymlinkRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { nonSymlinkRunner }
                assertEquals(
                    CommandSatisfaction.Indeterminate,
                    nonSymlinkRepo.commandSatisfaction(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem"),
                    ),
                )
                assertEquals(CommandOutcomeStatus.Indeterminate, nonSymlinkRepo.uninstall("java", "17.0.1-tem").status)
                assertEquals(CommandOutcomeStatus.Indeterminate, nonSymlinkRepo.cleanLocalOnly("java", listOf("17.0.1-tem")).status)
                assertEquals(
                    IntegrityStatus.Failed,
                    nonSymlinkRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
                assertTrue(nonSymlinkRunner.commands.isEmpty())

                // 6. Broken symlink (missing target) is Unsatisfied (not Indeterminate) and fails DefaultLinks integrity.
                FileSystem.SYSTEM.deleteRecursively(currentPath)
                FileSystem.SYSTEM.createSymlink(currentPath, javaPath / "99.0.0-missing")
                val brokenLinkRepo = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { RecordingRunner(home) }
                assertEquals(
                    CommandSatisfaction.Unsatisfied,
                    brokenLinkRepo.commandSatisfaction(
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem"),
                    ),
                )
                assertEquals(
                    IntegrityStatus.Failed,
                    brokenLinkRepo.integrityChecks().associateBy { it.id }[IntegrityCheckId.DefaultLinks]?.status,
                )
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun selfUpdateFailsOnIncompleteOrTruncatedOutput() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-selfupdate-incomplete-").toString().toPath()
            try {
                createSdkmanHome(home)
                val incompleteRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            SdkmanCommandResult(
                                exitCode = 0,
                                stdout = "Updating SDKMAN...",
                                stderr = "",
                                outputIncomplete = true,
                            )
                    }
                val truncatedMarkerRunner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            SdkmanCommandResult(
                                exitCode = 0,
                                stdout = "Updating SDKMAN...",
                                stderr = "Command output was truncated.",
                                outputIncomplete = false,
                            )
                    }

                val incompleteStatus = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { incompleteRunner }.selfUpdate()
                val truncatedStatus = JvmSdkmanRepository(FileSystem.SYSTEM, { home }) { truncatedMarkerRunner }.selfUpdate()

                assertIs<SdkmanSelfUpdateStatus.Failed>(incompleteStatus)
                assertTrue(incompleteStatus.message.contains("incomplete", ignoreCase = true))
                assertIs<SdkmanSelfUpdateStatus.Failed>(truncatedStatus)
                assertTrue(truncatedStatus.message.contains("incomplete", ignoreCase = true))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    @Test
    fun concurrentCatalogDiskCacheSavesSerializeAndPreventStaleOverwrite() =
        runBlocking {
            val home = sdkmanTestDirectory("zephyr-sdkman-disk-cache-order-").toString().toPath()
            try {
                createSdkmanHome(home)
                val firstSaveEntered = CompletableDeferred<Unit>()
                val secondListReturned = CompletableDeferred<Unit>()
                val releaseFirstSave = CompletableDeferred<Unit>()
                val activeWriters = AtomicInteger(0)
                val maxConcurrentWriters = AtomicInteger(0)
                val persistedSnapshots = mutableListOf<List<String>>()
                val latestPersisted = AtomicReference<List<String>>(emptyList())
                val cacheStore =
                    object : CandidateMetadataCacheStore {
                        override fun load(): CandidateMetadataCache? = null

                        override fun save(items: List<CandidateCatalogItem>) {
                            val active = activeWriters.incrementAndGet()
                            maxConcurrentWriters.accumulateAndGet(active, ::maxOf)
                            try {
                                val names = items.map(CandidateCatalogItem::name)
                                if (names == listOf("ant")) {
                                    firstSaveEntered.complete(Unit)
                                    runBlocking { releaseFirstSave.await() }
                                }
                                synchronized(persistedSnapshots) {
                                    persistedSnapshots += names
                                }
                                latestPersisted.set(names)
                            } finally {
                                activeWriters.decrementAndGet()
                            }
                        }
                    }

                val catalogCalls = AtomicInteger(0)
                val runner =
                    object : SdkmanCommandRunner {
                        override suspend fun run(
                            command: SdkmanCommand,
                            timeout: kotlin.time.Duration,
                        ): SdkmanCommandResult =
                            when (command) {
                                SdkmanCommand.ListCandidates -> {
                                    val call = catalogCalls.incrementAndGet()
                                    val stdout = if (call == 1) CATALOG_OUTPUT else SECOND_CATALOG_OUTPUT
                                    if (call == 2) secondListReturned.complete(Unit)
                                    SdkmanCommandResult(exitCode = 0, stdout = stdout, stderr = "")
                                }

                                SdkmanCommand.UpdateCandidateMetadata -> {
                                    SdkmanCommandResult(exitCode = 0, stdout = "Updated", stderr = "")
                                }

                                else -> {
                                    SdkmanCommandResult(exitCode = 0, stdout = "", stderr = "")
                                }
                            }
                    }

                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home },
                        candidateCacheStore = cacheStore,
                    ) { runner }

                val olderCatalog = async(Dispatchers.Default) { repository.catalog(refreshMetadata = false) }
                firstSaveEntered.await()
                val newerCatalog = async(Dispatchers.Default) { repository.catalog(refreshMetadata = true) }
                secondListReturned.await()
                releaseFirstSave.complete(Unit)
                olderCatalog.await()
                newerCatalog.await()

                assertEquals(1, maxConcurrentWriters.get(), "Disk cache writes must be strictly serialized")
                assertEquals(listOf("gradle"), latestPersisted.get(), "Newer catalog snapshot must win on disk")
                assertEquals(listOf(listOf("ant"), listOf("gradle")), persistedSnapshots)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(home, mustExist = false)
            }
        }

    private fun createSdkmanHome(home: Path) {
        val fileSystem = FileSystem.SYSTEM
        fileSystem.createDirectories(home / "bin")
        fileSystem.createDirectories(home / "candidates" / "java" / "17.0.1-tem")
        fileSystem.createDirectories(home / "candidates" / "java" / "21.0.5-tem")
        fileSystem.write(home / "bin" / "sdkman-init.sh") { writeUtf8("# test SDKMAN init") }
        fileSystem.createSymlink(home / "candidates" / "java" / "current", home / "candidates" / "java" / "21.0.5-tem")
    }

    private class RecordingRunner(
        private val home: Path? = null,
        private val mutationExitCode: Int = 0,
        private val applyMutations: Boolean = true,
    ) : SdkmanCommandRunner {
        val commands = mutableListOf<SdkmanCommand>()

        override suspend fun run(
            command: SdkmanCommand,
            timeout: kotlin.time.Duration,
        ): SdkmanCommandResult {
            commands += command
            if (applyMutations && home != null) {
                when (command) {
                    is SdkmanCommand.Install -> {
                        FileSystem.SYSTEM.createDirectories(home / "candidates" / command.candidate / command.version)
                    }

                    is SdkmanCommand.Uninstall -> {
                        FileSystem.SYSTEM.deleteRecursively(
                            home / "candidates" / command.candidate / command.version,
                            mustExist = false,
                        )
                    }

                    is SdkmanCommand.SetDefault -> {
                        val current = home / "candidates" / command.candidate / "current"
                        FileSystem.SYSTEM.delete(current, mustExist = false)
                        FileSystem.SYSTEM.createSymlink(
                            current,
                            home / "candidates" / command.candidate / command.version,
                        )
                    }

                    else -> {}
                }
            }
            val isMutation =
                command is SdkmanCommand.Install ||
                    command is SdkmanCommand.Uninstall ||
                    command is SdkmanCommand.SetDefault
            return SdkmanCommandResult(
                exitCode = if (isMutation) mutationExitCode else 0,
                stdout =
                    when (command) {
                        SdkmanCommand.ListCandidates -> CATALOG_OUTPUT
                        is SdkmanCommand.ListVersions -> JAVA_VERSIONS_OUTPUT
                        else -> "Command completed"
                    },
                stderr = "",
            )
        }
    }

    private class FailingVersionsRunner : SdkmanCommandRunner {
        val commands = mutableListOf<SdkmanCommand>()

        override suspend fun run(
            command: SdkmanCommand,
            timeout: kotlin.time.Duration,
        ): SdkmanCommandResult {
            commands += command
            return if (command is SdkmanCommand.ListVersions) {
                SdkmanCommandResult(exitCode = 1, stdout = "", stderr = "network unavailable")
            } else {
                SdkmanCommandResult(exitCode = 0, stdout = "Command completed", stderr = "")
            }
        }
    }

    private companion object {
        val REQUIRED_TEST_SCRIPTS =
            listOf(
                "src/sdkman-main.sh",
                "src/sdkman-list.sh",
                "src/sdkman-install.sh",
                "src/sdkman-uninstall.sh",
                "src/sdkman-default.sh",
                "src/sdkman-update.sh",
                "src/sdkman-selfupdate.sh",
            )

        const val CATALOG_OUTPUT = """
            ================================================================================
            Available Candidates
            ================================================================================
            Ant (1.10.17)                                            https://ant.apache.org/

            Apache Ant is a Java library and command-line tool.

                                                                   ${'$'} sdk install ant
        """

        const val SECOND_CATALOG_OUTPUT = """
            ================================================================================
            Available Candidates
            ================================================================================
            Gradle (9.0.0)                                           https://gradle.org/

            Gradle is a build tool.

                                                                   ${'$'} sdk install gradle
        """

        const val JAVA_VERSIONS_OUTPUT = """
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       | >>> | 21.0.5       | tem     |            | 21.0.5-tem
             Temurin       |     | 17.0.1       | tem     | local only | 17.0.1-tem
            ================================================================================
        """

        const val PARTIAL_JAVA_VERSIONS_OUTPUT = """
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 17.0.1       | tem     | local only | 17.0.1-tem
             changed upstream row | unknown-2027!
            ================================================================================
        """
    }
}
