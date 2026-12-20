package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CommandOutcomeStatus
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SdkmanFilesystemSafetyTest {
    @Test
    fun supportsTrustedHomeAliasAndAbsoluteCurrentLinkThroughThatAlias() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-home-alias-")
            try {
                val real = root.resolve("real")
                val alias = root.resolve("alias")
                Files.createDirectories(real.resolve("candidates/gradle/8.0"))
                Files.createSymbolicLink(alias, real)
                Files.createSymbolicLink(real.resolve("candidates/gradle/current"), alias.resolve("candidates/gradle/8.0"))
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { alias.toString().toPath() },
                        apiClient = FailingSdkmanApiClient("Already satisfied alias must not invoke SDKMAN API"),
                    )
                assertTrue(repository.detect().isInstalled)
                assertEquals("8.0", repository.installedCandidates().single().defaultVersion)
                assertEquals(CommandOutcomeStatus.AlreadySatisfied, repository.install("gradle", "8.0").status)
                assertEquals(CommandOutcomeStatus.AlreadySatisfied, repository.setDefault("gradle", "8.0").status)
            } finally {
                FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
            }
        }

    @Test
    fun mutationPostconditionRechecksAncestorAfterInstallAndRefusesExternalLink() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-postcondition-link-")
            try {
                val home = root.resolve("home")
                val outside = root.resolve("outside")
                Files.createDirectories(home.resolve("candidates/gradle"))
                Files.createDirectories(outside.resolve("8.0"))
                Files.writeString(outside.resolve("8.0/payload"), "external fixture")
                val swappingApi =
                    StubSdkmanApiClient().apply {
                        onValidateVersion = { _, _ ->
                            Files.delete(home.resolve("candidates/gradle"))
                            Files.createSymbolicLink(home.resolve("candidates/gradle"), outside)
                            true
                        }
                    }
                val repository =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { home.toString().toPath() },
                        apiClient = swappingApi,
                    )
                val outcome = repository.install("gradle", "8.0")
                assertEquals(false, outcome.success)
                assertEquals("external fixture", Files.readString(outside.resolve("8.0/payload")))
            } finally {
                FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
            }
        }

    @Test
    fun refusesCandidateAndRootAncestorLinksBeforeDirectAccess() =
        runBlocking {
            for (linkRoot in listOf(false, true)) {
                val fixture = sdkmanTestDirectory("sdkman-containment-")
                try {
                    val home = fixture.resolve("home")
                    val outside = fixture.resolve("outside")
                    val externalVersion = if (linkRoot) outside.resolve("gradle/8.0") else outside.resolve("8.0")
                    Files.createDirectories(externalVersion)
                    Files.writeString(externalVersion.resolve("payload"), "external fixture")
                    if (linkRoot) {
                        Files.createDirectories(home)
                        Files.createSymbolicLink(home.resolve("candidates"), outside)
                    } else {
                        Files.createDirectories(home.resolve("candidates"))
                        Files.createSymbolicLink(home.resolve("candidates/gradle"), outside)
                    }
                    val api = StubSdkmanApiClient()
                    val repository =
                        JvmSdkmanRepository(
                            fileSystem = FileSystem.SYSTEM,
                            sdkmanHomeResolver = { home.toString().toPath() },
                            apiClient = api,
                        )
                    assertEquals(CommandOutcomeStatus.Indeterminate, repository.install("gradle", "8.0").status)
                    assertEquals(CommandOutcomeStatus.Indeterminate, repository.uninstall("gradle", "8.0").status)
                    assertEquals(CommandOutcomeStatus.Indeterminate, repository.setDefault("gradle", "8.0").status)
                    assertFailsWith<IllegalStateException> { repository.mergedCandidate("gradle") }
                    assertTrue(repository.installedCandidates().isEmpty())
                    assertTrue(api.calls.isEmpty(), "Unsafe ancestors must not reach SDKMAN API")
                    assertEquals("external fixture", Files.readString(externalVersion.resolve("payload")))
                } finally {
                    FileSystem.SYSTEM.deleteRecursively(fixture.toString().toPath())
                }
            }
        }
}
