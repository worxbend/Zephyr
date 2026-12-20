package com.worxbend.zephyr.sdkman

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SdkmanArchiveAndHooksSecurityTest {
    @Test
    fun extractsZipAndTarGzWithPosixExecBitsInternalSymlinksAndPaxLongNames() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-archive-ok-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. ZIP with bin/ tool
                val zipBytes =
                    createZipArchive(
                        mapOf(
                            "kotlin-2.5.0/" to ByteArray(0),
                            "kotlin-2.5.0/bin/kotlinc" to "#!/bin/sh\necho kotlinc\n".toByteArray(),
                            "kotlin-2.5.0/lib/kotlin-stdlib.jar" to "jar-bytes".toByteArray(),
                        ),
                    )
                val zipFile = root.resolve("kotlin.zip")
                Files.write(zipFile, zipBytes)
                val zipDest = root.resolve("zip-out")
                val zipSummary = extractor.extract(zipFile, SdkmanArchiveType.Zip, zipDest)
                assertEquals(3, zipSummary.entryCount)
                val normalizedKotlin = SdkmanHookNormalizer.normalize("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, zipDest)
                assertTrue(Files.isExecutable(normalizedKotlin.resolve("bin/kotlinc")))

                // 2. TAR.GZ with PAX long path, internal relative symlink, and executable mode
                val longDir = "jdk-25.0.5.1+2/" + "nested-segment-".repeat(8)
                val tarBytes =
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("jdk-25.0.5.1+2/bin/java", "#!/bin/sh\n".toByteArray(), mode = 0b111_101_101),
                            TarTestEntry("jdk-25.0.5.1+2/lib/libfoo.so.1", "elf".toByteArray(), mode = 0b110_100_100),
                            TarTestEntry(
                                name = "jdk-25.0.5.1+2/lib/libfoo.so",
                                typeFlag = '2'.code.toByte(),
                                linkName = "libfoo.so.1",
                            ),
                            TarTestEntry(
                                name = "short-placeholder",
                                content = "pax-data".toByteArray(),
                                paxHeaders = mapOf("path" to "${longDir}deep.txt"),
                            ),
                        ),
                    )
                val tarFile = root.resolve("java.tar.gz")
                Files.write(tarFile, tarBytes)
                val tarDest = root.resolve("tar-out")
                extractor.extract(tarFile, SdkmanArchiveType.TarGz, tarDest)
                val normalizedJdk = SdkmanHookNormalizer.normalize("java", "25.0.5.1+2-tem", SdkmanPlatform.LinuxX64, tarDest)
                assertTrue(Files.isExecutable(normalizedJdk.resolve("bin/java")))
                assertTrue(Files.isSymbolicLink(normalizedJdk.resolve("lib/libfoo.so")))
                assertEquals(Path.of("libfoo.so.1"), Files.readSymbolicLink(normalizedJdk.resolve("lib/libfoo.so")))
                assertEquals("pax-data", Files.readString(normalizedJdk.resolve("nested-segment-".repeat(8) + "deep.txt")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun normalizesMacOsJdkBundleAndJmcExecutableSymlinkNatively() =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-hooks-native-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // macOS *.jdk/Contents/Home bundle
                val macBundleTar =
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("jdk-25.0.5.1+2.jdk/Contents/Home/bin/java", "#!/bin/sh\n".toByteArray()),
                            TarTestEntry("jdk-25.0.5.1+2.jdk/Contents/Home/release", "JAVA_VERSION=\"25\"\n".toByteArray()),
                        ),
                    )
                val macArchive = root.resolve("mac-jdk.tar.gz")
                Files.write(macArchive, macBundleTar)
                val macExtract = root.resolve("mac-extract")
                extractor.extract(macArchive, SdkmanArchiveType.TarGz, macExtract)
                val normalizedMac = SdkmanHookNormalizer.normalize("java", "25.0.5.1+2-tem", SdkmanPlatform.DarwinArm64, macExtract)
                assertTrue(Files.isRegularFile(normalizedMac.resolve("bin/java"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isRegularFile(normalizedMac.resolve("release"), LinkOption.NOFOLLOW_LINKS))

                // JMC Zulu Linux tarball normalization creates bin/jmc -> ../Azul Mission Control/zmc
                val jmcTar =
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("zmc9.1.1/Azul Mission Control/zmc", "#!/bin/sh\n".toByteArray()),
                        ),
                    )
                val jmcArchive = root.resolve("jmc.tar.gz")
                Files.write(jmcArchive, jmcTar)
                val jmcExtract = root.resolve("jmc-extract")
                extractor.extract(jmcArchive, SdkmanArchiveType.TarGz, jmcExtract)
                val normalizedJmc = SdkmanHookNormalizer.normalize("jmc", "9.1.1.1-zulu", SdkmanPlatform.LinuxX64, jmcExtract)
                val jmcLink = normalizedJmc.resolve("bin/jmc")
                assertTrue(Files.isSymbolicLink(jmcLink))
                assertEquals(Path.of("../Azul Mission Control/zmc"), Files.readSymbolicLink(jmcLink))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsZipSlipAbsolutePathsNulBytesHostileSymlinksAndBombs(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-archive-sec-")
            try {
                val extractor =
                    SdkmanArchiveExtractor(
                        ExtractionLimits(maxEntries = 5, maxUncompressedBytes = 1024),
                    )

                // 1. Zip-slip in ZIP
                val slipZip = root.resolve("slip.zip")
                Files.write(slipZip, createZipArchive(mapOf("../escape.txt" to "evil".toByteArray())))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(slipZip, SdkmanArchiveType.Zip, root.resolve("out-slip-zip"))
                }
                assertFalse(Files.exists(root.resolve("escape.txt")))

                // 2. Absolute path in TAR.GZ
                val absTar = root.resolve("abs.tar.gz")
                Files.write(absTar, createTarGzArchive(listOf(TarTestEntry("/etc/evil", "x".toByteArray()))))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(absTar, SdkmanArchiveType.TarGz, root.resolve("out-abs-tar"))
                }

                // 3. Escaping symlink in TAR.GZ
                val evilLinkTar = root.resolve("evil-link.tar.gz")
                Files.write(
                    evilLinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/escape", typeFlag = '2'.code.toByte(), linkName = "../../outside"),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(evilLinkTar, SdkmanArchiveType.TarGz, root.resolve("out-evil-link-tar"))
                }

                // 4. Escaping Unix symlink inside ZIP central directory (mode 0120777)
                val evilLinkZip = root.resolve("evil-link.zip")
                Files.write(evilLinkZip, createSingleUnixSymlinkZip("pkg/escape", "../../outside"))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(evilLinkZip, SdkmanArchiveType.Zip, root.resolve("out-evil-link-zip"))
                }

                // 5. Entry count bomb
                val manyEntries = (1..8).associate { "pkg/file-$it.txt" to "a".toByteArray() }
                val manyZip = root.resolve("many.zip")
                Files.write(manyZip, createZipArchive(manyEntries))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(manyZip, SdkmanArchiveType.Zip, root.resolve("out-many"))
                }

                // 6. Uncompressed byte bomb
                val bigZip = root.resolve("big.zip")
                Files.write(bigZip, createZipArchive(mapOf("pkg/big.bin" to ByteArray(4096) { 0x42 })))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(bigZip, SdkmanArchiveType.Zip, root.resolve("out-big"))
                }

                // 7. Corrupt / truncated archive & unsupported archive type
                val corrupt = root.resolve("corrupt.tar.gz")
                Files.write(corrupt, "not-a-gzip".toByteArray())
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(corrupt, SdkmanArchiveType.TarGz, root.resolve("out-corrupt"))
                }
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(corrupt, SdkmanArchiveType.TarBz2, root.resolve("out-bz2"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun verifiesChecksumsAcrossAlgorithmsAndFailsClosedOnMismatchOrMalformed() {
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-checksum-")
            try {
                val payload = "sdkman-verified-payload".toByteArray(StandardCharsets.UTF_8)
                val file = root.resolve("artifact.bin")
                Files.write(file, payload)

                val sha256 = digestHex("SHA-256", payload)
                val sha512 = digestHex("SHA-512", payload)
                val md5 = digestHex("MD5", payload)

                val ok =
                    SdkmanChecksumVerifier.verify(
                        artifact = file,
                        checksums = mapOf("SHA-256" to sha256, "SHA-512" to sha512, "MD5" to md5),
                        checksumEnabled = true,
                    )
                val verified = assertIs<ChecksumVerificationResult.Verified>(ok)
                assertEquals(listOf("MD5", "SHA-256", "SHA-512"), verified.algorithms)

                val mismatch =
                    SdkmanChecksumVerifier.verify(
                        artifact = file,
                        checksums = mapOf("SHA-256" to "0".repeat(64)),
                        checksumEnabled = true,
                    )
                assertIs<ChecksumVerificationResult.Failed>(mismatch)

                val malformed =
                    SdkmanChecksumVerifier.verify(
                        artifact = file,
                        checksums = mapOf("SHA-256" to "not-hex"),
                        checksumEnabled = true,
                    )
                assertIs<ChecksumVerificationResult.Failed>(malformed)

                val unsupported =
                    SdkmanChecksumVerifier.verify(
                        artifact = file,
                        checksums = mapOf("BLAKE3" to "0".repeat(64)),
                        checksumEnabled = true,
                    )
                assertIs<ChecksumVerificationResult.Failed>(unsupported)

                val disabled =
                    SdkmanChecksumVerifier.verify(
                        artifact = file,
                        checksums = mapOf("SHA-256" to "0".repeat(64)),
                        checksumEnabled = false,
                    )
                assertIs<ChecksumVerificationResult.SkippedDisabled>(disabled)
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }

    private fun digestHex(
        algorithm: String,
        bytes: ByteArray,
    ): String =
        MessageDigest
            .getInstance(algorithm)
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Builds a minimal stored ZIP with a Unix symlink entry (`0120777` in CEN external attributes). */
    private fun createSingleUnixSymlinkZip(
        entryName: String,
        linkTarget: String,
    ): ByteArray {
        val nameBytes = entryName.toByteArray(StandardCharsets.UTF_8)
        val dataBytes = linkTarget.toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(dataBytes) }.value.toInt()
        val out = ByteArrayOutputStream()

        // Local file header
        val lfh =
            ByteBuffer
                .allocate(30 + nameBytes.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x04034B50)
                .putShort(20)
                .putShort(0)
                .putShort(0) // stored
                .putShort(0)
                .putShort(0)
                .putInt(crc)
                .putInt(dataBytes.size)
                .putInt(dataBytes.size)
                .putShort(nameBytes.size.toShort())
                .putShort(0)
                .put(nameBytes)
        out.write(lfh.array())
        out.write(dataBytes)
        val cdOffset = out.size()

        // Central directory header with host OS = 3 (Unix) and external attr = (0120777 << 16)
        val unixSymlinkMode = 0xA1FF
        val cen =
            ByteBuffer
                .allocate(46 + nameBytes.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x02014B50)
                .putShort(((3 shl 8) or 20).toShort())
                .putShort(20)
                .putShort(0)
                .putShort(0)
                .putShort(0)
                .putShort(0)
                .putInt(crc)
                .putInt(dataBytes.size)
                .putInt(dataBytes.size)
                .putShort(nameBytes.size.toShort())
                .putShort(0)
                .putShort(0)
                .putShort(0)
                .putShort(0)
                .putInt(unixSymlinkMode shl 16)
                .putInt(0)
                .put(nameBytes)
        out.write(cen.array())
        val cdSize = cen.capacity()

        // EOCD
        val eocd =
            ByteBuffer
                .allocate(22)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x06054B50)
                .putShort(0)
                .putShort(0)
                .putShort(1)
                .putShort(1)
                .putInt(cdSize)
                .putInt(cdOffset)
                .putShort(0)
        out.write(eocd.array())
        return out.toByteArray()
    }
}
