package com.worxbend.zephyr.sdkman

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SdkmanCoreEndToEndContractTest {
    @Test
    fun fullStandaloneLifecycleOverLoopbackHttpMatchesSdkmanContractsWithoutShellScripts() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-e2e-standalone-")
            val sdkmanHome = root.resolve("sdkman-home")
            Files.createDirectories(sdkmanHome.resolve("candidates"))

            val javaArchive =
                createTarGzArchive(
                    listOf(
                        TarTestEntry("jdk-25.0.5.1+2/bin/java", "#!/bin/sh\necho 25\n".toByteArray()),
                        TarTestEntry("jdk-25.0.5.1+2/release", "IMPLEMENTOR=\"Eclipse Adoptium\"\n".toByteArray()),
                    ),
                )
            val kotlinArchive =
                createZipArchive(
                    mapOf(
                        "kotlin-2.5.0/bin/kotlinc" to "#!/bin/sh\necho 2.5.0\n".toByteArray(),
                        "kotlin-2.5.0/lib/stdlib.jar" to "bytes".toByteArray(),
                    ),
                )
            val javaSha256 = sha256Hex(javaArchive)
            val kotlinSha256 = sha256Hex(kotlinArchive)

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val executor = Executors.newCachedThreadPool()
            server.executor = executor
            server.createContext("/") { exchange ->
                when (exchange.requestURI.rawPath) {
                    "/2/healthcheck" -> {
                        respondText(exchange, 200, "000000000000000000000000")
                    }

                    "/2/candidates/all" -> {
                        respondText(exchange, 200, "java,kotlin,gradle")
                    }

                    "/2/candidates/list" -> {
                        respondText(exchange, 200, StubSdkmanApiClient.SAMPLE_CATALOG_TEXT)
                    }

                    "/2/candidates/java/linuxx64/versions/all" -> {
                        respondText(exchange, 200, "25.0.5.1+2-tem,21.0.5-tem")
                    }

                    "/2/candidates/kotlin/linuxx64/versions/all" -> {
                        respondText(exchange, 200, "2.5.0,2.4.21")
                    }

                    "/2/candidates/validate/java/25.0.5.1%2B2-tem/linuxx64" -> {
                        respondText(exchange, 200, "valid")
                    }

                    "/2/candidates/validate/kotlin/2.5.0/linuxx64" -> {
                        respondText(exchange, 200, "valid")
                    }

                    "/2/broker/download/java/25.0.5.1%2B2-tem/linuxx64" -> {
                        exchange.responseHeaders.add("Location", "/artifacts/temurin-25.tar.gz")
                        exchange.responseHeaders.add("X-Sdkman-ArchiveType", "tar.gz")
                        exchange.responseHeaders.add("X-Sdkman-Checksum-SHA-256", javaSha256)
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                        exchange.responseHeaders.add("Location", "/artifacts/kotlin-2.5.0.zip")
                        exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                        exchange.responseHeaders.add("X-Sdkman-Checksum-SHA-256", kotlinSha256)
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    "/artifacts/temurin-25.tar.gz" -> {
                        exchange.sendResponseHeaders(200, javaArchive.size.toLong())
                        exchange.responseBody.use { it.write(javaArchive) }
                    }

                    "/artifacts/kotlin-2.5.0.zip" -> {
                        exchange.sendResponseHeaders(200, kotlinArchive.size.toLong())
                        exchange.responseBody.use { it.write(kotlinArchive) }
                    }

                    else -> {
                        respondText(exchange, 404, "not found")
                    }
                }
            }
            server.start()
            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val apiClient = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { sdkmanHome.toString().toPath() },
                        apiClient = apiClient,
                        platformResolver = { _, _ -> SdkmanPlatform.LinuxX64 },
                    )

                // 1. Standalone detection works with zero bin/sdkman-init.sh
                assertFalse(Files.exists(sdkmanHome.resolve("bin/sdkman-init.sh")))
                assertTrue(repository.detect().isInstalled)
                assertEquals("Zephyr Native Core (SDKMAN API v2)", repository.cliVersion())
                assertEquals(ConnectivityState.Online, repository.checkConnectivity().state)

                // 2. Refresh metadata populates var/candidates and bootstraps etc/config & var/platform
                val refresh = repository.refreshCandidateMetadata()
                assertTrue(refresh.success)
                assertEquals("java,kotlin,gradle", Files.readString(sdkmanHome.resolve("var/candidates")))
                assertTrue(Files.isRegularFile(sdkmanHome.resolve("etc/config")))
                assertEquals("linuxx64\n", Files.readString(sdkmanHome.resolve("var/platform")))

                // 3. Self-update verifies native core & metadata without shell selfupdate
                assertEquals(SdkmanSelfUpdateStatus.UpToDate, repository.selfUpdate())

                // 4. Install Java (.tar.gz with '+' in identifier) and Kotlin (.zip)
                val javaInstall = repository.install("java", "25.0.5.1+2-tem")
                assertTrue(javaInstall.success, javaInstall.message)
                assertTrue(Files.isExecutable(sdkmanHome.resolve("candidates/java/25.0.5.1+2-tem/bin/java")))
                val headersFile = sdkmanHome.resolve("var/metadata/java-25.0.5.1+2-tem.headers")
                assertTrue(Files.isRegularFile(headersFile))
                assertTrue(Files.readString(headersFile).contains(javaSha256))

                val kotlinInstall = repository.install("kotlin", "2.5.0")
                assertTrue(kotlinInstall.success, kotlinInstall.message)
                assertTrue(Files.isExecutable(sdkmanHome.resolve("candidates/kotlin/2.5.0/bin/kotlinc")))

                // Staging root must be completely clean after installs
                val stageChildren = Files.list(sdkmanHome.resolve("tmp/stage")).use { it.toList() }
                assertTrue(stageChildren.isEmpty(), "Expected empty staging directory, found $stageChildren")

                // 5. setDefault creates a RELATIVE symlink `current -> <version>`
                val defaultOutcome = repository.setDefault("java", "25.0.5.1+2-tem")
                assertTrue(defaultOutcome.success)
                val currentLink = sdkmanHome.resolve("candidates/java/current")
                assertTrue(Files.isSymbolicLink(currentLink))
                assertEquals(Path.of("25.0.5.1+2-tem"), Files.readSymbolicLink(currentLink))

                // 6. Active default and protected versions cannot be uninstalled
                assertFalse(repository.uninstall("java", "25.0.5.1+2-tem").success)
                assertTrue(repository.setVersionProtected("kotlin", "2.5.0", true).success)
                assertFalse(repository.uninstall("kotlin", "2.5.0").success)
                assertTrue(repository.setVersionProtected("kotlin", "2.5.0", false).success)

                // 7. Uninstalling non-default version removes it cleanly
                val uninstallKotlin = repository.uninstall("kotlin", "2.5.0")
                assertTrue(uninstallKotlin.success)
                assertFalse(Files.exists(sdkmanHome.resolve("candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))

                // 8. Local-only detection & cleanup
                Files.createDirectories(sdkmanHome.resolve("candidates/java/17.0.0-custom"))
                val mergedJava = repository.mergedCandidate("java")!!
                val localOnlyVersion = mergedJava.installedVersions.first { it.version == "17.0.0-custom" }
                assertEquals(RemoteAvailability.LocalOnly, localOnlyVersion.remoteAvailability)
                val cleanOutcome = repository.cleanLocalOnly("java", listOf("17.0.0-custom"))
                assertTrue(cleanOutcome.success)
                assertFalse(Files.exists(sdkmanHome.resolve("candidates/java/17.0.0-custom"), LinkOption.NOFOLLOW_LINKS))

                // 9. Integrity checks all pass in standalone mode
                val integrity = repository.integrityChecks()
                assertTrue(integrity.all { it.status == IntegrityStatus.Passed }, integrity.toString())
            } finally {
                server.stop(0)
                executor.shutdownNow()
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun coexistsWithExistingCliHomePreservingConfigCommentsExtensionsAndCliVersion() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-e2e-coexist-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("bin"))
                Files.writeString(home.resolve("bin/sdkman-init.sh"), "# legacy cli init\n")
                Files.createDirectories(home.resolve("candidates"))
                Files.createDirectories(home.resolve("var"))
                Files.writeString(home.resolve("var/version"), "5.19.0\n")
                Files.writeString(home.resolve("var/platform"), "darwinarm64\n")
                Files.createDirectories(home.resolve("etc"))
                Files.writeString(
                    home.resolve("etc/config"),
                    "# custom comment\nsdkman_rosetta2_compatible=true\ncustom_user_flag=keep-me\n",
                )
                Files.createDirectories(home.resolve("ext"))
                Files.writeString(home.resolve("ext/sdkman-custom.sh"), "# user ext\n")

                val configStore = SdkmanConfigStore()
                val loaded = configStore.load(home)
                assertTrue(loaded.rosetta2Compatible)
                assertEquals("keep-me", loaded.rawValues["custom_user_flag"])
                assertEquals(SdkmanPlatform.DarwinX64, SdkmanPlatform.resolveForHome(home, loaded))

                configStore.updateKeys(home, mapOf("sdkman_checksum_enable" to "true"))
                val rewritten = Files.readString(home.resolve("etc/config"))
                assertTrue("# custom comment" in rewritten)
                assertTrue("custom_user_flag=keep-me" in rewritten)
                assertTrue("sdkman_checksum_enable=true" in rewritten)

                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )
                assertEquals("Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)", repository.cliVersion())
                assertTrue(Files.isRegularFile(home.resolve("ext/sdkman-custom.sh")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun coexistingCliHomeWithSymlinkedExtSucceedsOnInstallAndRefreshMetadata() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-e2e-coexist-symlink-ext-")
            try {
                val home = root.resolve("sdkman")
                val externalExt = root.resolve("dotfiles-sdkman-ext")
                Files.createDirectories(externalExt)
                Files.writeString(externalExt.resolve("sdkman-custom.sh"), "# dotfiles ext\n")

                Files.createDirectories(home.resolve("bin"))
                Files.writeString(home.resolve("bin/sdkman-init.sh"), "# legacy cli init\n")
                Files.createDirectories(home.resolve("candidates"))
                Files.createDirectories(home.resolve("var"))
                Files.writeString(home.resolve("var/version"), "5.19.0\n")
                Files.createDirectories(home.resolve("etc"))
                Files.writeString(home.resolve("etc/config"), "sdkman_checksum_enable=true\n")
                Files.createSymbolicLink(home.resolve("ext"), externalExt)

                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = StubSdkmanApiClient(),
                    )

                assertTrue(repository.detect().isInstalled)

                val refreshOutcome = repository.refreshCandidateMetadata()
                assertTrue(refreshOutcome.success, refreshOutcome.message)
                assertEquals("java,kotlin,gradle", Files.readString(home.resolve("var/candidates")))

                val installOutcome = repository.install("kotlin", "2.5.0")
                assertTrue(installOutcome.success, installOutcome.message)
                assertTrue(Files.isDirectory(home.resolve("candidates/kotlin/2.5.0"), LinkOption.NOFOLLOW_LINKS))

                // User's symlinked ext/ directory and contents remain completely untouched
                assertTrue(Files.isSymbolicLink(home.resolve("ext")))
                assertEquals(externalExt, Files.readSymbolicLink(home.resolve("ext")))
                assertEquals("# dotfiles ext\n", Files.readString(externalExt.resolve("sdkman-custom.sh")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun checksumMismatchLeavesNoPartialInstallationOrStagingLeak() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-e2e-checksum-mismatch-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))
                val mismatchApi =
                    object : FailingSdkmanApiClient() {
                        override suspend fun validateVersion(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): Boolean = true

                        override suspend fun resolveBrokerDownload(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): BrokerDownloadSpec =
                            BrokerDownloadSpec(
                                candidate = candidate,
                                version = version,
                                platform = platform,
                                downloadUrl = "https://downloads.example.invalid/bad.zip",
                                archiveType = SdkmanArchiveType.Zip,
                                checksums = mapOf("SHA-256" to "a".repeat(64)),
                            )

                        override suspend fun downloadArtifact(
                            spec: BrokerDownloadSpec,
                            destination: Path,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                            maxBytes: Long,
                        ): DownloadedArtifact {
                            val bytes = createZipArchive(mapOf("kotlin-2.5.0/bin/kotlinc" to "#!/bin/sh\n".toByteArray()))
                            Files.write(destination, bytes)
                            return DownloadedArtifact(destination, bytes.size.toLong(), SdkmanArchiveType.Zip, spec.downloadUrl)
                        }
                    }

                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = mismatchApi,
                    )
                val outcome = repository.install("kotlin", "2.5.0")
                assertFalse(outcome.success)
                assertEquals(CommandOutcomeStatus.Failed, outcome.status)
                assertTrue("checksum mismatch" in outcome.message.lowercase(), outcome.message)
                assertFalse(Files.exists(home.resolve("candidates/kotlin/2.5.0")))
                val stageChildren = Files.list(home.resolve("tmp/stage")).use { it.toList() }
                assertTrue(stageChildren.isEmpty(), "Failed install must clean staging directory")
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun validChecksumCorruptArchiveLeavesNoPartialInstallationOrStagingLeak() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-e2e-corrupt-archive-")
            try {
                val home = root.resolve("sdkman")
                Files.createDirectories(home.resolve("candidates"))
                val corruptBytes = "corrupted-zip-payload".toByteArray(StandardCharsets.UTF_8)
                val validSha256 = sha256Hex(corruptBytes)
                val corruptApi =
                    object : FailingSdkmanApiClient() {
                        override suspend fun validateVersion(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): Boolean = true

                        override suspend fun resolveBrokerDownload(
                            candidate: String,
                            version: String,
                            platform: SdkmanPlatform,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                        ): BrokerDownloadSpec =
                            BrokerDownloadSpec(
                                candidate = candidate,
                                version = version,
                                platform = platform,
                                downloadUrl = "https://downloads.example.invalid/corrupt.zip",
                                archiveType = SdkmanArchiveType.Zip,
                                checksums = mapOf("SHA-256" to validSha256),
                            )

                        override suspend fun downloadArtifact(
                            spec: BrokerDownloadSpec,
                            destination: Path,
                            config: SdkmanConfig,
                            timeout: kotlin.time.Duration,
                            maxBytes: Long,
                        ): DownloadedArtifact {
                            Files.write(destination, corruptBytes)
                            return DownloadedArtifact(destination, corruptBytes.size.toLong(), SdkmanArchiveType.Zip, spec.downloadUrl)
                        }
                    }

                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = corruptApi,
                    )
                val outcome = repository.install("kotlin", "2.5.0")
                assertFalse(outcome.success)
                assertEquals(CommandOutcomeStatus.Failed, outcome.status)
                assertTrue("zip" in outcome.message.lowercase() || "corrupt" in outcome.message.lowercase(), outcome.message)
                assertFalse(Files.exists(home.resolve("candidates/kotlin/2.5.0")))
                val stageChildren = Files.list(home.resolve("tmp/stage")).use { it.toList() }
                assertTrue(stageChildren.isEmpty(), "Corrupt archive failure must clean staging directory")
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun parsesNonNumericCatalogVersionsAndJavaTablesCleanly() {
        val catalogRaw =
            """
            --------------------------------------------------------------------------------
            Ballerina (swan-lake-p3)                                   https://ballerina.io/

            Open source programming language.

                                                                     ${'$'} sdk install ballerina
            --------------------------------------------------------------------------------
            """.trimIndent()
        val items = SdkmanApiResponseParser.parseCatalog(catalogRaw, emptySet())
        assertEquals(1, items.size)
        assertEquals("ballerina", items.single().name)
        assertEquals("swan-lake-p3", items.single().stableVersion)
        assertEquals("https://ballerina.io/", items.single().websiteUrl)

        val javaTable =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor         | Use | Version            | Identifier
            --------------------------------------------------------------------------------
             Corretto       |     | 26.0.2.0+11.1      | 26.0.2.0+11.1-amzn
             Temurin        | >>> | 25.0.5.1+2         | 25.0.5.1+2-tem
            ================================================================================
            """.trimIndent()
        val parsed = SdkmanApiResponseParser.parseJavaVersionsList(javaTable)
        assertTrue(parsed.isTrusted, parsed.issues.toString())
        assertEquals(listOf("26.0.2.0+11.1-amzn", "25.0.5.1+2-tem"), parsed.versions.map { it.version })
        val corretto = parsed.versions.first { it.version == "26.0.2.0+11.1-amzn" }
        val temurin = parsed.versions.first { it.version == "25.0.5.1+2-tem" }
        assertFalse(corretto.isDefault)
        assertFalse(corretto.isInstalled)
        assertTrue(temurin.isDefault)
        assertTrue(temurin.isInstalled)
    }

    private fun respondText(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/plain; charset=UTF-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
