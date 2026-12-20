package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.logging.createLogRedactor
import com.worxbend.zephyr.logging.currentLogRedactor
import com.worxbend.zephyr.logging.emitLog
import com.worxbend.zephyr.logging.invalidateLogRedactor
import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JvmExportRedactionTest {
    @Test
    fun sensitivePathsIncludePersistedCustomSdkmanHomeOutsideUserHome() {
        assertEquals(
            listOf("/home/alex", "/opt/environment-sdkman", "/srv/custom-sdkman"),
            defaultSensitiveExportPaths(
                userHome = "/home/alex",
                environmentSdkmanHome = "/opt/environment-sdkman",
                configuredSdkmanHome = "/srv/custom-sdkman",
            ),
        )
    }

    @Test
    fun duplicateAndBlankSensitivePathsAreRemoved() {
        assertEquals(
            listOf("/home/alex"),
            defaultSensitiveExportPaths("/home/alex", "", "/home/alex"),
        )
    }

    @Test
    fun loggerRedactsMessagesAndThrowableChainsBeforeEmitting() {
        val buffer = ByteArrayOutputStream()
        val stream = PrintStream(buffer, true, StandardCharsets.UTF_8)
        val redactor = SensitiveTextRedactor(listOf("/home/alice"))
        val failure =
            IllegalStateException(
                "Failed via http://alice:top-secret@proxy.example.com:8080 at /home/alice/.sdkman",
                RuntimeException("Authorization: Bearer secret-bearer-token"),
            )

        emitLog("ERROR", "Request to /home/alice/project with Proxy-Authorization: Basic dXNlcjpwYXNz", failure, stream, redactor)

        val logged = buffer.toString(StandardCharsets.UTF_8)
        assertFalse(logged.contains("top-secret"), logged)
        assertFalse(logged.contains("secret-bearer-token"), logged)
        assertFalse(logged.contains("dXNlcjpwYXNz"), logged)
        assertFalse(logged.contains("/home/alice"), logged)
        assertTrue(logged.contains("<redacted-credentials>"), logged)
        assertTrue(logged.contains("<redacted-path>"), logged)
    }

    @Test
    fun cachedLogRedactorReusesRegisteredProviderUntilInvalidated() {
        val invocations = AtomicInteger(0)
        val currentPath = arrayOf("registered-first-home")
        registerLogSensitivePathsProvider {
            invocations.incrementAndGet()
            listOf(currentPath[0])
        }
        try {
            val first = currentLogRedactor()
            val second = currentLogRedactor()
            assertSame(first, second)
            assertEquals(1, invocations.get())
            assertEquals("path <redacted-path>", first.redact("path registered-first-home/bin"))

            currentPath[0] = "registered-second-home"
            invalidateLogRedactor()
            val refreshed = currentLogRedactor()
            assertNotSame(first, refreshed)
            assertEquals(2, invocations.get())
            assertEquals("path <redacted-path>", refreshed.redact("path registered-second-home/bin"))
        } finally {
            registerLogSensitivePathsProvider(null)
        }
    }

    @Test
    fun customLogRedactorNeverIgnoresProviderOrPoisonsGlobalCache() {
        val registeredInvocations = AtomicInteger(0)
        registerLogSensitivePathsProvider {
            registeredInvocations.incrementAndGet()
            listOf("global-registered-home")
        }
        try {
            val customBeforeGlobal = createLogRedactor { listOf("custom-one-home") }
            assertEquals("path <redacted-path>", customBeforeGlobal.redact("path custom-one-home/bin"))
            assertEquals("path global-registered-home/bin", customBeforeGlobal.redact("path global-registered-home/bin"))
            assertEquals(0, registeredInvocations.get(), "Custom redactor must not populate or touch the global cache")

            val globalFirst = currentLogRedactor()
            assertEquals(1, registeredInvocations.get())
            assertEquals("path <redacted-path>", globalFirst.redact("path global-registered-home/bin"))
            assertEquals("path custom-one-home/bin", globalFirst.redact("path custom-one-home/bin"))

            val customAfterGlobal = createLogRedactor { listOf("custom-two-home") }
            assertEquals("path <redacted-path>", customAfterGlobal.redact("path custom-two-home/bin"))
            assertEquals("path custom-one-home/bin", customAfterGlobal.redact("path custom-one-home/bin"))
            assertSame(globalFirst, currentLogRedactor())
            assertEquals(1, registeredInvocations.get())

            configureSensitiveLogPaths(SdkmanHomePathResolver { Path.of("composed-sdkman-home") })
            val configured = currentLogRedactor()
            assertEquals("path <redacted-path>", configured.redact("path composed-sdkman-home/candidates"))
        } finally {
            registerLogSensitivePathsProvider(null)
        }
    }

    @Test
    fun createNewUtf8ExportFileSetsOwnerOnlyPosixPermissions() {
        val directory = operationTestDirectory("zephyr-export-perms-")
        try {
            val target = directory.resolve("secret-export.txt")
            createNewUtf8ExportFile(target, "redacted payload")

            assertEquals("redacted payload", Files.readString(target, StandardCharsets.UTF_8))
            if (Files.getFileStore(target).supportsFileAttributeView("posix")) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(target),
                )
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun writeNewExportChannelOrDeleteClosesChannelDeletesPartialFileAndSuppressesCleanupFailure() {
        val directory = operationTestDirectory("zephyr-export-cleanup-")
        try {
            val target = directory.resolve("partial-export.txt")
            Files.writeString(target, "partial")
            var closed = false
            val failingChannel =
                object : WritableByteChannel {
                    override fun write(src: ByteBuffer): Int = throw IOException("simulated write failure")

                    override fun isOpen(): Boolean = !closed

                    override fun close() {
                        closed = true
                    }
                }
            val writeFailure =
                assertFailsWith<IOException> {
                    writeNewExportChannelOrDelete(target, failingChannel, "payload".toByteArray(StandardCharsets.UTF_8))
                }
            assertEquals("simulated write failure", writeFailure.message)
            assertTrue(closed, "Export channel must close before deleting destination")
            assertFalse(Files.exists(target), "Partially written export file must be removed")

            val secondTarget = directory.resolve("partial-suppressed.txt")
            val secondChannel =
                object : WritableByteChannel {
                    override fun write(src: ByteBuffer): Int = throw IOException("primary export failure")

                    override fun isOpen(): Boolean = true

                    override fun close() = Unit
                }
            val suppressedFailure =
                assertFailsWith<IOException> {
                    writeNewExportChannelOrDelete(
                        destination = secondTarget,
                        channel = secondChannel,
                        bytes = "payload".toByteArray(StandardCharsets.UTF_8),
                        delete = { throw IOException("delete failed") },
                    )
                }
            assertEquals("primary export failure", suppressedFailure.message)
            assertEquals(listOf("delete failed"), suppressedFailure.suppressed.map { it.message })
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun capabilityInterfacesCreateSdkmanRepositoryWithoutConcreteInternalTypes() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-capability-repo-")
            try {
                Files.createDirectories(directory.resolve("bin"))
                Files.writeString(directory.resolve("bin/sdkman-init.sh"), "# fixture")
                Files.createDirectories(directory.resolve("candidates"))

                val directRepo =
                    createSdkmanRepository(
                        proxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
                        sdkmanHomePathResolver = SdkmanHomePathResolver { directory },
                    )
                assertTrue(directRepo.detect().isInstalled)

                val capableProxy: ProxyConfigurationService =
                    object : ProxyConfigurationService, ProxyEnvironmentProvider {
                        override suspend fun load(): ProxyConfiguration = ProxyConfiguration()

                        override suspend fun save(
                            configuration: ProxyConfiguration,
                            newPassword: String?,
                        ): ProxySaveResult = ProxySaveResult(true, "ok")

                        override suspend fun clearPassword(): ProxySaveResult = ProxySaveResult(true, "ok")

                        override fun environment(): Map<String, String> = emptyMap()
                    }
                val capableHome: SdkmanHomeConfigurationService =
                    object : SdkmanHomeConfigurationService, SdkmanHomePathResolver {
                        override suspend fun configuredPath(): String = directory.toString()

                        override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? = null

                        override suspend fun clear(): SdkmanHomeSelectionResult = SdkmanHomeSelectionResult(true, message = "ok")

                        override fun resolveHome(): Path = directory
                    }
                val compatRepo = createSdkmanRepository(capableProxy, capableHome)
                assertTrue(compatRepo.detect().isInstalled)

                val nonCapableProxy =
                    object : ProxyConfigurationService {
                        override suspend fun load(): ProxyConfiguration = ProxyConfiguration()

                        override suspend fun save(
                            configuration: ProxyConfiguration,
                            newPassword: String?,
                        ): ProxySaveResult = ProxySaveResult(true, "ok")

                        override suspend fun clearPassword(): ProxySaveResult = ProxySaveResult(true, "ok")
                    }
                val nonCapableHome =
                    object : SdkmanHomeConfigurationService {
                        override suspend fun configuredPath(): String? = null

                        override suspend fun chooseAndSave(): SdkmanHomeSelectionResult? = null

                        override suspend fun clear(): SdkmanHomeSelectionResult = SdkmanHomeSelectionResult(true, message = "ok")
                    }
                assertFailsWith<IllegalArgumentException> { createSdkmanRepository(nonCapableProxy, capableHome) }
                assertFailsWith<IllegalArgumentException> { createSdkmanRepository(capableProxy, nonCapableHome) }

                // Verify optional SdkmanHomePathResolver factory overloads construct without ambient services.
                val resolver = SdkmanHomePathResolver { directory }
                createOperationJournalExporter(resolver)
                createDiagnosticsExporter(resolver)
                createOperationStore(resolver)
                createActivityStore(resolver)
                Unit
            } finally {
                directory.toFile().deleteRecursively()
            }
        }

    @Test
    fun repositoryFactoryNormalizesPinnedHomeAndRedactsInjectedResolverCustomPathInExportsAndStores() =
        runBlocking {
            val directory = operationTestDirectory("zephyr-factory-norm-redaction-")
            try {
                val sdkmanHome = Files.createDirectories(directory.resolve("sdkman"))
                Files.createDirectories(sdkmanHome.resolve("bin"))
                Files.writeString(sdkmanHome.resolve("bin/sdkman-init.sh"), "# fixture")
                Files.createDirectories(sdkmanHome.resolve("candidates"))

                val unnormalizedHome = directory.resolve("nested").resolve("..").resolve("sdkman")
                val repo =
                    createSdkmanRepository(
                        proxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
                        sdkmanHomePathResolver = SdkmanHomePathResolver { unnormalizedHome },
                    )
                val status = repo.detect()
                assertTrue(status.isInstalled)
                assertEquals(sdkmanHome.toAbsolutePath().normalize().toString(), status.home)

                // Use a non-slash-prefixed custom home token so redaction proves the injected resolver's path is wired.
                val customHomeToken = "custom-resolver-sdkman-home"
                val customResolver = SdkmanHomePathResolver { Path.of(customHomeToken) }
                val messageWithCustomPath = "Failure in $customHomeToken/candidates/java/21-tem"
                assertEquals(messageWithCustomPath, SensitiveTextRedactor(emptyList()).redact(messageWithCustomPath))

                // Public 1-arg factory overloads construct cleanly with the injected resolver.
                createOperationJournalExporter(customResolver)
                createDiagnosticsExporter(customResolver)
                createOperationStore(customResolver)
                createActivityStore(customResolver)

                val exportDir = Files.createDirectory(directory.resolve("exports"))
                val journalEntry =
                    OperationJournalEntry(
                        id = 1L,
                        transaction = SdkmanTransaction.Install("java", "21-tem"),
                        startedAtEpochMillis = 1_000L,
                        completedAtEpochMillis = 2_000L,
                        status = OperationStatus.Failed,
                        outcome = messageWithCustomPath,
                    )

                val journalExporter = createOperationJournalExporter(customResolver, outputDirectory = { exportDir })
                val journalExport = journalExporter.export(listOf(journalEntry))
                val journalCsv = Files.readString(Path.of(journalExport.path), StandardCharsets.UTF_8)
                assertFalse(journalCsv.contains(customHomeToken), journalCsv)
                assertTrue(journalCsv.contains("<redacted-path>"), journalCsv)

                val diagnosticsExporter = createDiagnosticsExporter(customResolver, outputDirectory = { exportDir })
                val snapshot =
                    DiagnosticsSnapshot(
                        generatedAtEpochMillis = 2_000L,
                        sdkmanStatus = SdkmanStatus(isInstalled = true, home = null, cliVersion = "5.20.0"),
                        connectivityStatus = ConnectivityStatus(ConnectivityState.Unknown),
                        installedCandidates = 1,
                        installedVersions = 1,
                        localOnlyVersions = 0,
                        protectedVersions = 0,
                        integrityChecks =
                            listOf(
                                IntegrityCheck(
                                    id = IntegrityCheckId.CandidatesDirectory,
                                    title = "Home check",
                                    status = IntegrityStatus.Warning,
                                    detail = messageWithCustomPath,
                                ),
                            ),
                        journal = listOf(journalEntry),
                    )
                val diagnosticsExport = diagnosticsExporter.export(snapshot)
                val diagnosticsText = Files.readString(Path.of(diagnosticsExport.path), StandardCharsets.UTF_8)
                assertFalse(diagnosticsText.contains(customHomeToken), diagnosticsText)
                assertTrue(diagnosticsText.contains("<redacted-path>"), diagnosticsText)

                val operationLedgerPath = directory.resolve("ops.ledger")
                val operationStore = createOperationStore(customResolver, destination = operationLedgerPath)
                operationStore.save(listOf(journalEntry))
                val persistedOps = Files.readString(operationLedgerPath, StandardCharsets.UTF_8)
                assertFalse(persistedOps.contains(customHomeToken), persistedOps)
                assertTrue(
                    operationStore
                        .load()
                        .single()
                        .outcome
                        .orEmpty()
                        .contains("<redacted-path>"),
                )

                val activityLedgerPath = directory.resolve("activity.ledger")
                val activityStore = createActivityStore(customResolver, destination = activityLedgerPath)
                activityStore.save(
                    listOf(
                        ActivityEvent(
                            id = 1L,
                            timestampEpochMillis = 1_000L,
                            severity = ActivitySeverity.Error,
                            message = messageWithCustomPath,
                        ),
                    ),
                )
                val persistedActivity = Files.readString(activityLedgerPath, StandardCharsets.UTF_8)
                assertFalse(persistedActivity.contains(customHomeToken), persistedActivity)
                assertTrue(
                    activityStore
                        .load()
                        .single()
                        .message
                        .contains("<redacted-path>"),
                )
            } finally {
                directory.toFile().deleteRecursively()
            }
        }
}
