package com.worxbend.zephyr.sdkman

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    @Test
    fun configStoreEnforcesOneMiBBoundOnLoadAndUpdateAndFallsBackSafely() {
        val root = sdkmanTestDirectory("sdkman-config-bounds-")
        try {
            val store = SdkmanConfigStore()

            // 1. Existing etc/config exceeding 1 MiB falls back to Default on load and throws on updateKeys.
            val oversizedHome = root.resolve("oversized-home")
            Files.createDirectories(oversizedHome.resolve("etc"))
            val oversizedConfig = oversizedHome.resolve("etc/config")
            val oversizedPayload =
                "sdkman_beta_channel=true\n" +
                    "# " +
                    "a".repeat(SdkmanConfigStore.MAX_CONFIG_FILE_BYTES.toInt()) +
                    "\n"
            Files.writeString(oversizedConfig, oversizedPayload)
            assertTrue(Files.size(oversizedConfig) > SdkmanConfigStore.MAX_CONFIG_FILE_BYTES)

            assertEquals(SdkmanConfig.Default, store.load(oversizedHome))
            assertFailsWith<IOException> {
                store.updateKeys(oversizedHome, mapOf("sdkman_debug_mode" to "true"))
            }
            assertEquals(oversizedPayload.toByteArray(StandardCharsets.UTF_8).size.toLong(), Files.size(oversizedConfig))

            // 2. Existing etc/config just under 1 MiB loads cleanly, but updateKeys pushing payload > 1 MiB fails closed.
            val nearLimitHome = root.resolve("near-limit-home")
            Files.createDirectories(nearLimitHome.resolve("etc"))
            val nearLimitConfig = nearLimitHome.resolve("etc/config")
            val header = "sdkman_beta_channel=true\n# "
            val paddingSize = (SdkmanConfigStore.MAX_CONFIG_FILE_BYTES - header.length - 32).toInt()
            val nearLimitPayload = header + "b".repeat(paddingSize) + "\n"
            Files.writeString(nearLimitConfig, nearLimitPayload)
            assertTrue(store.load(nearLimitHome).betaChannel)

            assertFailsWith<IOException> {
                store.updateKeys(nearLimitHome, mapOf("custom_overflow_key" to "x".repeat(128)))
            }
            assertEquals(nearLimitPayload, Files.readString(nearLimitConfig))

            // 3. Symlinked etc/ directory and symlinked etc/config fall back to Default on load.
            val outsideEtc = root.resolve("outside-etc")
            Files.createDirectories(outsideEtc)
            Files.writeString(outsideEtc.resolve("config"), "sdkman_beta_channel=true\n")

            val symlinkEtcHome = root.resolve("symlink-etc-home")
            Files.createDirectories(symlinkEtcHome)
            Files.createSymbolicLink(symlinkEtcHome.resolve("etc"), outsideEtc)
            assertEquals(SdkmanConfig.Default, store.load(symlinkEtcHome))

            val symlinkConfigHome = root.resolve("symlink-config-home")
            Files.createDirectories(symlinkConfigHome.resolve("etc"))
            Files.createSymbolicLink(symlinkConfigHome.resolve("etc/config"), outsideEtc.resolve("config"))
            assertEquals(SdkmanConfig.Default, store.load(symlinkConfigHome))

            // 4. sdkman_insecure_ssl=true is recorded as requested while preserving other settings.
            val insecureSslHome = root.resolve("insecure-ssl-home")
            Files.createDirectories(insecureSslHome.resolve("etc"))
            Files.writeString(
                insecureSslHome.resolve("etc/config"),
                "sdkman_insecure_ssl=true\nsdkman_debug_mode=true\n",
            )
            val insecureLoaded = store.load(insecureSslHome)
            assertTrue(insecureLoaded.insecureSslRequested)
            assertTrue(insecureLoaded.debugMode)

            // 5. Unreadable etc/config (directory at config path, and unreadable regular file when POSIX enforces it) falls back.
            val dirAsConfigHome = root.resolve("dir-as-config-home")
            Files.createDirectories(dirAsConfigHome.resolve("etc/config"))
            assertEquals(SdkmanConfig.Default, store.load(dirAsConfigHome))

            val unreadableHome = root.resolve("unreadable-config-home")
            Files.createDirectories(unreadableHome.resolve("etc"))
            val unreadableFile = unreadableHome.resolve("etc/config")
            Files.writeString(unreadableFile, "sdkman_beta_channel=true\n")
            try {
                Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("---------"))
                if (!Files.isReadable(unreadableFile)) {
                    assertEquals(SdkmanConfig.Default, store.load(unreadableHome))
                }
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystems are still covered by the directory-at-config-path check above.
            } finally {
                runCatching {
                    Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("rw-------"))
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun detectFromHostFromCodeOrNullAndIsLinuxCoverAllSupportedPlatformsAndAliases() {
        data class HostDetectionCase(
            val osName: String,
            val osArch: String,
            val rosetta2Compatible: Boolean,
            val expected: SdkmanPlatform,
        )

        val hostCases =
            listOf(
                HostDetectionCase("Linux", "amd64", false, SdkmanPlatform.LinuxX64),
                HostDetectionCase("Linux", "x86_64", false, SdkmanPlatform.LinuxX64),
                HostDetectionCase("Linux", "aarch64", false, SdkmanPlatform.LinuxArm64),
                HostDetectionCase("Linux", "arm64", false, SdkmanPlatform.LinuxArm64),
                HostDetectionCase("Linux", "i386", false, SdkmanPlatform.LinuxX32),
                HostDetectionCase("Linux", "i686", false, SdkmanPlatform.LinuxX32),
                HostDetectionCase("Linux", "x86", false, SdkmanPlatform.LinuxX32),
                HostDetectionCase("Linux", "arm", false, SdkmanPlatform.LinuxArm32Hf),
                HostDetectionCase("Linux", "armv6l", false, SdkmanPlatform.LinuxArm32Hf),
                HostDetectionCase("Linux", "armv7l", false, SdkmanPlatform.LinuxArm32Hf),
                HostDetectionCase("Linux", "armv8l", false, SdkmanPlatform.LinuxArm32Hf),
                HostDetectionCase("Linux", "riscv64", false, SdkmanPlatform.Exotic),
                HostDetectionCase("Mac OS X", "aarch64", false, SdkmanPlatform.DarwinArm64),
                HostDetectionCase("Mac OS X", "arm64", false, SdkmanPlatform.DarwinArm64),
                HostDetectionCase("Mac OS X", "aarch64", true, SdkmanPlatform.DarwinX64),
                HostDetectionCase("Darwin", "arm64", true, SdkmanPlatform.DarwinX64),
                HostDetectionCase("Mac OS X", "x86_64", false, SdkmanPlatform.DarwinX64),
                HostDetectionCase("Mac OS X", "amd64", false, SdkmanPlatform.DarwinX64),
                HostDetectionCase("Mac OS X", "ppc64", false, SdkmanPlatform.DarwinX64),
                HostDetectionCase("Windows 11", "amd64", false, SdkmanPlatform.WindowsX64),
                HostDetectionCase("Windows 10", "x86_64", false, SdkmanPlatform.WindowsX64),
                HostDetectionCase("Windows 11", "aarch64", false, SdkmanPlatform.Exotic),
                HostDetectionCase("Windows 10", "x86", false, SdkmanPlatform.Exotic),
                HostDetectionCase("FreeBSD", "amd64", false, SdkmanPlatform.Exotic),
                HostDetectionCase("", "", false, SdkmanPlatform.Exotic),
            )
        hostCases.forEach { case ->
            assertEquals(
                case.expected,
                SdkmanPlatform.detectFromHost(
                    osName = case.osName,
                    osArch = case.osArch,
                    rosetta2Compatible = case.rosetta2Compatible,
                ),
                "detectFromHost(${case.osName}, ${case.osArch}, rosetta2=${case.rosetta2Compatible})",
            )
        }

        val codeCases =
            listOf(
                "linuxx64" to SdkmanPlatform.LinuxX64,
                "LINUXARM64" to SdkmanPlatform.LinuxArm64,
                " linuxx32 " to SdkmanPlatform.LinuxX32,
                "linuxarm32hf" to SdkmanPlatform.LinuxArm32Hf,
                "linuxarm32sf" to SdkmanPlatform.LinuxArm32Sf,
                "darwinx64" to SdkmanPlatform.DarwinX64,
                "darwinarm64" to SdkmanPlatform.DarwinArm64,
                "windowsx64" to SdkmanPlatform.WindowsX64,
                "exotic" to SdkmanPlatform.Exotic,
                "linux" to SdkmanPlatform.LinuxX64,
                "linux64" to SdkmanPlatform.LinuxX64,
                "darwin" to SdkmanPlatform.DarwinX64,
                "cygwin_nt-10.0" to SdkmanPlatform.WindowsX64,
                "mingw64_nt-10.0" to SdkmanPlatform.WindowsX64,
                "msys_nt-10.0" to SdkmanPlatform.WindowsX64,
            )
        codeCases.forEach { (code, expected) ->
            assertEquals(expected, SdkmanPlatform.fromCodeOrNull(code), "fromCodeOrNull($code)")
        }
        listOf("", "   ", "solaris", "freebsd", "unknown").forEach { invalid ->
            assertNull(SdkmanPlatform.fromCodeOrNull(invalid), "Expected null for $invalid")
        }

        val expectedLinuxPlatforms =
            setOf(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.LinuxArm64,
                SdkmanPlatform.LinuxX32,
                SdkmanPlatform.LinuxArm32Hf,
                SdkmanPlatform.LinuxArm32Sf,
            )
        SdkmanPlatform.entries.forEach { platform ->
            assertEquals(
                platform in expectedLinuxPlatforms,
                platform.isLinux,
                "Unexpected isLinux for $platform",
            )
        }
    }

    @Test
    fun enforcesExactMaxBytesOnPlatformOverrideAndConfigStore() {
        val root = sdkmanTestDirectory("sdkman-exact-max-bytes-")
        try {
            // 1. var/platform: exact 128 bytes accepted, 129 bytes rejected
            val exactPlatformHome = root.resolve("exact-platform")
            Files.createDirectories(exactPlatformHome.resolve("var"))
            val exactPlatformToken = "darwinarm64"
            val exactPlatformPayload =
                exactPlatformToken + " ".repeat((SdkmanPlatform.MAX_PLATFORM_FILE_BYTES - exactPlatformToken.length).toInt())
            assertEquals(SdkmanPlatform.MAX_PLATFORM_FILE_BYTES, exactPlatformPayload.toByteArray(StandardCharsets.UTF_8).size.toLong())
            Files.writeString(exactPlatformHome.resolve("var/platform"), exactPlatformPayload)
            assertEquals(
                SdkmanPlatform.DarwinArm64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = exactPlatformHome,
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )

            val overPlatformPayload = exactPlatformPayload + " "
            assertEquals(SdkmanPlatform.MAX_PLATFORM_FILE_BYTES + 1L, overPlatformPayload.toByteArray(StandardCharsets.UTF_8).size.toLong())
            Files.writeString(exactPlatformHome.resolve("var/platform"), overPlatformPayload)
            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(
                    sdkmanHome = exactPlatformHome,
                    osName = "Linux",
                    osArch = "amd64",
                ),
            )

            // 2. etc/config: exact 1 MiB accepted on load and updateKeys, 1 MiB + 1 byte rejected on load and updateKeys
            val store = SdkmanConfigStore()
            val exactConfigHome = root.resolve("exact-config")
            Files.createDirectories(exactConfigHome.resolve("etc"))
            val exactConfigFile = exactConfigHome.resolve("etc/config")
            val prefix = "sdkman_beta_channel=true\n# "
            val exactPadding = (SdkmanConfigStore.MAX_CONFIG_FILE_BYTES - prefix.length - 1).toInt()
            val exactConfigPayload = prefix + "x".repeat(exactPadding) + "\n"
            assertEquals(
                SdkmanConfigStore.MAX_CONFIG_FILE_BYTES,
                exactConfigPayload.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            )
            Files.writeString(exactConfigFile, exactConfigPayload)
            assertTrue(store.load(exactConfigHome).betaChannel)

            // Updating an existing value to same byte length keeps exact 1 MiB and succeeds
            store.updateKeys(exactConfigHome, mapOf("sdkman_beta_channel" to "true"))
            assertEquals(SdkmanConfigStore.MAX_CONFIG_FILE_BYTES, Files.size(exactConfigFile))

            // Updating to 1 MiB + 1 byte fails closed without mutating file
            assertFailsWith<IOException> {
                store.updateKeys(exactConfigHome, mapOf("sdkman_beta_channel" to "false"))
            }
            assertEquals(exactConfigPayload, Files.readString(exactConfigFile))

            // File already at 1 MiB + 1 byte falls back to Default on load and throws on updateKeys
            val overConfigPayload = exactConfigPayload + "\n"
            assertEquals(
                SdkmanConfigStore.MAX_CONFIG_FILE_BYTES + 1L,
                overConfigPayload.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            )
            Files.writeString(exactConfigFile, overConfigPayload)
            assertEquals(SdkmanConfig.Default, store.load(exactConfigHome))
            assertFailsWith<IOException> {
                store.updateKeys(exactConfigHome, mapOf("sdkman_beta_channel" to "true"))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkedSdkmanHomeAndAncestorAndControlCharactersInConfigUpdates() {
        val root = sdkmanTestDirectory("sdkman-home-symlink-controls-")
        try {
            val store = SdkmanConfigStore()

            // 1. Direct symlinked sdkmanHome must be rejected on read (fallback) and write (IOException).
            val realHome = root.resolve("real-home")
            Files.createDirectories(realHome.resolve("var"))
            Files.createDirectories(realHome.resolve("etc"))
            Files.writeString(realHome.resolve("var/platform"), "windowsx64\n")
            val originalRealConfig = "sdkman_beta_channel=true\n"
            Files.writeString(realHome.resolve("etc/config"), originalRealConfig)

            val directSymlinkHome = root.resolve("symlink-home")
            Files.createSymbolicLink(directSymlinkHome, realHome)

            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(directSymlinkHome, osName = "Linux", osArch = "amd64"),
            )
            assertEquals(SdkmanConfig.Default, store.load(directSymlinkHome))
            assertFailsWith<IOException> {
                store.updateKeys(directSymlinkHome, mapOf("sdkman_debug_mode" to "true"))
            }
            assertEquals(originalRealConfig, Files.readString(realHome.resolve("etc/config")))

            // 2. Symlinked ancestor directory containing a real sdkmanHome must also be rejected.
            val realParent = root.resolve("real-parent")
            val nestedRealHome = realParent.resolve("nested-home")
            Files.createDirectories(nestedRealHome.resolve("var"))
            Files.createDirectories(nestedRealHome.resolve("etc"))
            Files.writeString(nestedRealHome.resolve("var/platform"), "darwinarm64\n")
            val originalNestedConfig = "sdkman_auto_env=true\n"
            Files.writeString(nestedRealHome.resolve("etc/config"), originalNestedConfig)

            val symlinkParent = root.resolve("symlink-parent")
            Files.createSymbolicLink(symlinkParent, realParent)
            val nestedViaSymlinkAncestor = symlinkParent.resolve("nested-home")

            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(nestedViaSymlinkAncestor, osName = "Linux", osArch = "amd64"),
            )
            assertEquals(SdkmanConfig.Default, store.load(nestedViaSymlinkAncestor))
            assertFailsWith<IOException> {
                store.updateKeys(nestedViaSymlinkAncestor, mapOf("sdkman_debug_mode" to "true"))
            }
            assertEquals(originalNestedConfig, Files.readString(nestedRealHome.resolve("etc/config")))

            // 3. Regular file as sdkmanHome falls back on read and throws IOException on updateKeys.
            val fileAsHome = root.resolve("file-home")
            Files.writeString(fileAsHome, "not-a-dir")
            assertEquals(
                SdkmanPlatform.LinuxX64,
                SdkmanPlatform.resolveForHome(fileAsHome, osName = "Linux", osArch = "amd64"),
            )
            assertEquals(SdkmanConfig.Default, store.load(fileAsHome))
            assertFailsWith<IOException> {
                store.updateKeys(fileAsHome, mapOf("sdkman_debug_mode" to "true"))
            }

            // 4. ESC, DEL, C0, and C1 control characters are rejected in both config keys and values.
            val controlChars =
                listOf(
                    '\u0000', // NUL
                    '\u0007', // BEL
                    '\t', // TAB
                    '\u001B', // ESC
                    '\u007F', // DEL
                    '\u0085', // C1 NEL
                    '\u009B', // C1 CSI
                )
            controlChars.forEach { control ->
                assertFailsWith<IllegalArgumentException>(
                    "Expected config key with control char U+${control.code.toString(16)} to be rejected",
                ) {
                    store.updateKeys(realHome, mapOf("sdkman_debug${control}mode" to "true"))
                }
                assertFailsWith<IllegalArgumentException>(
                    "Expected config value with control char U+${control.code.toString(16)} to be rejected",
                ) {
                    store.updateKeys(realHome, mapOf("sdkman_debug_mode" to "true${control}tail"))
                }
            }
            assertEquals(originalRealConfig, Files.readString(realHome.resolve("etc/config")))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
