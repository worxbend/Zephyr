package com.worxbend.zephyr.data

import com.worxbend.zephyr.InMemoryPreferences
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JvmSdkmanHomeConfigurationServiceTest {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun validatesRequiredSdkmanStructureBeforePersisting() =
        runBlocking {
            val directory = Files.createTempDirectory("zephyr-sdkman-home")
            val preferences = InMemoryPreferences()
            try {
                val invalid = JvmSdkmanHomeConfigurationService(preferences) { directory }
                assertFalse(invalid.chooseAndSave()!!.success)
                assertEquals(null, invalid.configuredPath())

                directory.resolve("bin").createDirectories()
                directory.resolve("bin/sdkman-init.sh").createFile()
                directory.resolve("candidates").createDirectories()
                val result = invalid.chooseAndSave()!!

                assertTrue(result.success)
                assertEquals(directory.toAbsolutePath().normalize().toString(), invalid.configuredPath())
                invalid.clear()
                assertEquals(null, invalid.configuredPath())
            } finally {
                directory.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun rejectsSymlinkedBinInitScriptAndCandidatesDirectories() {
        val root = Files.createTempDirectory("zephyr-sdkman-symlink")
        try {
            val outside = root.resolve("outside").createDirectories()
            val outsideInit = outside.resolve("sdkman-init.sh").createFile()
            val outsideBin = outside.resolve("bin").createDirectories()
            outsideBin.resolve("sdkman-init.sh").createFile()
            val outsideCandidates = outside.resolve("candidates").createDirectories()

            // Case 1: symlinked bin/sdkman-init.sh
            val symlinkedInitHome = root.resolve("symlink-init").createDirectories()
            symlinkedInitHome.resolve("bin").createDirectories()
            Files.createSymbolicLink(symlinkedInitHome.resolve("bin/sdkman-init.sh"), outsideInit)
            symlinkedInitHome.resolve("candidates").createDirectories()
            assertNotNull(validateSdkmanHome(symlinkedInitHome), "Expected symlinked bin/sdkman-init.sh to be rejected")

            // Case 2: symlinked bin directory
            val symlinkedBinHome = root.resolve("symlink-bin").createDirectories()
            Files.createSymbolicLink(symlinkedBinHome.resolve("bin"), outsideBin)
            symlinkedBinHome.resolve("candidates").createDirectories()
            assertNotNull(validateSdkmanHome(symlinkedBinHome), "Expected symlinked bin directory to be rejected")

            // Case 3: symlinked candidates directory
            val symlinkedCandidatesHome = root.resolve("symlink-candidates").createDirectories()
            symlinkedCandidatesHome.resolve("bin").createDirectories()
            symlinkedCandidatesHome.resolve("bin/sdkman-init.sh").createFile()
            Files.createSymbolicLink(symlinkedCandidatesHome.resolve("candidates"), outsideCandidates)
            assertNotNull(validateSdkmanHome(symlinkedCandidatesHome), "Expected symlinked candidates directory to be rejected")

            // Case 4: symlinked src directory
            val outsideSrc = outside.resolve("src").createDirectories()
            val symlinkedSrcHome = root.resolve("symlink-src").createDirectories()
            symlinkedSrcHome.resolve("bin").createDirectories()
            symlinkedSrcHome.resolve("bin/sdkman-init.sh").createFile()
            symlinkedSrcHome.resolve("candidates").createDirectories()
            Files.createSymbolicLink(symlinkedSrcHome.resolve("src"), outsideSrc)
            assertNotNull(validateSdkmanHome(symlinkedSrcHome), "Expected symlinked src directory to be rejected")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ignoresInvalidPersistedAndEnvironmentSdkmanPaths() =
        runBlocking {
            val preferences = InMemoryPreferences()
            preferences.values["custom-sdkman-home"] = "invalid\u0000path"
            val service = JvmSdkmanHomeConfigurationService(preferences) { null }
            assertEquals(null, service.configuredPath())
            assertEquals(
                Path.of("/fallback/home", ".sdkman"),
                service.resolveHome(environmentSdkmanDir = "bad\u0000env", userHome = "/fallback/home"),
            )
        }
}
