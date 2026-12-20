package com.worxbend.zephyr.sdkman

import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SdkmanConfigAndPlatformTest {
    @Test
    fun platformOverrideRejectsSymlinkedVarDirectorySymlinkedFileAndOversizedPayloads() {
        val root = sdkmanTestDirectory("sdkman-platform-safety-")
        try {
            // Valid override works and honors rosetta2 compatibility on macOS ARM64.
            val validHome = root.resolve("valid-home")
            Files.createDirectories(validHome.resolve("var"))
            Files.writeString(validHome.resolve("var/platform"), "darwinarm64\n")
            assertEquals(
                SdkmanPlatform.DarwinArm64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = validHome,
                    config = SdkmanConfig(rosetta2Compatible = false),
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )
            assertEquals(
                SdkmanPlatform.DarwinX64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = validHome,
                    config = SdkmanConfig(rosetta2Compatible = true),
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )

            // Symlinked var/ directory must be ignored and fall back to host detection.
            val outsideVar = root.resolve("outside-var")
            Files.createDirectories(outsideVar)
            Files.writeString(outsideVar.resolve("platform"), "windowsx64\n")
            val symlinkVarHome = root.resolve("symlink-var-home")
            Files.createDirectories(symlinkVarHome)
            Files.createSymbolicLink(symlinkVarHome.resolve("var"), outsideVar)
            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = symlinkVarHome,
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )

            // Symlinked var/platform file must be ignored and fall back to host detection.
            val symlinkFileHome = root.resolve("symlink-file-home")
            Files.createDirectories(symlinkFileHome.resolve("var"))
            Files.createSymbolicLink(symlinkFileHome.resolve("var/platform"), outsideVar.resolve("platform"))
            assertEquals(
                SdkmanPlatform.LinuxArm64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = symlinkFileHome,
                    osName = "Linux",
                    osArch = "aarch64",
                ),
            )

            // Oversized var/platform file (> 128 bytes) must be ignored.
            val oversizedHome = root.resolve("oversized-home")
            Files.createDirectories(oversizedHome.resolve("var"))
            Files.writeString(oversizedHome.resolve("var/platform"), "windowsx64" + " ".repeat(200))
            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = oversizedHome,
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )

            // Invalid platform token falls back to host detection.
            val invalidTokenHome = root.resolve("invalid-token-home")
            Files.createDirectories(invalidTokenHome.resolve("var"))
            Files.writeString(invalidTokenHome.resolve("var/platform"), "not-a-platform\n")
            assertEquals(
                SdkmanPlatform.DarwinX64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = invalidTokenHome,
                    osName = "Mac OS X",
                    osArch = "x86_64",
                ),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun configStoreUpdatesDuplicateKeysDeterministicallyAndRejectsInjectionCharacters() {
        val root = sdkmanTestDirectory("sdkman-config-safety-")
        try {
            val home = root.resolve("sdkman")
            Files.createDirectories(home.resolve("etc"))
            Files.writeString(
                home.resolve("etc/config"),
                """
                # Leading comment
                sdkman_checksum_enable=true
                custom_user_flag=keep-me
                sdkman_checksum_enable=false
                sdkman_debug_mode=false
                sdkman_checksum_enable=false
                """.trimIndent() + "\n",
            )

            val store = SdkmanConfigStore()
            // Before update, last-write-wins sees false.
            assertFalse(store.load(home).checksumEnable)

            // Updating a duplicated key updates once and omits duplicate occurrences.
            store.updateKeys(
                home,
                mapOf(
                    "sdkman_checksum_enable" to "true",
                    "sdkman_beta_channel" to "true",
                ),
            )
            val content = Files.readString(home.resolve("etc/config"))
            val checksumLines = content.lines().filter { it.trim().startsWith("sdkman_checksum_enable=") }
            assertEquals(listOf("sdkman_checksum_enable=true"), checksumLines)
            assertTrue("# Leading comment" in content)
            assertTrue("custom_user_flag=keep-me" in content)
            assertTrue("sdkman_debug_mode=false" in content)
            assertTrue("sdkman_beta_channel=true" in content)

            val reloaded = store.load(home)
            assertTrue(reloaded.checksumEnable)
            assertTrue(reloaded.betaChannel)
            assertEquals("keep-me", reloaded.rawValues["custom_user_flag"])

            // Reject keys/values with CR, LF, NUL, or '=' in keys.
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("sdkman_debug_mode\nsdkman_insecure_ssl" to "true"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("sdkman_debug_mode\r" to "true"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("sdkman_debug_mode=true" to "false"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("sdkman_debug_mode" to "false\nsdkman_insecure_ssl=true"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("sdkman_debug_mode" to "false\rsdkman_insecure_ssl=true"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("   " to "true"))
            }
            assertFailsWith<IllegalArgumentException> {
                store.updateKeys(home, mapOf("#comment_key" to "true"))
            }

            // Reject writing into symlinked etc/ directory.
            val outsideEtc = root.resolve("outside-etc")
            Files.createDirectories(outsideEtc)
            val symlinkHome = root.resolve("symlink-etc-home")
            Files.createDirectories(symlinkHome)
            Files.createSymbolicLink(symlinkHome.resolve("etc"), outsideEtc)
            assertFailsWith<IOException> {
                store.updateKeys(symlinkHome, mapOf("sdkman_debug_mode" to "true"))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
