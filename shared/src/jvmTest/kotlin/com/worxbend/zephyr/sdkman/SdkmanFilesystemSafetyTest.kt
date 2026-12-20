package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun filesystemManagerRejectsSymlinkedHomeAndSymlinkedParentPaths() {
        val root = sdkmanTestDirectory("sdkman-canonical-home-")
        try {
            val manager = SdkmanFilesystemManager()
            val realParent = root.resolve("real-parent")
            val realHome = realParent.resolve("sdkman")
            Files.createDirectories(realHome.resolve("candidates/gradle/8.0"))

            val directAlias = root.resolve("direct-alias")
            Files.createSymbolicLink(directAlias, realHome)
            val parentAlias = root.resolve("parent-alias")
            Files.createSymbolicLink(parentAlias, realParent)
            val homeUnderAliasParent = parentAlias.resolve("sdkman")
            val danglingAlias = root.resolve("dangling-alias")
            Files.createSymbolicLink(danglingAlias, root.resolve("does-not-exist"))
            val regularFile = root.resolve("not-a-dir")
            Files.writeString(regularFile, "file")

            assertFailsWith<IOException> { manager.bootstrapStandaloneHome(directAlias, SdkmanPlatform.LinuxX64) }
            assertFailsWith<IOException> { manager.bootstrapStandaloneHome(danglingAlias, SdkmanPlatform.LinuxX64) }
            assertFailsWith<IOException> { manager.bootstrapStandaloneHome(regularFile, SdkmanPlatform.LinuxX64) }

            for (unsafeHome in listOf(directAlias, homeUnderAliasParent)) {
                assertFailsWith<IOException> { manager.writeCandidatesCache(unsafeHome, listOf("gradle")) }
                assertFailsWith<IOException> { manager.createOperationStagingDir(unsafeHome) }
                assertFailsWith<IOException> { manager.setDefaultLink(unsafeHome, "gradle", "8.0") }
                assertFailsWith<IOException> { manager.uninstallVersion(unsafeHome, "gradle", "8.0") }
                assertFailsWith<IOException> { manager.recoverAbandonedArtifacts(unsafeHome) }
            }
            assertTrue(Files.isDirectory(realHome.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun promoteStagedVersionRejectsSymlinkedOrEscapingNormalizedSource() {
        val root = sdkmanTestDirectory("sdkman-promote-symlink-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            val outside = root.resolve("outside-payload")
            Files.createDirectories(outside.resolve("bin"))
            Files.writeString(outside.resolve("bin/tool"), "external")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val stageDir = manager.createOperationStagingDir(home, "test")
            val internalDir = stageDir.resolve("real-internal")
            Files.createDirectories(internalDir.resolve("bin"))
            Files.writeString(internalDir.resolve("bin/tool"), "internal")

            val symlinkToOutside = stageDir.resolve("link-outside")
            Files.createSymbolicLink(symlinkToOutside, outside)

            val symlinkParent = stageDir.resolve("link-parent")
            Files.createSymbolicLink(symlinkParent, root)
            val nestedThroughSymlink = symlinkParent.resolve("outside-payload")

            val symlinkToInternal = stageDir.resolve("link-internal")
            Files.createSymbolicLink(symlinkToInternal, internalDir)

            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", symlinkToOutside)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", nestedThroughSymlink)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", symlinkToInternal)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", outside)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", home)
            }
            assertFalse(Files.exists(home.resolve("candidates/gradle/8.0"), LinkOption.NOFOLLOW_LINKS))
            assertEquals("external", Files.readString(outside.resolve("bin/tool")))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun uninstallVersionRemovesReadOnlySubdirectoriesAndDoesNotFollowNestedExternalSymlinks() {
        val root = sdkmanTestDirectory("sdkman-uninstall-hardening-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            val outside = root.resolve("outside-secret")
            Files.createDirectories(outside)
            Files.writeString(outside.resolve("keep.txt"), "do-not-delete")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val versionDir = home.resolve("candidates/gradle/8.0")
            val readOnlyDir = versionDir.resolve("readonly/nested")
            Files.createDirectories(readOnlyDir)
            val readOnlyFile = readOnlyDir.resolve("locked.jar")
            Files.writeString(readOnlyFile, "payload")
            Files.createSymbolicLink(versionDir.resolve("external-link"), outside)

            runCatching {
                Files.setPosixFilePermissions(readOnlyFile, PosixFilePermissions.fromString("r--r--r--"))
                Files.setPosixFilePermissions(readOnlyDir, PosixFilePermissions.fromString("r-xr-xr-x"))
                Files.setPosixFilePermissions(versionDir.resolve("readonly"), PosixFilePermissions.fromString("r-xr-xr-x"))
                Files.setPosixFilePermissions(versionDir, PosixFilePermissions.fromString("r-xr-xr-x"))
            }

            manager.uninstallVersion(home, "gradle", "8.0")

            assertFalse(Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS))
            assertEquals("do-not-delete", Files.readString(outside.resolve("keep.txt")))
            val remainingStage = Files.list(home.resolve("tmp/stage")).use { it.toList() }
            assertTrue(remainingStage.isEmpty(), "Expected clean staging root after uninstall, found $remainingStage")
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun uninstallVersionFailsClosedOnCurrentReadErrorAndResolvesCurrentTargetWithinCandidateDir() {
        val root = sdkmanTestDirectory("sdkman-uninstall-current-")
        try {
            val home = root.resolve("sdkman")
            val alias = root.resolve("alias")
            val outsideSameName = root.resolve("outside/8.0")
            Files.createDirectories(outsideSameName)
            Files.writeString(outsideSameName.resolve("marker"), "outside")

            val manager = SdkmanFilesystemManager()
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)
            Files.createSymbolicLink(alias, home)

            val candidateDir = home.resolve("candidates/gradle")
            val versionDir = candidateDir.resolve("8.0")
            Files.createDirectories(versionDir)
            val currentLink = candidateDir.resolve("current")
            Files.createSymbolicLink(currentLink, Path.of("8.0"))

            // IOException reading current symlink must fail closed rather than uninstalling
            val failingReadManager =
                SdkmanFilesystemManager(
                    readSymbolicLink = { throw IOException("simulated readlink permission error") },
                )
            assertFailsWith<IOException> {
                failingReadManager.uninstallVersion(home, "gradle", "8.0")
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // Absolute symlink through trusted home alias resolving to versionDir is recognized as active default
            Files.delete(currentLink)
            Files.createSymbolicLink(currentLink, alias.resolve("candidates/gradle/8.0"))
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // Non-symlink current entry fails closed
            Files.delete(currentLink)
            Files.writeString(currentLink, "not-a-symlink")
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0")
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // Symlink pointing outside candidateDir with same leaf name does not falsely match candidateDir/8.0
            Files.delete(currentLink)
            Files.createSymbolicLink(currentLink, outsideSameName)
            manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            assertFalse(Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(currentLink))
            assertEquals("outside", Files.readString(outsideSameName.resolve("marker")))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun recoverAbandonedArtifactsCleansStaleStageAndTempLinksWithoutFollowingSymlinks() {
        val root = sdkmanTestDirectory("sdkman-recovery-sweep-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            val outside = root.resolve("outside")
            val outsideCandidate = root.resolve("outside-candidate")
            Files.createDirectories(outside)
            Files.writeString(outside.resolve("keep.txt"), "safe")
            Files.createDirectories(outsideCandidate)
            Files.createSymbolicLink(outsideCandidate.resolve(".current.external.tmp"), Path.of("1.0"))
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val stageRoot = home.resolve("tmp/stage")
            val staleOp = stageRoot.resolve("op-crashed-1")
            val staleOpReadOnly = staleOp.resolve("ro")
            Files.createDirectories(staleOpReadOnly)
            Files.writeString(staleOpReadOnly.resolve("file.bin"), "partial")
            Files.createSymbolicLink(staleOp.resolve("ext-link"), outside)
            runCatching {
                Files.setPosixFilePermissions(staleOpReadOnly, PosixFilePermissions.fromString("r-xr-xr-x"))
            }

            val staleUninstall = stageRoot.resolve("uninstall-crashed-2")
            Files.createDirectories(staleUninstall)
            Files.writeString(staleUninstall.resolve("leftover"), "old")

            val unrelatedStage = stageRoot.resolve("keep-me")
            Files.createDirectories(unrelatedStage)
            Files.writeString(unrelatedStage.resolve("note.txt"), "preserve")

            val gradleDir = home.resolve("candidates/gradle")
            Files.createDirectories(gradleDir.resolve("8.0"))
            Files.createSymbolicLink(gradleDir.resolve("current"), Path.of("8.0"))
            Files.createSymbolicLink(gradleDir.resolve(".current.stale-abc.tmp"), Path.of("8.0"))
            Files.writeString(gradleDir.resolve(".current.regular.tmp"), "not-a-symlink")
            Files.createSymbolicLink(home.resolve("candidates/external"), outsideCandidate)

            val removed = manager.recoverAbandonedArtifacts(home)

            assertEquals(3, removed)
            assertFalse(Files.exists(staleOp, LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(staleUninstall, LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(gradleDir.resolve(".current.stale-abc.tmp"), LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.exists(unrelatedStage.resolve("note.txt")))
            assertTrue(Files.isSymbolicLink(gradleDir.resolve("current")))
            assertTrue(Files.isRegularFile(gradleDir.resolve(".current.regular.tmp")))
            assertTrue(Files.isDirectory(gradleDir.resolve("8.0")))
            assertEquals("safe", Files.readString(outside.resolve("keep.txt")))
            assertTrue(Files.isSymbolicLink(outsideCandidate.resolve(".current.external.tmp")))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun deleteDirectoryNoFollowRemovesNestedZeroReadOnlyAndExecOnlyDirectoriesWithoutFollowingSymlinks() {
        val root = sdkmanTestDirectory("sdkman-delete-chmod-")
        try {
            val manager = SdkmanFilesystemManager()
            val outside = root.resolve("outside-preserved")
            Files.createDirectories(outside)
            Files.writeString(outside.resolve("keep.txt"), "must-survive")

            val target = root.resolve("locked-tree")
            val dir0000 = target.resolve("mode-0000")
            val dir0400 = dir0000.resolve("mode-0400")
            val dir0100 = dir0400.resolve("mode-0100")
            Files.createDirectories(dir0100)
            Files.writeString(dir0100.resolve("locked.bin"), "secret-bytes")
            Files.createSymbolicLink(dir0000.resolve("ext-link-0"), outside)
            Files.createSymbolicLink(dir0400.resolve("ext-link-4"), outside)
            Files.createSymbolicLink(dir0100.resolve("ext-link-1"), outside)

            // Apply restrictive POSIX modes bottom-up: 0100 (execute-only), 0400 (read-only), 0000 (no permissions)
            runCatching {
                Files.setPosixFilePermissions(dir0100.resolve("locked.bin"), PosixFilePermissions.fromString("---------"))
                Files.setPosixFilePermissions(dir0100, PosixFilePermissions.fromString("--x------"))
                Files.setPosixFilePermissions(dir0400, PosixFilePermissions.fromString("r--------"))
                Files.setPosixFilePermissions(dir0000, PosixFilePermissions.fromString("---------"))
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("---------"))
            }

            manager.deleteDirectoryNoFollow(target)

            assertFalse(Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            assertEquals("must-survive", Files.readString(outside.resolve("keep.txt")))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun uninstallVersionGuardsAgainstAliasedCurrentSymlinkWithDifferentLeafName() {
        val root = sdkmanTestDirectory("sdkman-aliased-current-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val candidateDir = home.resolve("candidates/gradle")
            val versionDir = candidateDir.resolve("8.0")
            Files.createDirectories(versionDir)

            // Intermediate symlink with a completely different leaf name pointing to versionDir
            val aliasLink = candidateDir.resolve("lts-alias")
            Files.createSymbolicLink(aliasLink, Path.of("8.0"))
            val currentLink = candidateDir.resolve("current")
            Files.createSymbolicLink(currentLink, Path.of("lts-alias"))

            // Uninstall without removeCurrentIfPointingToVersion must refuse to remove active version
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(currentLink))

            // External intermediate symlink with different leaf name pointing to versionDir also guarded
            val externalAlias = root.resolve("different-leaf")
            Files.createSymbolicLink(externalAlias, versionDir)
            Files.delete(currentLink)
            Files.createSymbolicLink(currentLink, externalAlias)
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // With removeCurrentIfPointingToVersion = true, current is unlinked and version is removed cleanly
            manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = true)
            assertFalse(Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(currentLink, LinkOption.NOFOLLOW_LINKS))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun uninstallVersionValidatesStageBeforeUnlinkingCurrentAndRollsBackOnMoveFailure() {
        val root = sdkmanTestDirectory("sdkman-uninstall-rollback-")
        try {
            val home = root.resolve("sdkman")
            val outside = root.resolve("outside")
            Files.createDirectories(outside)
            val manager = SdkmanFilesystemManager()
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val candidateDir = home.resolve("candidates/gradle")
            val versionDir = candidateDir.resolve("8.0")
            Files.createDirectories(versionDir)
            val currentLink = candidateDir.resolve("current")
            Files.createSymbolicLink(currentLink, Path.of("8.0"))

            // 1. Unsafe symlink at tmp/stage must fail BEFORE deleting currentLink
            Files.createSymbolicLink(home.resolve("tmp/stage"), outside)
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = true)
            }
            assertTrue(Files.isSymbolicLink(currentLink))
            assertEquals(Path.of("8.0"), Files.readSymbolicLink(currentLink))
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))
            Files.delete(home.resolve("tmp/stage"))

            // 2. If Files.move fails after unlinking currentLink, currentLink is restored to rawTarget
            val failingMoveManager =
                SdkmanFilesystemManager(
                    moveDirectory = { _, _ -> throw IOException("simulated move failure") },
                )
            assertFailsWith<IOException> {
                failingMoveManager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = true)
            }
            assertTrue(Files.isSymbolicLink(currentLink))
            assertEquals(Path.of("8.0"), Files.readSymbolicLink(currentLink))
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // 3. If rollback symlink recreation also fails, rollback error is attached via addSuppressed
            val rollbackFailingManager =
                SdkmanFilesystemManager(
                    moveDirectory = { _, _ ->
                        // Occupy currentLink path so rollback createSymbolicLink throws FileAlreadyExistsException
                        Files.writeString(currentLink, "blocking-entry")
                        throw IOException("simulated move failure with blocked rollback")
                    },
                )
            val thrown =
                assertFailsWith<IOException> {
                    rollbackFailingManager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = true)
                }
            assertTrue(thrown.suppressed.isNotEmpty(), "Expected rollback error to be attached via addSuppressed")
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun promoteStagedVersionEnforcesStrictStageRootContainment() {
        val root = sdkmanTestDirectory("sdkman-promote-stage-root-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val outOfStageInHome = home.resolve("var/not-staged")
            Files.createDirectories(outOfStageInHome)
            val tmpOther = home.resolve("tmp/other-dir")
            Files.createDirectories(tmpOther)

            // Reject before tmp/stage even exists
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", outOfStageInHome)
            }

            // Create tmp/stage and reject stageRoot itself and directories outside tmp/stage
            val stageOpDir = manager.createOperationStagingDir(home, "valid-op")
            val stageRoot = home.resolve("tmp/stage")
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", stageRoot)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", outOfStageInHome)
            }
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", tmpOther)
            }

            // Valid directory strictly inside tmp/stage succeeds
            val stagedPayload = stageOpDir.resolve("extract/gradle-8.0")
            Files.createDirectories(stagedPayload.resolve("bin"))
            Files.writeString(stagedPayload.resolve("bin/gradle"), "#!/bin/sh\n")
            manager.promoteStagedVersion(home, "gradle", "8.0", stagedPayload)
            assertTrue(Files.isRegularFile(home.resolve("candidates/gradle/8.0/bin/gradle"), LinkOption.NOFOLLOW_LINKS))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun validateDetectAndIntegrityConsistentlyRejectUnsafeInitScriptAndNestedCoreDirs() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-core-layout-parity-")
            try {
                val outside = root.resolve("outside")
                Files.createDirectories(outside)

                // 1. Directory at bin/sdkman-init.sh rejected by validateNativeSdkmanHome, detect, and integrityChecks
                val dirInitHome = root.resolve("dir-init")
                Files.createDirectories(dirInitHome.resolve("candidates"))
                Files.createDirectories(dirInitHome.resolve("bin/sdkman-init.sh"))
                assertNotNull(validateNativeSdkmanHome(dirInitHome))
                val dirInitRepo =
                    JvmSdkmanRepository(
                        fileSystem = FileSystem.SYSTEM,
                        sdkmanHomeResolver = { dirInitHome.toString().toPath() },
                        apiClient = FailingSdkmanApiClient(),
                    )
                assertFalse(dirInitRepo.detect().isInstalled)
                val dirInitChecks = dirInitRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Failed, dirInitChecks[IntegrityCheckId.RequiredScripts]?.status)

                // Regular non-symlink bin/sdkman-init.sh is accepted
                Files.delete(dirInitHome.resolve("bin/sdkman-init.sh"))
                Files.writeString(dirInitHome.resolve("bin/sdkman-init.sh"), "# sdkman init\n")
                assertNull(validateNativeSdkmanHome(dirInitHome))
                assertTrue(dirInitRepo.detect().isInstalled)
                val okChecks = dirInitRepo.integrityChecks().associateBy { it.id }
                assertEquals(IntegrityStatus.Passed, okChecks[IntegrityCheckId.RequiredScripts]?.status)

                // 2. Symlinked tmp/stage and var/metadata rejected across all three validators
                for (nestedRel in listOf("tmp/stage", "var/metadata")) {
                    val badHome = root.resolve("bad-${nestedRel.replace('/', '-')}")
                    Files.createDirectories(badHome.resolve("candidates"))
                    val target = badHome.resolve(nestedRel)
                    Files.createDirectories(target.parent)
                    Files.createSymbolicLink(target, outside)

                    assertNotNull(validateNativeSdkmanHome(badHome), "Expected validateNativeSdkmanHome to reject symlinked $nestedRel")
                    val repo =
                        JvmSdkmanRepository(
                            fileSystem = FileSystem.SYSTEM,
                            sdkmanHomeResolver = { badHome.toString().toPath() },
                            apiClient = FailingSdkmanApiClient(),
                        )
                    assertFalse(repo.detect().isInstalled, "Expected detect() to reject symlinked $nestedRel")
                    val checks = repo.integrityChecks().associateBy { it.id }
                    assertEquals(
                        IntegrityStatus.Failed,
                        checks[IntegrityCheckId.RequiredScripts]?.status,
                        "Expected integrityChecks() to fail for symlinked $nestedRel",
                    )
                }
            } finally {
                SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
            }
        }

    @Test
    fun linkTargetsVersionDirUsesKernelResolutionWithoutLexicalNormalizeAndFailsClosedOnLoops() {
        val root = sdkmanTestDirectory("sdkman-link-resolution-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val candidateDir = home.resolve("candidates/gradle")
            val versionDir = candidateDir.resolve("8.0")
            Files.createDirectories(versionDir.resolve("bin"))

            // 1. current -> sub/.. where sub -> 8.0/bin resolves to 8.0 in the kernel (unlike lexical normalize!)
            Files.createSymbolicLink(candidateDir.resolve("sub"), Path.of("8.0/bin"))
            val currentLink = candidateDir.resolve("current")
            Files.createSymbolicLink(currentLink, Path.of("sub/.."))
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // 2. Symlink loop in current fails closed (FileSystemLoopException / IOException) without uninstalling
            Files.delete(currentLink)
            val loopA = candidateDir.resolve("loopA")
            val loopB = candidateDir.resolve("loopB")
            Files.createSymbolicLink(loopA, Path.of("loopB"))
            Files.createSymbolicLink(loopB, Path.of("loopA"))
            Files.createSymbolicLink(currentLink, Path.of("loopA"))
            assertFailsWith<IOException> {
                manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            }
            assertTrue(Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS))

            // 3. current -> outsideSub/../8.0 where outsideSub -> outside/child resolves to outside/8.0, NOT candidateDir/8.0
            val outside = root.resolve("outside")
            val outsideChild = outside.resolve("child")
            val outsideVersion = outside.resolve("8.0")
            Files.createDirectories(outsideChild)
            Files.createDirectories(outsideVersion)
            Files.writeString(outsideVersion.resolve("marker"), "outside-keep")
            Files.createSymbolicLink(candidateDir.resolve("outsideSub"), outsideChild)
            Files.delete(currentLink)
            Files.createSymbolicLink(currentLink, Path.of("outsideSub/../8.0"))
            manager.uninstallVersion(home, "gradle", "8.0", removeCurrentIfPointingToVersion = false)
            assertFalse(Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(currentLink))
            assertEquals("outside-keep", Files.readString(outsideVersion.resolve("marker")))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun metadataWritesPreservePosixPermissionsRejectLeafSymlinksAndRecoverySweepsTempFiles() {
        val root = sdkmanTestDirectory("sdkman-metadata-perms-sweep-")
        try {
            val manager = SdkmanFilesystemManager()
            val configStore = SdkmanConfigStore()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val varDir = home.resolve("var")
            val metadataDir = varDir.resolve("metadata")
            val etcDir = home.resolve("etc")
            val candidatesFile = varDir.resolve("candidates")
            val headersFile = metadataDir.resolve("java-21.0.5-tem.headers")
            val configFile = etcDir.resolve("config")
            Files.writeString(candidatesFile, "java\n")
            Files.writeString(headersFile, "X-Sdkman-ArchiveType: zip\n")

            val dirMode755 = PosixFilePermissions.fromString("rwxr-xr-x")
            val fileMode644 = PosixFilePermissions.fromString("rw-r--r--")
            val posixSupported =
                runCatching {
                    Files.setPosixFilePermissions(varDir, dirMode755)
                    Files.setPosixFilePermissions(metadataDir, dirMode755)
                    Files.setPosixFilePermissions(etcDir, dirMode755)
                    Files.setPosixFilePermissions(candidatesFile, fileMode644)
                    Files.setPosixFilePermissions(headersFile, fileMode644)
                    Files.setPosixFilePermissions(configFile, fileMode644)
                    true
                }.getOrDefault(false)

            manager.writeCandidatesCache(home, listOf("java", "kotlin"))
            manager.writeMetadataHeaders(home, "java", "21.0.5-tem", mapOf("X-Sdkman-ArchiveType" to "tar.gz"))
            configStore.updateKeys(home, mapOf("sdkman_debug_mode" to "true"))

            if (posixSupported) {
                assertEquals(dirMode755, Files.getPosixFilePermissions(varDir, LinkOption.NOFOLLOW_LINKS))
                assertEquals(dirMode755, Files.getPosixFilePermissions(metadataDir, LinkOption.NOFOLLOW_LINKS))
                assertEquals(dirMode755, Files.getPosixFilePermissions(etcDir, LinkOption.NOFOLLOW_LINKS))
                assertEquals(fileMode644, Files.getPosixFilePermissions(candidatesFile, LinkOption.NOFOLLOW_LINKS))
                assertEquals(fileMode644, Files.getPosixFilePermissions(headersFile, LinkOption.NOFOLLOW_LINKS))
                assertEquals(fileMode644, Files.getPosixFilePermissions(configFile, LinkOption.NOFOLLOW_LINKS))
            }

            // Leaf-symlink rejection on var/candidates and var/metadata/*.headers
            val outsideTarget = root.resolve("outside-target.txt")
            Files.writeString(outsideTarget, "untouched")
            Files.delete(candidatesFile)
            Files.createSymbolicLink(candidatesFile, outsideTarget)
            assertFailsWith<IOException> {
                manager.writeCandidatesCache(home, listOf("gradle"))
            }
            assertEquals("untouched", Files.readString(outsideTarget))

            Files.delete(headersFile)
            Files.createSymbolicLink(headersFile, root.resolve("dangling-target"))
            assertFailsWith<IOException> {
                manager.writeMetadataHeaders(home, "java", "21.0.5-tem", mapOf("X-Sdkman-ArchiveType" to "zip"))
            }
            assertFalse(Files.exists(root.resolve("dangling-target")))

            // Abandoned .zephyr-sdkman-*.tmp sweep across var/, var/metadata/, etc/
            val staleVarTmp = varDir.resolve(".zephyr-sdkman-stale-1.tmp")
            val staleMetaTmp = metadataDir.resolve(".zephyr-sdkman-stale-2.tmp")
            val staleEtcTmp = etcDir.resolve(".zephyr-sdkman-stale-3.tmp")
            val symlinkTmp = varDir.resolve(".zephyr-sdkman-link.tmp")
            val dirTmp = etcDir.resolve(".zephyr-sdkman-dir.tmp")
            val regularKeep = varDir.resolve("keep.tmp")
            Files.writeString(staleVarTmp, "tmp1")
            Files.writeString(staleMetaTmp, "tmp2")
            Files.writeString(staleEtcTmp, "tmp3")
            Files.createSymbolicLink(symlinkTmp, outsideTarget)
            Files.createDirectories(dirTmp)
            Files.writeString(regularKeep, "keep")

            val swept = manager.recoverAbandonedArtifacts(home)
            assertEquals(3, swept)
            assertFalse(Files.exists(staleVarTmp, LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(staleMetaTmp, LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(staleEtcTmp, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(symlinkTmp))
            assertTrue(Files.isDirectory(dirTmp, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isRegularFile(regularKeep, LinkOption.NOFOLLOW_LINKS))
            assertEquals("untouched", Files.readString(outsideTarget))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun setDefaultLinkPromoteAndStageUninstallRejectUnsafeOrCollidingEntries() {
        val root = sdkmanTestDirectory("sdkman-fs-guards-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)

            val candidateDir = home.resolve("candidates/gradle")
            val versionDir = candidateDir.resolve("8.0")
            Files.createDirectories(versionDir)

            // 1. setDefaultLink rejects regular-file `current`
            val currentFile = candidateDir.resolve("current")
            Files.writeString(currentFile, "not-a-symlink")
            assertFailsWith<IOException> {
                manager.setDefaultLink(home, "gradle", "8.0")
            }
            assertTrue(Files.isRegularFile(currentFile, LinkOption.NOFOLLOW_LINKS))
            Files.delete(currentFile)

            // 2. promoteStagedVersion rejects existing destination
            val stageOp = manager.createOperationStagingDir(home, "dup-dest")
            val stagedPayload = stageOp.resolve("gradle-8.0")
            Files.createDirectories(stagedPayload)
            assertFailsWith<IOException> {
                manager.promoteStagedVersion(home, "gradle", "8.0", stagedPayload)
            }

            // 3. stageUninstallVersion rejects symlink and regular-file version entries
            val outside = root.resolve("outside-version")
            Files.createDirectories(outside)
            val symlinkVersion = candidateDir.resolve("9.0")
            Files.createSymbolicLink(symlinkVersion, outside)
            assertFailsWith<IOException> {
                manager.stageUninstallVersion(home, "gradle", "9.0")
            }
            assertTrue(Files.isSymbolicLink(symlinkVersion))
            assertTrue(Files.isDirectory(outside, LinkOption.NOFOLLOW_LINKS))

            val fileVersion = candidateDir.resolve("9.1")
            Files.writeString(fileVersion, "not-a-dir")
            assertFailsWith<IOException> {
                manager.stageUninstallVersion(home, "gradle", "9.1")
            }
            assertTrue(Files.isRegularFile(fileVersion, LinkOption.NOFOLLOW_LINKS))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun createOperationStagingDirRejectsUnsafeOperationIdsAndPreExistingEntries() {
        val root = sdkmanTestDirectory("sdkman-op-stage-r05-01-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)
            val stageRoot = home.resolve("tmp/stage")
            Files.createDirectories(stageRoot)

            val invalidIds =
                listOf(
                    "",
                    "   ",
                    ".",
                    "..",
                    "a..b",
                    "../escape",
                    "sub/dir",
                    "sub\\dir",
                    "op id",
                    "a".repeat(SdkmanFilesystemManager.MAX_OPERATION_ID_LENGTH + 1),
                    "op\u0000id",
                )
            for (badId in invalidIds) {
                assertFailsWith<IllegalArgumentException>("Expected invalid operationId '$badId' to be rejected") {
                    manager.createOperationStagingDir(home, badId)
                }
            }

            // Pre-existing directory fails closed atomically with FileAlreadyExistsException
            Files.createDirectory(stageRoot.resolve("op-existing-dir"))
            assertFailsWith<FileAlreadyExistsException> {
                manager.createOperationStagingDir(home, "existing-dir")
            }

            // Pre-existing regular file fails closed with FileAlreadyExistsException
            Files.writeString(stageRoot.resolve("op-existing-file"), "occupied")
            assertFailsWith<FileAlreadyExistsException> {
                manager.createOperationStagingDir(home, "existing-file")
            }

            // Pre-existing symlink to external directory fails closed without touching target
            val outside = root.resolve("outside-stage")
            Files.createDirectories(outside)
            Files.writeString(outside.resolve("keep.txt"), "safe")
            Files.createSymbolicLink(stageRoot.resolve("op-symlink-dir"), outside)
            assertFailsWith<FileAlreadyExistsException> {
                manager.createOperationStagingDir(home, "symlink-dir")
            }
            assertEquals("safe", Files.readString(outside.resolve("keep.txt")))

            // Pre-existing dangling symlink fails closed with FileAlreadyExistsException
            Files.createSymbolicLink(stageRoot.resolve("op-dangling"), root.resolve("does-not-exist"))
            assertFailsWith<FileAlreadyExistsException> {
                manager.createOperationStagingDir(home, "dangling")
            }
            assertFalse(Files.exists(root.resolve("does-not-exist")))

            // Valid single-segment operationId succeeds
            val created = manager.createOperationStagingDir(home, "valid_op-1.2")
            assertEquals(stageRoot.toRealPath(), created.parent)
            assertTrue(Files.isDirectory(created, LinkOption.NOFOLLOW_LINKS))
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun readInstalledCliVersionRejectsOversizedAndControlCharacterVersionFiles() {
        val root = sdkmanTestDirectory("sdkman-cli-version-r05-08-")
        try {
            val manager = SdkmanFilesystemManager()
            val home = root.resolve("sdkman")
            manager.bootstrapStandaloneHome(home, SdkmanPlatform.LinuxX64)
            val versionFile = home.resolve("var/version")

            // Valid CLI version
            Files.writeString(versionFile, "5.18.2\n")
            assertEquals("5.18.2", manager.readInstalledCliVersion(home))

            // Oversized var/version (> 1024 bytes) rejected
            Files.writeString(versionFile, "5.18.2\n" + "x".repeat(1025))
            assertNull(manager.readInstalledCliVersion(home))

            // Control characters (ANSI escape, NUL, TAB, DEL, or beyond 64 chars) rejected
            val badValues =
                listOf(
                    "5.18.2\u001b[31m\n",
                    "5.18.2\u0000\n",
                    "5.18.2\t5\n",
                    "5.18.2\u007f\n",
                    "5.".padEnd(70, '1') + "\u001b\n",
                )
            for (bad in badValues) {
                Files.writeString(versionFile, bad)
                assertNull(manager.readInstalledCliVersion(home), "Expected control-char version to return null")
            }
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }

    @Test
    fun deleteDirectoryNoFollowHonorsCooperativeCancellationCallback() {
        val root = sdkmanTestDirectory("sdkman-delete-cancel-r05-03-")
        try {
            val manager = SdkmanFilesystemManager()
            val target = root.resolve("tree")
            for (i in 1..5) {
                val sub = target.resolve("dir-$i")
                Files.createDirectories(sub)
                Files.writeString(sub.resolve("file.txt"), "payload-$i")
            }
            var checks = 0
            assertFailsWith<CancellationException> {
                manager.deleteDirectoryNoFollow(target) {
                    checks += 1
                    if (checks >= 3) throw CancellationException("cancelled during deletion")
                }
            }
            assertTrue(Files.exists(target, LinkOption.NOFOLLOW_LINKS), "Target should remain partially intact after early cancel")
        } finally {
            SdkmanFilesystemManager().deleteDirectoryNoFollow(root)
        }
    }
}
