package com.worxbend.zephyr.sdkman

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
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
                assertTrue(Files.isExecutable(normalizedJmc.resolve("Azul Mission Control/zmc")))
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
    fun rejectsForwardReverseAndCyclicChainedSymlinksInTarAndZip(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-symlink-chains-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Forward chained symlink escape in TAR:
                // a/b/c/link1 -> ../.. (resolves to a, inside root)
                // a/b/c/link2 -> link1/../.. (lexicographically a/b, but OS follows link1 -> a -> .. -> root -> .. -> ESCAPE!)
                val forwardTar = root.resolve("forward-chain.tar.gz")
                Files.write(
                    forwardTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("a/b/c/link1", typeFlag = '2'.code.toByte(), linkName = "../.."),
                            TarTestEntry("a/b/c/link2", typeFlag = '2'.code.toByte(), linkName = "link1/../.."),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(forwardTar, SdkmanArchiveType.TarGz, root.resolve("out-forward-tar"))
                }

                // 2. Reverse-order chained symlink escape in TAR (link2 extracted BEFORE link1 exists)
                val reverseTar = root.resolve("reverse-chain.tar.gz")
                Files.write(
                    reverseTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("a/b/c/link2", typeFlag = '2'.code.toByte(), linkName = "link1/../.."),
                            TarTestEntry("a/b/c/link1", typeFlag = '2'.code.toByte(), linkName = "../.."),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(reverseTar, SdkmanArchiveType.TarGz, root.resolve("out-reverse-tar"))
                }

                // 3. Reverse-order chained symlink escape in ZIP
                val reverseZip = root.resolve("reverse-chain.zip")
                Files.write(
                    reverseZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "a/b/c/link2",
                                data = "link1/../..".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0xA1FF,
                            ),
                            RawZipEntry(
                                name = "a/b/c/link1",
                                data = "../..".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0xA1FF,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(reverseZip, SdkmanArchiveType.Zip, root.resolve("out-reverse-zip"))
                }

                // 4. Cyclic symlinks rejected by hop limit
                val cyclicTar = root.resolve("cyclic.tar.gz")
                Files.write(
                    cyclicTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/a", typeFlag = '2'.code.toByte(), linkName = "b"),
                            TarTestEntry("pkg/b", typeFlag = '2'.code.toByte(), linkName = "a"),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(cyclicTar, SdkmanArchiveType.TarGz, root.resolve("out-cyclic-tar"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun enforcesTarHardlinkSafetyAndAllowsValidInternalHardlinks(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-hardlink-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Valid TAR hardlink to previously extracted regular file inside root
                val validTar = root.resolve("valid-hardlink.tar.gz")
                Files.write(
                    validTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/bin/tool", "binary-payload".toByteArray(), mode = 0b111_101_101),
                            TarTestEntry("pkg/bin/tool-alias", typeFlag = '1'.code.toByte(), linkName = "pkg/bin/tool"),
                        ),
                    ),
                )
                val validOut = root.resolve("out-valid")
                extractor.extract(validTar, SdkmanArchiveType.TarGz, validOut)
                assertEquals("binary-payload", Files.readString(validOut.resolve("pkg/bin/tool-alias")))
                assertTrue(Files.isSameFile(validOut.resolve("pkg/bin/tool"), validOut.resolve("pkg/bin/tool-alias")))

                // 2. Reject TAR hardlink through symlink parent
                val throughSymlinkTar = root.resolve("hardlink-through-symlink.tar.gz")
                Files.write(
                    throughSymlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/real/secret.txt", "secret".toByteArray()),
                            TarTestEntry("pkg/linkdir", typeFlag = '2'.code.toByte(), linkName = "real"),
                            TarTestEntry("pkg/stolen.txt", typeFlag = '1'.code.toByte(), linkName = "pkg/linkdir/secret.txt"),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(throughSymlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-through-symlink"))
                }

                // 3. Reject TAR hardlink targeting a directory
                val dirHardlinkTar = root.resolve("hardlink-dir.tar.gz")
                Files.write(
                    dirHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/dir/", typeFlag = '5'.code.toByte()),
                            TarTestEntry("pkg/dirlink", typeFlag = '1'.code.toByte(), linkName = "pkg/dir"),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(dirHardlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-dir-hardlink"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsRootDotNonDirectoryEntriesAndNulBytePathsInZipAndTar(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-dot-nul-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. TAR symlink entry named "." and "./."
                for (dotName in listOf(".", "./", "./.")) {
                    val dotSymlinkTar = root.resolve("dot-symlink-${dotName.hashCode()}.tar.gz")
                    Files.write(
                        dotSymlinkTar,
                        createTarGzArchive(
                            listOf(
                                TarTestEntry(dotName, typeFlag = '2'.code.toByte(), linkName = "sub"),
                                TarTestEntry("sub/file.txt", "ok".toByteArray()),
                            ),
                        ),
                    )
                    assertFailsWith<SdkmanArchiveException> {
                        extractor.extract(dotSymlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-tar-dot-${dotName.hashCode()}"))
                    }
                }

                // 2. ZIP symlink entry named "." and "./."
                for (dotName in listOf(".", "./.")) {
                    val dotSymlinkZip = root.resolve("dot-symlink-${dotName.hashCode()}.zip")
                    Files.write(
                        dotSymlinkZip,
                        createRawZip(
                            listOf(
                                RawZipEntry(
                                    name = dotName,
                                    data = "sub".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 3,
                                    unixMode = 0xA1FF,
                                ),
                                RawZipEntry(
                                    name = "sub/file.txt",
                                    data = "ok".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                ),
                            ),
                        ),
                    )
                    assertFailsWith<SdkmanArchiveException> {
                        extractor.extract(dotSymlinkZip, SdkmanArchiveType.Zip, root.resolve("out-zip-dot-${dotName.hashCode()}"))
                    }
                }

                // 3. Valid directory entry named "./" in TAR and ZIP is skipped cleanly
                val validDotDirTar = root.resolve("valid-dot-dir.tar.gz")
                Files.write(
                    validDotDirTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("./", typeFlag = '5'.code.toByte()),
                            TarTestEntry("pkg/ok.txt", "ok".toByteArray()),
                        ),
                    ),
                )
                val validDotOut = root.resolve("out-valid-dot-tar")
                extractor.extract(validDotDirTar, SdkmanArchiveType.TarGz, validDotOut)
                assertEquals("ok", Files.readString(validDotOut.resolve("pkg/ok.txt")))

                // 4. NUL byte in ZIP entry path
                val nulZip = root.resolve("nul.zip")
                Files.write(
                    nulZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                nameBytes = "pkg/evil\u0000.txt".toByteArray(StandardCharsets.UTF_8),
                                data = "boom".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(nulZip, SdkmanArchiveType.Zip, root.resolve("out-nul-zip"))
                }

                // 5. NUL byte in TAR PAX path
                val nulTar = root.resolve("nul.tar.gz")
                Files.write(
                    nulTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry(
                                name = "placeholder",
                                content = "boom".toByteArray(),
                                paxHeaders = mapOf("path" to "pkg/evil\u0000.txt"),
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(nulTar, SdkmanArchiveType.TarGz, root.resolve("out-nul-tar"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsPostUnwrapContentsHomeSymlinkEscapeAndSymlinkedContentsDir(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-macos-bundle-sec-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Post-unwrap Contents/Home symlink escape:
                // Valid inside extractDir (resolves to extractDir/jdk-25.jdk/secret),
                // but ESCAPES promoted root jdk-25.jdk/Contents/Home!
                val escapeAfterUnwrapTar = root.resolve("post-unwrap-escape.tar.gz")
                Files.write(
                    escapeAfterUnwrapTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("jdk-25.jdk/secret", "outside-home".toByteArray()),
                            TarTestEntry("jdk-25.jdk/Contents/Home/bin/java", "#!/bin/sh\n".toByteArray()),
                            TarTestEntry(
                                name = "jdk-25.jdk/Contents/Home/lib/escape",
                                typeFlag = '2'.code.toByte(),
                                linkName = "../../../secret",
                            ),
                        ),
                    ),
                )
                val extractDir = root.resolve("post-unwrap-extract")
                extractor.extract(escapeAfterUnwrapTar, SdkmanArchiveType.TarGz, extractDir)
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, extractDir)
                }

                // 2. Symlinked Contents directory inside *.jdk/Contents/Home pointing outside staging root
                val outside = root.resolve("outside-bundle")
                Files.createDirectories(outside.resolve("Home/bin"))
                Files.writeString(outside.resolve("Home/bin/java"), "#!/bin/sh\n")

                val symlinkContentsRoot = root.resolve("symlink-contents-extract")
                val jdkDir = symlinkContentsRoot.resolve("evil.jdk")
                Files.createDirectories(jdkDir)
                Files.createSymbolicLink(jdkDir.resolve("Contents"), outside)
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, symlinkContentsRoot)
                }

                // 3. Symlinked Contents directory pointing to an internal sibling inside evil.jdk is NOT unwrapped
                val internalContentsRoot = root.resolve("internal-symlink-contents-extract")
                val internalJdk = internalContentsRoot.resolve("fake.jdk")
                Files.createDirectories(internalJdk.resolve("real_contents/Home/bin"))
                Files.writeString(internalJdk.resolve("real_contents/Home/bin/java"), "#!/bin/sh\n")
                Files.createSymbolicLink(internalJdk.resolve("Contents"), Path.of("real_contents"))
                val normalizedInternal =
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, internalContentsRoot)
                assertEquals(internalJdk.toRealPath(), normalizedInternal)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsTarMetadataAndUnknownTypeFlagBombsAndBase256Overflow(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-tar-bombs-")
            try {
                // 1. Metadata header ('x') bomb exceeds bounded total header limit
                val metaBombTar = root.resolve("meta-bomb.tar.gz")
                Files.write(
                    metaBombTar,
                    createRawTarGz { gzip ->
                        val paxPayload = buildRawPaxRecord("comment", "x".toByteArray())
                        repeat(25) { idx ->
                            gzip.write(
                                buildRawTarHeader(name = "PaxHeaders/$idx", size = paxPayload.size.toLong(), typeFlag = 'x'.code.toByte()),
                            )
                            gzip.write(paxPayload)
                            writeRawTarPadding(gzip, paxPayload.size.toLong())
                        }
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                val tightHeaderExtractor = SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 5, maxUncompressedBytes = 1024 * 1024))
                assertFailsWith<SdkmanArchiveException> {
                    tightHeaderExtractor.extract(metaBombTar, SdkmanArchiveType.TarGz, root.resolve("out-meta-bomb"))
                }

                // 2. Unknown typeFlag ('V') large payload bomb charged against maxUncompressedBytes
                val unknownBombTar = root.resolve("unknown-bomb.tar.gz")
                Files.write(
                    unknownBombTar,
                    createRawTarGz { gzip ->
                        val skippedPayload = ByteArray(4096) { 0x55 }
                        gzip.write(buildRawTarHeader(name = "VOL", size = skippedPayload.size.toLong(), typeFlag = 'V'.code.toByte()))
                        gzip.write(skippedPayload)
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                val tightBytesExtractor = SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 100, maxUncompressedBytes = 2048))
                assertFailsWith<SdkmanArchiveException> {
                    tightBytesExtractor.extract(unknownBombTar, SdkmanArchiveType.TarGz, root.resolve("out-unknown-bomb"))
                }

                // 3. Global PAX key count cap
                val globalPaxBombTar = root.resolve("global-pax-bomb.tar.gz")
                Files.write(
                    globalPaxBombTar,
                    createRawTarGz { gzip ->
                        val payloadOut = ByteArrayOutputStream()
                        for (i in 0 until 300) {
                            payloadOut.write(buildRawPaxRecord("custom.key.$i", "v".toByteArray()))
                        }
                        val payload = payloadOut.toByteArray()
                        gzip.write(
                            buildRawTarHeader(name = "pax_global_header", size = payload.size.toLong(), typeFlag = 'g'.code.toByte()),
                        )
                        gzip.write(payload)
                        writeRawTarPadding(gzip, payload.size.toLong())
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanArchiveExtractor().extract(globalPaxBombTar, SdkmanArchiveType.TarGz, root.resolve("out-global-pax-bomb"))
                }

                // 4. Malformed PAX size value is rejected (not silently ignored)
                val malformedPaxSizeTar = root.resolve("bad-pax-size.tar.gz")
                Files.write(
                    malformedPaxSizeTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry(
                                name = "pkg/file.txt",
                                content = "abc".toByteArray(),
                                paxHeaders = mapOf("size" to "not-a-number"),
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanArchiveExtractor().extract(malformedPaxSizeTar, SdkmanArchiveType.TarGz, root.resolve("out-bad-pax-size"))
                }

                // 5. 12-byte GNU base-256 size overflowing signed 64-bit Long (2^64 + 4) is rejected
                val base256OverflowTar = root.resolve("base256-overflow.tar.gz")
                Files.write(
                    base256OverflowTar,
                    createRawTarGz { gzip ->
                        val overflowSizeBytes =
                            byteArrayOf(
                                0x80.toByte(),
                                0x00,
                                0x00,
                                0x01,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x04,
                            )
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/overflow.bin",
                                rawSizeField = overflowSizeBytes,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                        gzip.write("1234".toByteArray())
                        writeRawTarPadding(gzip, 4L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanArchiveExtractor().extract(base256OverflowTar, SdkmanArchiveType.TarGz, root.resolve("out-base256-overflow"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun parsesBinaryXattrPaxGlobalPaxSizeWithXAndGnuOldGnuHeaders(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-tar-compat-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Binary xattr PAX record (invalid UTF-8 bytes) preceding `path` record
                val binaryXattrTar = root.resolve("binary-xattr.tar.gz")
                Files.write(
                    binaryXattrTar,
                    createRawTarGz { gzip ->
                        val paxOut = ByteArrayOutputStream()
                        paxOut.write(
                            buildRawPaxRecord(
                                "LIBARCHIVE.xattr.com.apple.quarantine",
                                byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0xC0.toByte(), 0x01, 0x02),
                            ),
                        )
                        paxOut.write(buildRawPaxRecord("path", "pkg/bin/real-name.txt".toByteArray(StandardCharsets.UTF_8)))
                        val paxPayload = paxOut.toByteArray()
                        gzip.write(
                            buildRawTarHeader(name = "PaxHeaders/entry", size = paxPayload.size.toLong(), typeFlag = 'x'.code.toByte()),
                        )
                        gzip.write(paxPayload)
                        writeRawTarPadding(gzip, paxPayload.size.toLong())

                        val content = "binary-xattr-ok".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader(name = "placeholder", size = content.size.toLong(), typeFlag = '0'.code.toByte()))
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())
                    },
                )
                val xattrOut = root.resolve("out-binary-xattr")
                extractor.extract(binaryXattrTar, SdkmanArchiveType.TarGz, xattrOut)
                assertEquals("binary-xattr-ok", Files.readString(xattrOut.resolve("pkg/bin/real-name.txt")))
                assertFalse(Files.exists(xattrOut.resolve("placeholder")))

                // 2. Global PAX `size` followed by per-entry `'x'` header (must read `'x'` using rawSize, NOT global PAX `size`,
                //    and honor empty `size=\n` deletion in `'x'`)
                val globalSizeTar = root.resolve("global-pax-size.tar.gz")
                Files.write(
                    globalSizeTar,
                    createRawTarGz { gzip ->
                        val globalPayload = buildRawPaxRecord("size", "99999".toByteArray(StandardCharsets.US_ASCII))
                        gzip.write(
                            buildRawTarHeader(name = "pax_global_header", size = globalPayload.size.toLong(), typeFlag = 'g'.code.toByte()),
                        )
                        gzip.write(globalPayload)
                        writeRawTarPadding(gzip, globalPayload.size.toLong())

                        val xOut = ByteArrayOutputStream()
                        xOut.write(buildRawPaxRecord("size", ByteArray(0))) // deletion: fall back to rawSize
                        xOut.write(buildRawPaxRecord("path", "pkg/after-global-size.txt".toByteArray(StandardCharsets.UTF_8)))
                        val xPayload = xOut.toByteArray()
                        gzip.write(buildRawTarHeader(name = "PaxHeaders/f", size = xPayload.size.toLong(), typeFlag = 'x'.code.toByte()))
                        gzip.write(xPayload)
                        writeRawTarPadding(gzip, xPayload.size.toLong())

                        val content = "hello-global-pax".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader(name = "ignored", size = content.size.toLong(), typeFlag = '0'.code.toByte()))
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())
                    },
                )
                val globalOut = root.resolve("out-global-pax-size")
                extractor.extract(globalSizeTar, SdkmanArchiveType.TarGz, globalOut)
                assertEquals("hello-global-pax", Files.readString(globalOut.resolve("pkg/after-global-size.txt")))

                // 3. GNU oldgnu header (`magic = "ustar "`) with atime/ctime bytes at offset 345..499
                //    must NOT prepend offset 345..499 as a USTAR prefix
                val oldGnuTar = root.resolve("oldgnu.tar.gz")
                Files.write(
                    oldGnuTar,
                    createRawTarGz { gzip ->
                        val content = "oldgnu-content".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/oldgnu-file.txt",
                                size = content.size.toLong(),
                                typeFlag = '0'.code.toByte(),
                                magic = "ustar ",
                                version = " \u0000",
                                prefixField = "14521000000",
                            ),
                        )
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())
                    },
                )
                val oldGnuOut = root.resolve("out-oldgnu")
                extractor.extract(oldGnuTar, SdkmanArchiveType.TarGz, oldGnuOut)
                assertEquals("oldgnu-content", Files.readString(oldGnuOut.resolve("pkg/oldgnu-file.txt")))
                assertFalse(Files.exists(oldGnuOut.resolve("14521000000")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun extractsZip64WithUnixModesEocdCommentSignatureHostOs19AndRejectsDuplicatePaths(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip64-cd-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. ZIP64 archive with Unix executable (0100755) + internal symlink (0120777)
                val zip64File = root.resolve("archive64.zip")
                Files.write(
                    zip64File,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "tool-1.0/run-me",
                                    data = "#!/bin/sh\necho hi\n".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 3,
                                    unixMode = 0x81ED, // 0100755
                                ),
                                RawZipEntry(
                                    name = "tool-1.0/run-link",
                                    data = "run-me".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 3,
                                    unixMode = 0xA1FF, // 0120777
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                val zip64Out = root.resolve("out-zip64")
                extractor.extract(zip64File, SdkmanArchiveType.Zip, zip64Out)
                assertTrue(Files.isExecutable(zip64Out.resolve("tool-1.0/run-me")))
                assertTrue(Files.isSymbolicLink(zip64Out.resolve("tool-1.0/run-link")))
                assertEquals(Path.of("run-me"), Files.readSymbolicLink(zip64Out.resolve("tool-1.0/run-link")))

                // 2. ZIP with EOCD comment containing a fake PK\x05\x06 signature
                val fakeSignatureComment =
                    ByteArrayOutputStream()
                        .apply {
                            write("prefix-".toByteArray(StandardCharsets.US_ASCII))
                            write(byteArrayOf(0x50, 0x4B, 0x05, 0x06))
                            write(ByteArray(24) { 0x41 }) // length bytes won't match remaining comment length
                        }.toByteArray()
                val commentZip = root.resolve("eocd-comment.zip")
                Files.write(
                    commentZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/exec-tool",
                                    data = "#!/bin/sh\n".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 3,
                                    unixMode = 0x81ED,
                                ),
                            ),
                        eocdComment = fakeSignatureComment,
                    ),
                )
                val commentOut = root.resolve("out-eocd-comment")
                extractor.extract(commentZip, SdkmanArchiveType.Zip, commentOut)
                assertTrue(Files.isExecutable(commentOut.resolve("pkg/exec-tool")))

                // 3. ZIP with hostOs == 19 (macOS/Darwin) preserves executable & symlink modes
                val darwinZip = root.resolve("darwin-hostos19.zip")
                Files.write(
                    darwinZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "app/cli",
                                    data = "#!/bin/sh\n".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 19,
                                    unixMode = 0x81ED,
                                ),
                                RawZipEntry(
                                    name = "app/cli-link",
                                    data = "cli".toByteArray(StandardCharsets.UTF_8),
                                    hostOs = 19,
                                    unixMode = 0xA1FF,
                                ),
                            ),
                    ),
                )
                val darwinOut = root.resolve("out-darwin19")
                extractor.extract(darwinZip, SdkmanArchiveType.Zip, darwinOut)
                assertTrue(Files.isExecutable(darwinOut.resolve("app/cli")))
                assertTrue(Files.isSymbolicLink(darwinOut.resolve("app/cli-link")))
                assertEquals(Path.of("cli"), Files.readSymbolicLink(darwinOut.resolve("app/cli-link")))

                // 4. Reject duplicate normalized ZIP entry paths ("pkg/a.txt" and "./pkg/a.txt")
                val dupZip = root.resolve("dup-paths.zip")
                Files.write(
                    dupZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry("pkg/a.txt", "first".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                                RawZipEntry("./pkg/a.txt", "second".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                            ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(dupZip, SdkmanArchiveType.Zip, root.resolve("out-dup"))
                }

                // 5. Reject structurally corrupt Central Directory instead of silently ignoring Unix metadata
                val corruptCdBytes =
                    createRawZip(
                        listOf(RawZipEntry("pkg/ok.txt", "ok".toByteArray(), hostOs = 3, unixMode = 0x81ED)),
                    )
                // Flip a byte inside the CEN signature (0x50 0x4B 0x01 0x02) near the end of the archive
                val cenOffset = corruptCdBytes.size - 22 - (46 + "pkg/ok.txt".length)
                corruptCdBytes[cenOffset] = 0x00
                val corruptCdZip = root.resolve("corrupt-cd.zip")
                Files.write(corruptCdZip, corruptCdBytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(corruptCdZip, SdkmanArchiveType.Zip, root.resolve("out-corrupt-cd"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun normalizesNonZuluLinuxMacOsAndZipJmcBundlesAndRejectsCollisions(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-jmc-norm-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Non-Zulu Linux JMC tarball whose single top-level directory IS "JDK Mission Control"
                val linuxJmcTar = root.resolve("jmc-linux.tar.gz")
                Files.write(
                    linuxJmcTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("JDK Mission Control/jmc", "#!/bin/sh\n".toByteArray(), mode = 0b110_100_100),
                            TarTestEntry("JDK Mission Control/jmc.ini", "-vmargs\n".toByteArray(), mode = 0b110_100_100),
                        ),
                    ),
                )
                val linuxOut = root.resolve("jmc-linux-out")
                extractor.extract(linuxJmcTar, SdkmanArchiveType.TarGz, linuxOut)
                val normLinux = SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, linuxOut)
                assertEquals(linuxOut.toRealPath(), normLinux)
                assertEquals(Path.of("../JDK Mission Control/jmc"), Files.readSymbolicLink(normLinux.resolve("bin/jmc")))
                assertTrue(Files.isExecutable(normLinux.resolve("JDK Mission Control/jmc")))

                // 2. Non-Zulu macOS JMC tarball whose single top-level directory IS "JDK Mission Control.app"
                val macJmcTar = root.resolve("jmc-mac.tar.gz")
                Files.write(
                    macJmcTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("JDK Mission Control.app/Contents/MacOS/jmc", "#!/bin/sh\n".toByteArray(), mode = 0b110_100_100),
                            TarTestEntry("JDK Mission Control.app/Contents/Info.plist", "<plist/>".toByteArray(), mode = 0b110_100_100),
                        ),
                    ),
                )
                val macOut = root.resolve("jmc-mac-out")
                extractor.extract(macJmcTar, SdkmanArchiveType.TarGz, macOut)
                val normMac = SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.DarwinArm64, macOut)
                assertEquals(macOut.toRealPath(), normMac)
                assertEquals(
                    Path.of("../JDK Mission Control.app/Contents/MacOS/jmc"),
                    Files.readSymbolicLink(normMac.resolve("bin/jmc")),
                )
                assertTrue(Files.isExecutable(normMac.resolve("JDK Mission Control.app/Contents/MacOS/jmc")))

                // 3. Non-Zulu Linux JMC ZIP (no Unix exec bits in ZIP!) ensures executable POSIX bits & bin/jmc
                val zipJmc = root.resolve("jmc-linux.zip")
                Files.write(
                    zipJmc,
                    createZipArchive(
                        mapOf(
                            "JDK Mission Control/jmc" to "#!/bin/sh\necho jmc\n".toByteArray(),
                            "JDK Mission Control/configuration/config.ini" to "ok=true\n".toByteArray(),
                        ),
                    ),
                )
                val zipJmcOut = root.resolve("jmc-zip-out")
                extractor.extract(zipJmc, SdkmanArchiveType.Zip, zipJmcOut)
                val normZipJmc = SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, zipJmcOut)
                assertEquals(zipJmcOut.toRealPath(), normZipJmc)
                assertEquals(Path.of("../JDK Mission Control/jmc"), Files.readSymbolicLink(normZipJmc.resolve("bin/jmc")))
                assertTrue(Files.isExecutable(normZipJmc.resolve("JDK Mission Control/jmc")))

                // 4. Reject non-directory `bin` file collision in JMC archive
                val binCollisionRoot = root.resolve("jmc-bin-collision")
                Files.createDirectories(binCollisionRoot.resolve("JDK Mission Control"))
                Files.writeString(binCollisionRoot.resolve("JDK Mission Control/jmc"), "#!/bin/sh\n")
                Files.writeString(binCollisionRoot.resolve("bin"), "not-a-dir")
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, binCollisionRoot)
                }

                // 5. Reject symlinked JMC executable
                val symlinkExecRoot = root.resolve("jmc-symlink-exec")
                Files.createDirectories(symlinkExecRoot.resolve("JDK Mission Control"))
                Files.writeString(symlinkExecRoot.resolve("JDK Mission Control/real-jmc"), "#!/bin/sh\n")
                Files.createSymbolicLink(symlinkExecRoot.resolve("JDK Mission Control/jmc"), Path.of("real-jmc"))
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, symlinkExecRoot)
                }

                // 6. Reject symlinked JMC bundle ancestor directory
                val symlinkAncestorRoot = root.resolve("jmc-symlink-ancestor")
                Files.createDirectories(symlinkAncestorRoot.resolve("real-bundle"))
                Files.writeString(symlinkAncestorRoot.resolve("real-bundle/jmc"), "#!/bin/sh\n")
                Files.createSymbolicLink(symlinkAncestorRoot.resolve("JDK Mission Control"), Path.of("real-bundle"))
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, symlinkAncestorRoot)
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

    @Test
    fun rejectsPaxRecordLengthSignedOverflowAndSpecialTarTypesWhileSupportingContiguousFiles(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-tar-hardening-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. PAX 2-record signed 32-bit overflow: pos = 6, recordLen = 2147483647 -> pos + recordLen would wrap negative
                val paxOverflowTar = root.resolve("pax-overflow.tar.gz")
                Files.write(
                    paxOverflowTar,
                    createRawTarGz { gzip ->
                        val paxPayload = "6 a=b\n2147483647 x=y\n".toByteArray(StandardCharsets.US_ASCII)
                        gzip.write(
                            buildRawTarHeader(
                                name = "PaxHeaders/overflow",
                                size = paxPayload.size.toLong(),
                                typeFlag = 'x'.code.toByte(),
                            ),
                        )
                        gzip.write(paxPayload)
                        writeRawTarPadding(gzip, paxPayload.size.toLong())
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(paxOverflowTar, SdkmanArchiveType.TarGz, root.resolve("out-pax-overflow"))
                }

                // 2. Reject special/sparse/multi-volume/unknown TAR entry types ('3', '4', '6', 'S', 'M')
                for (badType in listOf('3', '4', '6', 'S', 'M')) {
                    val badTypeTar = root.resolve("tar-type-$badType.tar.gz")
                    Files.write(
                        badTypeTar,
                        createRawTarGz { gzip ->
                            gzip.write(
                                buildRawTarHeader(
                                    name = "pkg/special-$badType",
                                    size = 0L,
                                    typeFlag = badType.code.toByte(),
                                ),
                            )
                        },
                    )
                    assertFailsWith<SdkmanArchiveException>(
                        message = "Expected TAR entry type '$badType' to be rejected",
                    ) {
                        extractor.extract(badTypeTar, SdkmanArchiveType.TarGz, root.resolve("out-type-$badType"))
                    }
                }

                // 3. Support POSIX contiguous regular file ('7') and benign volume header ('V')
                val contiguousTar = root.resolve("contiguous.tar.gz")
                Files.write(
                    contiguousTar,
                    createRawTarGz { gzip ->
                        gzip.write(buildRawTarHeader(name = "VOLUME-1", size = 0L, typeFlag = 'V'.code.toByte()))
                        val content = "contiguous-payload".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/bin/tool",
                                size = content.size.toLong(),
                                typeFlag = '7'.code.toByte(),
                                mode = 0b111_101_101,
                            ),
                        )
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())
                    },
                )
                val contiguousOut = root.resolve("out-contiguous")
                val summary = extractor.extract(contiguousTar, SdkmanArchiveType.TarGz, contiguousOut)
                assertEquals(1, summary.entryCount)
                assertEquals("contiguous-payload", Files.readString(contiguousOut.resolve("pkg/bin/tool")))
                assertTrue(Files.isExecutable(contiguousOut.resolve("pkg/bin/tool")))

                // 4. InvalidPathException during TAR entry resolution wraps into SdkmanArchiveException
                val invalidPathTar = root.resolve("invalid-path.tar.gz")
                Files.write(
                    invalidPathTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/bad:name.txt", "data".toByteArray()),
                        ),
                    ),
                )
                val invalidPathExtractor =
                    SdkmanArchiveExtractor(
                        resolveSegment = { parent, segment ->
                            if (':' in segment) {
                                throw InvalidPathException(segment, "Illegal char <:>")
                            }
                            parent.resolve(segment)
                        },
                    )
                val wrapped =
                    assertFailsWith<SdkmanArchiveException> {
                        invalidPathExtractor.extract(invalidPathTar, SdkmanArchiveType.TarGz, root.resolve("out-invalid-path"))
                    }
                assertIs<InvalidPathException>(wrapped.cause)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun stripsGroupAndWorldWritePermissionsFromWorldWritableTarAndZipArchives(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-umask-strip-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. TAR.GZ with 0777 directory, 0777 executable, and 0666 regular file
                val tarFile = root.resolve("world-writable.tar.gz")
                Files.write(
                    tarFile,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/", typeFlag = '5'.code.toByte(), mode = 0b111_111_111),
                            TarTestEntry("pkg/run.sh", "#!/bin/sh\n".toByteArray(), mode = 0b111_111_111),
                            TarTestEntry("pkg/data.txt", "hello".toByteArray(), mode = 0b110_110_110),
                        ),
                    ),
                )
                val tarOut = root.resolve("tar-out")
                extractor.extract(tarFile, SdkmanArchiveType.TarGz, tarOut)

                // 2. ZIP with Unix 0777 directory, 0777 executable, and 0666 regular file
                val zipFile = root.resolve("world-writable.zip")
                Files.write(
                    zipFile,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/", ByteArray(0), hostOs = 3, unixMode = 0x41FF),
                            RawZipEntry("pkg/run.sh", "#!/bin/sh\n".toByteArray(), hostOs = 3, unixMode = 0x81FF),
                            RawZipEntry("pkg/data.txt", "hello".toByteArray(), hostOs = 3, unixMode = 0x81B6),
                        ),
                    ),
                )
                val zipOut = root.resolve("zip-out")
                extractor.extract(zipFile, SdkmanArchiveType.Zip, zipOut)

                for (outDir in listOf(tarOut, zipOut)) {
                    for (rel in listOf("pkg", "pkg/run.sh", "pkg/data.txt")) {
                        val perms =
                            runCatching { Files.getPosixFilePermissions(outDir.resolve(rel), LinkOption.NOFOLLOW_LINKS) }
                                .getOrNull()
                                ?: continue
                        assertFalse(PosixFilePermission.GROUP_WRITE in perms, "GROUP_WRITE must be stripped on $rel: $perms")
                        assertFalse(PosixFilePermission.OTHERS_WRITE in perms, "OTHERS_WRITE must be stripped on $rel: $perms")
                        assertTrue(PosixFilePermission.OWNER_READ in perms)
                        assertTrue(PosixFilePermission.OWNER_WRITE in perms)
                    }
                    val execPerms =
                        runCatching { Files.getPosixFilePermissions(outDir.resolve("pkg/run.sh"), LinkOption.NOFOLLOW_LINKS) }
                            .getOrNull()
                    if (execPerms != null) {
                        assertTrue(PosixFilePermission.OWNER_EXECUTE in execPerms)
                    }
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsEmptyUnnamedAndConflictingChecksumHeadersFailClosed(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-checksum-headers-")
            try {
                val payload = "sdkman-header-hardening".toByteArray(StandardCharsets.UTF_8)
                val file = root.resolve("artifact.bin")
                Files.write(file, payload)
                val sha256 = digestHex("SHA-256", payload)
                val otherSha256 = "0".repeat(64)

                // 1. Unnamed algorithm suffix (`X-Sdkman-Checksum-`) must fail closed, not fall through to SkippedNoneAdvertised
                val unnamed = SdkmanChecksumVerifier.extractChecksumHeaders(mapOf("X-Sdkman-Checksum-" to listOf(sha256)))
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, unnamed, checksumEnabled = true),
                )

                // 2. Blank header value (`X-Sdkman-Checksum-SHA-256:   `) or empty list must fail closed
                val blankVal = SdkmanChecksumVerifier.extractChecksumHeaders(mapOf("X-Sdkman-Checksum-SHA-256" to listOf("   ")))
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, blankVal, checksumEnabled = true),
                )
                val emptyList = SdkmanChecksumVerifier.extractChecksumHeaders(mapOf("X-Sdkman-Checksum-SHA-256" to emptyList()))
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, emptyList, checksumEnabled = true),
                )

                // 3. Conflicting duplicate values for the same header (even when first matches!) must fail closed
                val conflictingMulti =
                    SdkmanChecksumVerifier.extractChecksumHeaders(
                        mapOf("X-Sdkman-Checksum-SHA-256" to listOf(sha256, otherSha256)),
                    )
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, conflictingMulti, checksumEnabled = true),
                )

                // 4. Conflicting duplicate values across case-differing header names
                val conflictingCase =
                    SdkmanChecksumVerifier.extractChecksumHeaders(
                        mapOf(
                            "X-Sdkman-Checksum-SHA-256" to listOf(sha256),
                            "x-sdkman-checksum-sha-256" to listOf(otherSha256),
                        ),
                    )
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, conflictingCase, checksumEnabled = true),
                )

                // 5. Conflicting duplicate values across alias algorithm names (`SHA-256` vs `SHA256`)
                val conflictingAlias =
                    SdkmanChecksumVerifier.extractChecksumHeaders(
                        mapOf(
                            "X-Sdkman-Checksum-SHA-256" to listOf(sha256),
                            "X-Sdkman-Checksum-SHA256" to listOf(otherSha256),
                        ),
                    )
                assertIs<ChecksumVerificationResult.Failed>(
                    SdkmanChecksumVerifier.verify(file, conflictingAlias, checksumEnabled = true),
                )

                // 6. Identical duplicate values (case-insensitive) still verify cleanly
                val matchingDup =
                    SdkmanChecksumVerifier.extractChecksumHeaders(
                        mapOf("X-Sdkman-Checksum-SHA-256" to listOf(sha256, sha256.uppercase())),
                    )
                assertIs<ChecksumVerificationResult.Verified>(
                    SdkmanChecksumVerifier.verify(file, matchingDup, checksumEnabled = true),
                )

                // 7. When checksumEnabled is false, malformed/conflicting headers still yield SkippedDisabled
                assertIs<ChecksumVerificationResult.SkippedDisabled>(
                    SdkmanChecksumVerifier.verify(file, conflictingMulti, checksumEnabled = false),
                )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun verifiesGzipTrailerCrcIsizeTruncationAndBoundsTrailingPaddingAfterZeroBlock(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-gzip-trailer-")
            try {
                val extractor = SdkmanArchiveExtractor()
                val validBytes =
                    createTarGzArchive(
                        listOf(TarTestEntry("pkg/hello.txt", "hello-gzip".toByteArray(StandardCharsets.UTF_8))),
                    )

                // 1. Corrupt GZIP CRC32 (last 8..5 bytes from end)
                val badCrcBytes = validBytes.copyOf()
                badCrcBytes[badCrcBytes.size - 8] = (badCrcBytes[badCrcBytes.size - 8].toInt() xor 0x01).toByte()
                val badCrcFile = root.resolve("bad-crc.tar.gz")
                Files.write(badCrcFile, badCrcBytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badCrcFile, SdkmanArchiveType.TarGz, root.resolve("out-bad-crc"))
                }

                // 2. Corrupt GZIP ISIZE (last 4 bytes)
                val badIsizeBytes = validBytes.copyOf()
                badIsizeBytes[badIsizeBytes.size - 1] = (badIsizeBytes[badIsizeBytes.size - 1].toInt() xor 0x01).toByte()
                val badIsizeFile = root.resolve("bad-isize.tar.gz")
                Files.write(badIsizeFile, badIsizeBytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badIsizeFile, SdkmanArchiveType.TarGz, root.resolve("out-bad-isize"))
                }

                // 3. Mid-trailer truncation after zero block (drop final 3 bytes of 8-byte GZIP trailer)
                val truncatedTrailerFile = root.resolve("truncated-trailer.tar.gz")
                Files.write(truncatedTrailerFile, validBytes.copyOf(validBytes.size - 3))
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(truncatedTrailerFile, SdkmanArchiveType.TarGz, root.resolve("out-trunc-trailer"))
                }

                // 4. Trailing gzip bomb after zero block bounded by maxUncompressedBytes
                val trailingBombFile = root.resolve("trailing-bomb.tar.gz")
                Files.write(
                    trailingBombFile,
                    createRawTarGz { gzip ->
                        val content = "ok".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = content.size.toLong()))
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())
                        // 16 KiB of extra trailing zero padding after EOF blocks
                        gzip.write(ByteArray(16 * 1024))
                    },
                )
                val tightExtractor = SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 10, maxUncompressedBytes = 4096))
                assertFailsWith<SdkmanArchiveException> {
                    tightExtractor.extract(trailingBombFile, SdkmanArchiveType.TarGz, root.resolve("out-trailing-bomb"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun verifiesZipCrc32AndSizeForStoredAndDeflatedFilesAndSymlinks(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip-crc-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Bit-flipped STORED regular file (CRC mismatch)
                val badStoredFile = root.resolve("bad-stored-file.zip")
                Files.write(
                    badStoredFile,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/data.txt",
                                data = "hello-stored-world".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                corruptStoredPayloadByteIndex = 3,
                            ),
                        ),
                    ),
                )
                val outBadStored = root.resolve("out-bad-stored")
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badStoredFile, SdkmanArchiveType.Zip, outBadStored)
                }
                assertFalse(Files.exists(outBadStored.resolve("pkg/data.txt"), LinkOption.NOFOLLOW_LINKS))

                // 2. DEFLATED regular file with bad CRC32 header (Inflater alone would not reject it)
                val badDeflatedFile = root.resolve("bad-deflated-file.zip")
                Files.write(
                    badDeflatedFile,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/deflated.txt",
                                data = "hello-deflated-world-repeated-repeated".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                deflated = true,
                                crcOverride = 0x12345678,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badDeflatedFile, SdkmanArchiveType.Zip, root.resolve("out-bad-deflated"))
                }

                // 3. Bit-flipped STORED symlink
                val badStoredSymlink = root.resolve("bad-stored-symlink.zip")
                Files.write(
                    badStoredSymlink,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/target.txt",
                                data = "ok".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                            ),
                            RawZipEntry(
                                name = "pkg/link",
                                data = "target.txt".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0xA1FF,
                                corruptStoredPayloadByteIndex = 0,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badStoredSymlink, SdkmanArchiveType.Zip, root.resolve("out-bad-stored-symlink"))
                }

                // 4. DEFLATED symlink with bad CRC32
                val badDeflatedSymlink = root.resolve("bad-deflated-symlink.zip")
                Files.write(
                    badDeflatedSymlink,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/target.txt",
                                data = "ok".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                            ),
                            RawZipEntry(
                                name = "pkg/link",
                                data = "target.txt".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0xA1FF,
                                deflated = true,
                                crcOverride = 0x0BADCAFE,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badDeflatedSymlink, SdkmanArchiveType.Zip, root.resolve("out-bad-deflated-symlink"))
                }

                // 5. DEFLATED regular file with wrong declared uncompressed size (size mismatch)
                val badSizeZip = root.resolve("bad-size.zip")
                Files.write(
                    badSizeZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/sized.txt",
                                data = "exact-payload".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                deflated = true,
                                uncompressedSizeOverride = 999,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badSizeZip, SdkmanArchiveType.Zip, root.resolve("out-bad-size"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun boundsPerEntryPaxHeadersAndSupportsV7TarDirsAndRejectsSelfHardlinks(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-pax-v7-hardlink-")
            try {
                val extractor = SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 100, maxUncompressedBytes = 1024 * 1024))

                // 1. Consecutive 'x' PAX headers exceeding MAX_CONSECUTIVE_TAR_META_HEADERS (16) even with high maxEntries
                val consecutivePaxTar = root.resolve("consecutive-pax.tar.gz")
                Files.write(
                    consecutivePaxTar,
                    createRawTarGz { gzip ->
                        val paxPayload = buildRawPaxRecord("comment", "noise".toByteArray())
                        repeat(17) { idx ->
                            gzip.write(
                                buildRawTarHeader(name = "PaxHeaders/$idx", size = paxPayload.size.toLong(), typeFlag = 'x'.code.toByte()),
                            )
                            gzip.write(paxPayload)
                            writeRawTarPadding(gzip, paxPayload.size.toLong())
                        }
                        gzip.write(buildRawTarHeader(name = "pkg/a.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(consecutivePaxTar, SdkmanArchiveType.TarGz, root.resolve("out-consecutive-pax"))
                }

                // 2. Per-entry 'x' PAX exceeding total-byte budget (> 64 KiB across two 'x' headers for path + linkpath)
                val hugeNextPaxTar = root.resolve("huge-next-pax.tar.gz")
                Files.write(
                    hugeNextPaxTar,
                    createRawTarGz { gzip ->
                        val bigPath = buildRawPaxRecord("path", ("pkg/" + "a".repeat(40_000)).toByteArray(StandardCharsets.UTF_8))
                        val bigLink = buildRawPaxRecord("linkpath", ("pkg/" + "b".repeat(40_000)).toByteArray(StandardCharsets.UTF_8))
                        for ((idx, payload) in listOf(bigPath, bigLink).withIndex()) {
                            gzip.write(
                                buildRawTarHeader(name = "PaxHeaders/$idx", size = payload.size.toLong(), typeFlag = 'x'.code.toByte()),
                            )
                            gzip.write(payload)
                            writeRawTarPadding(gzip, payload.size.toLong())
                        }
                        gzip.write(buildRawTarHeader(name = "pkg/placeholder", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('a'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(hugeNextPaxTar, SdkmanArchiveType.TarGz, root.resolve("out-huge-next-pax"))
                }

                // 3. Consecutive metadata counter resets on non-metadata entries (20 entries each with 1 'x' header succeeds)
                val resetCounterTar = root.resolve("reset-counter.tar.gz")
                Files.write(
                    resetCounterTar,
                    createTarGzArchive(
                        (1..20).map { i ->
                            TarTestEntry(
                                name = "placeholder-$i",
                                content = "v$i".toByteArray(StandardCharsets.UTF_8),
                                paxHeaders = mapOf("path" to "pkg/file-$i.txt", "comment" to "ignored-$i"),
                            )
                        },
                    ),
                )
                val resetOut = root.resolve("out-reset-counter")
                val resetSummary = extractor.extract(resetCounterTar, SdkmanArchiveType.TarGz, resetOut)
                assertEquals(20, resetSummary.entryCount)
                assertEquals("v20", Files.readString(resetOut.resolve("pkg/file-20.txt")))

                // 4. V7 TAR directories (typeFlag == '\u0000' and '0' with trailing '/' and size == 0)
                val v7DirTar = root.resolve("v7-dirs.tar.gz")
                Files.write(
                    v7DirTar,
                    createRawTarGz { gzip ->
                        // Root entry "./" encoded as V7 typeFlag '\u0000'
                        gzip.write(buildRawTarHeader(name = "./", size = 0L, typeFlag = 0))
                        // Nested V7 directories with '\u0000' and '0'
                        gzip.write(buildRawTarHeader(name = "pkg/", size = 0L, typeFlag = 0))
                        gzip.write(buildRawTarHeader(name = "pkg/bin/", size = 0L, typeFlag = '0'.code.toByte()))
                        val script = "#!/bin/sh\necho v7\n".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader(name = "pkg/bin/tool", size = script.size.toLong(), typeFlag = 0))
                        gzip.write(script)
                        writeRawTarPadding(gzip, script.size.toLong())
                    },
                )
                val v7Out = root.resolve("out-v7-dirs")
                val v7Summary = extractor.extract(v7DirTar, SdkmanArchiveType.TarGz, v7Out)
                assertEquals(3, v7Summary.entryCount)
                assertTrue(Files.isDirectory(v7Out.resolve("pkg/bin"), LinkOption.NOFOLLOW_LINKS))
                assertEquals("#!/bin/sh\necho v7\n", Files.readString(v7Out.resolve("pkg/bin/tool")))

                // 5. TAR self-hardlink rejected without deleting the original file
                val selfHardlinkTar = root.resolve("self-hardlink.tar.gz")
                Files.write(
                    selfHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/bin/tool", "preserve-me".toByteArray(StandardCharsets.UTF_8)),
                            TarTestEntry("./pkg/bin/tool", typeFlag = '1'.code.toByte(), linkName = "pkg/bin/tool"),
                        ),
                    ),
                )
                val selfHardlinkOut = root.resolve("out-self-hardlink")
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(selfHardlinkTar, SdkmanArchiveType.TarGz, selfHardlinkOut)
                }
                assertEquals("preserve-me", Files.readString(selfHardlinkOut.resolve("pkg/bin/tool")))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsZipDifferentialEmptyAndStructuralCorruptionAndTarMalformedFields(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-r10-04-")
            try {
                val extractor =
                    SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 5, maxUncompressedBytes = 2048, maxSymlinkTargetLength = 16))

                // 1. ZIP Central Directory vs Local File Header filename differential
                val diffZip = root.resolve("lfh-cen-diff.zip")
                Files.write(
                    diffZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                nameBytes = "pkg/safe.txt".toByteArray(StandardCharsets.UTF_8),
                                lfhNameBytes = "../evil.txt".toByteArray(StandardCharsets.UTF_8),
                                data = "payload".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                            ),
                        ),
                    ),
                )
                assertArchiveRejected("ZIP Local File Header filename does not match Central Directory") {
                    extractor.extract(diffZip, SdkmanArchiveType.Zip, root.resolve("out-lfh-diff"))
                }

                // 2. Empty ZIP (0 entries EOCD)
                val emptyZip = root.resolve("empty.zip")
                Files.write(emptyZip, createRawZip(emptyList()))
                assertArchiveRejected("ZIP archive is empty.") {
                    extractor.extract(emptyZip, SdkmanArchiveType.Zip, root.resolve("out-empty-zip"))
                }

                // 3. ZIP symlink exceeding maxSymlinkTargetLength
                val longSymlinkZip = root.resolve("long-symlink.zip")
                Files.write(longSymlinkZip, createSingleUnixSymlinkZip("pkg/link", "a/b/c/d/e/f/target-too-long"))
                assertArchiveRejected("ZIP symlink target exceeded maximum length") {
                    extractor.extract(longSymlinkZip, SdkmanArchiveType.Zip, root.resolve("out-long-symlink"))
                }

                // 4. ZIP symlink exceeding remaining maxUncompressedBytes budget
                val budgetSymlinkExtractor =
                    SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 10, maxUncompressedBytes = 8, maxSymlinkTargetLength = 100))
                val budgetSymlinkZip = root.resolve("budget-symlink.zip")
                Files.write(budgetSymlinkZip, createSingleUnixSymlinkZip("pkg/link", "subdir/target.txt"))
                assertArchiveRejected("Archive exceeded maximum uncompressed size limit") {
                    budgetSymlinkExtractor.extract(budgetSymlinkZip, SdkmanArchiveType.Zip, root.resolve("out-budget-symlink"))
                }

                // 5. Symlink colliding with an existing directory
                val symlinkCollideDirZip = root.resolve("symlink-dir-collision.zip")
                Files.write(
                    symlinkCollideDirZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/sub/file.txt", "ok".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4),
                            RawZipEntry("pkg/sub", "file.txt".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0xA1FF),
                        ),
                    ),
                )
                assertArchiveRejected("Archive symlink entry collides with directory") {
                    extractor.extract(symlinkCollideDirZip, SdkmanArchiveType.Zip, root.resolve("out-symlink-dir-collision"))
                }

                // 6. Symlink targeting "." (current directory) is allowed only if not colliding; symlink AT "." fails (tested above),
                //    while a file symlink pointing to "." that collides with directory or root symlink is rejected.
                val rootSymlinkTar = root.resolve("root-symlink-dot.tar.gz")
                Files.write(
                    rootSymlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/existing/", typeFlag = '5'.code.toByte()),
                            TarTestEntry("pkg/existing", typeFlag = '2'.code.toByte(), linkName = "."),
                        ),
                    ),
                )
                assertArchiveRejected("Archive symlink entry collides with directory") {
                    extractor.extract(rootSymlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-symlink-collide-dir-tar"))
                }

                // 7. Corrupt EOCD (file smaller than 22 bytes & missing EOCD signature)
                val tinyZip = root.resolve("tiny.zip")
                Files.write(tinyZip, ByteArray(10))
                assertArchiveRejected("file is smaller than EOCD record") {
                    extractor.extract(tinyZip, SdkmanArchiveType.Zip, root.resolve("out-tiny-zip"))
                }
                val noEocdZip = root.resolve("no-eocd.zip")
                Files.write(noEocdZip, ByteArray(64) { 0x41 })
                assertArchiveRejected("End of Central Directory not found") {
                    extractor.extract(noEocdZip, SdkmanArchiveType.Zip, root.resolve("out-no-eocd"))
                }

                // 8. ZIP64 sentinel without ZIP64 EOCD Locator
                val missingLocatorZip = root.resolve("missing-zip64-locator.zip")
                val missingLocatorBytes =
                    createRawZip(listOf(RawZipEntry("pkg/a.txt", "ok".toByteArray(), hostOs = 3, unixMode = 0x81A4)))
                // Set totalEntries32 in EOCD to 0xFFFF without a ZIP64 locator
                val eocdPos = missingLocatorBytes.size - 22
                missingLocatorBytes[eocdPos + 10] = 0xFF.toByte()
                missingLocatorBytes[eocdPos + 11] = 0xFF.toByte()
                Files.write(missingLocatorZip, missingLocatorBytes)
                assertArchiveRejected("ZIP64 sentinel values present without a valid ZIP64 EOCD Locator.") {
                    extractor.extract(missingLocatorZip, SdkmanArchiveType.Zip, root.resolve("out-missing-locator"))
                }

                // 9. ZIP64 multi-disk archive rejected (totalDisks = 2 in ZIP64 locator)
                val multiDiskZip64 = root.resolve("multidisk-zip64.zip")
                val zip64Base =
                    createRawZip(
                        listOf(RawZipEntry("pkg/a.txt", "ok".toByteArray(), hostOs = 3, unixMode = 0x81A4)),
                        useZip64 = true,
                    )
                val locatorPos = zip64Base.size - 22 - 20
                val multiDiskBytes = zip64Base.copyOf()
                ByteBuffer.wrap(multiDiskBytes).order(ByteOrder.LITTLE_ENDIAN).putInt(locatorPos + 16, 2)
                Files.write(multiDiskZip64, multiDiskBytes)
                assertArchiveRejected("Multi-disk ZIP64 archive is not supported.") {
                    extractor.extract(multiDiskZip64, SdkmanArchiveType.Zip, root.resolve("out-multidisk-z64"))
                }

                // 10. ZIP64 corrupt EOCD signature & corrupt CD bounds
                val badZ64SigZip = root.resolve("bad-z64-sig.zip")
                val badZ64SigBytes = zip64Base.copyOf()
                val z64EocdPos = locatorPos - 56
                badZ64SigBytes[z64EocdPos] = 0x00
                Files.write(badZ64SigZip, badZ64SigBytes)
                assertArchiveRejected("Corrupt ZIP64 EOCD signature.") {
                    extractor.extract(badZ64SigZip, SdkmanArchiveType.Zip, root.resolve("out-bad-z64-sig"))
                }

                val badCdBoundsZip = root.resolve("bad-cd-bounds.zip")
                val badCdBoundsBytes = zip64Base.copyOf()
                ByteBuffer.wrap(badCdBoundsBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(z64EocdPos + 40, 999_999L)
                Files.write(badCdBoundsZip, badCdBoundsBytes)
                assertArchiveRejected("Corrupt ZIP Central Directory bounds.") {
                    extractor.extract(badCdBoundsZip, SdkmanArchiveType.Zip, root.resolve("out-bad-cd-bounds"))
                }

                // 11. TAR malformed octal size & negative PAX size
                val badOctalTar = root.resolve("bad-octal.tar.gz")
                Files.write(
                    badOctalTar,
                    createRawTarGz { gzip ->
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/bad-octal.txt",
                                rawSizeField = "00000000089\u0000".toByteArray(StandardCharsets.US_ASCII),
                            ),
                        )
                    },
                )
                assertArchiveRejected("Malformed octal number in TAR header") {
                    extractor.extract(badOctalTar, SdkmanArchiveType.TarGz, root.resolve("out-bad-octal"))
                }

                val negativePaxSizeTar = root.resolve("neg-pax-size.tar.gz")
                Files.write(
                    negativePaxSizeTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry(
                                name = "pkg/neg.txt",
                                content = "abc".toByteArray(StandardCharsets.UTF_8),
                                paxHeaders = mapOf("size" to "-5"),
                            ),
                        ),
                    ),
                )
                assertArchiveRejected("Malformed PAX size value: -5") {
                    extractor.extract(negativePaxSizeTar, SdkmanArchiveType.TarGz, root.resolve("out-neg-pax-size"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsDualCenLocposSplitBrainZip64AndValidatesZip64LocalHeaderOffsetExtraFields(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip64-hardening-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. 32-bit locpos > 0 dual-CEN ZIP (prepended bytes shift actual offsets so cdOffset + cdSize < eocdFileOffset)
                val innerZip =
                    createRawZip(
                        listOf(RawZipEntry("pkg/a.txt", "inner".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4)),
                    )
                val decoyPrefix =
                    createRawZip(
                        listOf(RawZipEntry("pkg/decoy.txt", "decoy".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4)),
                    )
                val dualCenZip = root.resolve("dual-cen-locpos.zip")
                Files.write(dualCenZip, decoyPrefix + innerZip)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(dualCenZip, SdkmanArchiveType.Zip, root.resolve("out-dual-cen"))
                }

                // 2. 32-bit CD/EOCD overlap (cdSize32 extends past eocdFileOffset)
                val overlapBytes = innerZip.copyOf()
                val innerEocdPos = overlapBytes.size - 22
                val origCdSize = ByteBuffer.wrap(overlapBytes).order(ByteOrder.LITTLE_ENDIAN).getInt(innerEocdPos + 12)
                ByteBuffer.wrap(overlapBytes).order(ByteOrder.LITTLE_ENDIAN).putInt(innerEocdPos + 12, origCdSize + 4)
                val overlapZip = root.resolve("cd-eocd-overlap.zip")
                Files.write(overlapZip, overlapBytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(overlapZip, SdkmanArchiveType.Zip, root.resolve("out-overlap"))
                }

                // 3. Valid ZIP64 with non-sentinel 32-bit EOCD fields that agree with 64-bit ZIP64 EOCD succeeds
                val agreeingZip64Bytes =
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry("pkg/agree.txt", "agree".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4),
                            ),
                        useZip64 = true,
                        useZip64EocdSentinels = false,
                    )
                val agreeingZip64 = root.resolve("zip64-agree.zip")
                Files.write(agreeingZip64, agreeingZip64Bytes)
                val agreeOut = root.resolve("out-zip64-agree")
                extractor.extract(agreeingZip64, SdkmanArchiveType.Zip, agreeOut)
                assertEquals("agree", Files.readString(agreeOut.resolve("pkg/agree.txt")))

                // 4. Split-brain 32-bit / ZIP64 EOCD: each non-sentinel 32-bit field disagreeing with 64-bit counterpart is rejected
                val eocdPos = agreeingZip64Bytes.size - 22
                val splitBrainMutations: List<Pair<String, (ByteBuffer) -> Unit>> =
                    listOf(
                        "diskNumber" to { buf -> buf.putShort(eocdPos + 4, 1) },
                        "cdStartDisk" to { buf -> buf.putShort(eocdPos + 6, 1) },
                        "entriesOnDisk32" to { buf -> buf.putShort(eocdPos + 8, 2) },
                        "totalEntries32" to { buf -> buf.putShort(eocdPos + 10, 2) },
                        "cdSize32" to { buf -> buf.putInt(eocdPos + 12, buf.getInt(eocdPos + 12) - 1) },
                        "cdOffset32" to { buf -> buf.putInt(eocdPos + 16, 0) },
                    )
                for ((fieldName, mutate) in splitBrainMutations) {
                    val mutated = agreeingZip64Bytes.copyOf()
                    mutate(ByteBuffer.wrap(mutated).order(ByteOrder.LITTLE_ENDIAN))
                    val splitZip = root.resolve("split-$fieldName.zip")
                    Files.write(splitZip, mutated)
                    assertFailsWith<SdkmanArchiveException>("Expected split-brain $fieldName to be rejected") {
                        extractor.extract(splitZip, SdkmanArchiveType.Zip, root.resolve("out-split-$fieldName"))
                    }
                }

                // 5. ZIP64 EOCD recordSize gap (zip64EocdOffset + 12 + recordSize != locatorOffset)
                val gapZ64Bytes =
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry("pkg/gap.txt", "gap".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4),
                            ),
                        useZip64 = true,
                        zip64EocdToLocatorGap = 16,
                    )
                val gapZ64Zip = root.resolve("zip64-record-gap.zip")
                Files.write(gapZ64Zip, gapZ64Bytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(gapZ64Zip, SdkmanArchiveType.Zip, root.resolve("out-zip64-record-gap"))
                }

                // 6. ZIP64 CD-to-EOCD gap (cdOffset + cdSize < zip64EocdOffset)
                val cdGapZ64Bytes =
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry("pkg/cdgap.txt", "cdgap".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4),
                            ),
                        useZip64 = true,
                        cdToEocdGap = 16,
                    )
                val cdGapZ64Zip = root.resolve("zip64-cd-gap.zip")
                Files.write(cdGapZ64Zip, cdGapZ64Bytes)
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(cdGapZ64Zip, SdkmanArchiveType.Zip, root.resolve("out-zip64-cd-gap"))
                }

                // 7. ZIP64 localHeaderOffset32 = 0xFFFFFFFF with valid 0x0001 extra (without size sentinels)
                val payload = "zip64-extra-ok".toByteArray(StandardCharsets.UTF_8)
                val offsetOnlyExtra =
                    ByteBuffer
                        .allocate(12)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x0001)
                        .putShort(8)
                        .putLong(0L)
                        .array()
                val z64OffsetOnlyZip = root.resolve("z64-offset-only.zip")
                Files.write(
                    z64OffsetOnlyZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/offset-only.txt",
                                    data = payload,
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                    cenLocalHeaderOffsetOverride = -1,
                                    cenExtra = offsetOnlyExtra,
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                val z64OffsetOnlyOut = root.resolve("out-z64-offset-only")
                extractor.extract(z64OffsetOnlyZip, SdkmanArchiveType.Zip, z64OffsetOnlyOut)
                assertEquals("zip64-extra-ok", Files.readString(z64OffsetOnlyOut.resolve("pkg/offset-only.txt")))

                // 8. ZIP64 localHeaderOffset32 = 0xFFFFFFFF WITH 64-bit size sentinels AND preceding non-ZIP64 extra header (0x5455)
                val precedingExtra =
                    ByteBuffer
                        .allocate(9)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x5455)
                        .putShort(5)
                        .put(1)
                        .putInt(1_700_000_000)
                        .array()
                val fullZ64Extra =
                    ByteBuffer
                        .allocate(28)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x0001)
                        .putShort(24)
                        .putLong(payload.size.toLong())
                        .putLong(payload.size.toLong())
                        .putLong(0L)
                        .array()
                val z64FullExtraZip = root.resolve("z64-full-extra.zip")
                Files.write(
                    z64FullExtraZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/full-extra.txt",
                                    data = payload,
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                    cenCompressedSizeOverride = -1,
                                    cenUncompressedSizeOverride = -1,
                                    cenLocalHeaderOffsetOverride = -1,
                                    cenExtra = precedingExtra + fullZ64Extra,
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                val z64FullExtraOut = root.resolve("out-z64-full-extra")
                extractor.extract(z64FullExtraZip, SdkmanArchiveType.Zip, z64FullExtraOut)
                assertEquals("zip64-extra-ok", Files.readString(z64FullExtraOut.resolve("pkg/full-extra.txt")))

                // 9. Truncated 0x0001 extra field (only 4 bytes instead of 8 for localHeaderOffset)
                val truncatedZ64PayloadExtra =
                    ByteBuffer
                        .allocate(8)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x0001)
                        .putShort(4)
                        .putInt(0)
                        .array()
                val truncatedZ64Zip = root.resolve("z64-truncated-extra.zip")
                Files.write(
                    truncatedZ64Zip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/trunc.txt",
                                    data = payload,
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                    cenLocalHeaderOffsetOverride = -1,
                                    cenExtra = truncatedZ64PayloadExtra,
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(truncatedZ64Zip, SdkmanArchiveType.Zip, root.resolve("out-z64-trunc"))
                }

                // 10. Truncated extra field framing (declared dataSize exceeds extraLen)
                val truncatedFramingExtra =
                    ByteBuffer
                        .allocate(6)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x5455)
                        .putShort(20)
                        .putShort(0)
                        .array()
                val truncatedFramingZip = root.resolve("z64-truncated-framing.zip")
                Files.write(
                    truncatedFramingZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/trunc-frame.txt",
                                    data = payload,
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                    cenLocalHeaderOffsetOverride = -1,
                                    cenExtra = truncatedFramingExtra,
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(truncatedFramingZip, SdkmanArchiveType.Zip, root.resolve("out-z64-trunc-frame"))
                }

                // 11. Missing 0x0001 extra field when localHeaderOffset32 = 0xFFFFFFFF
                val missingZ64ExtraZip = root.resolve("z64-missing-extra.zip")
                Files.write(
                    missingZ64ExtraZip,
                    createRawZip(
                        entries =
                            listOf(
                                RawZipEntry(
                                    name = "pkg/missing-extra.txt",
                                    data = payload,
                                    hostOs = 3,
                                    unixMode = 0x81A4,
                                    cenLocalHeaderOffsetOverride = -1,
                                    cenExtra = precedingExtra,
                                ),
                            ),
                        useZip64 = true,
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(missingZ64ExtraZip, SdkmanArchiveType.Zip, root.resolve("out-z64-missing-extra"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsSameLengthLfhSpoofingBadLfhSigSpecialZipModesMaxEntriesAndZipCollisions(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip-edge-sec-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Same-length LFH/CD filename spoofing ("pkg/safe.txt" vs "pkg/evil.txt")
                val sameLenSpoofZip = root.resolve("same-len-spoof.zip")
                Files.write(
                    sameLenSpoofZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                nameBytes = "pkg/safe.txt".toByteArray(StandardCharsets.UTF_8),
                                lfhNameBytes = "pkg/evil.txt".toByteArray(StandardCharsets.UTF_8),
                                data = "spoof".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(sameLenSpoofZip, SdkmanArchiveType.Zip, root.resolve("out-same-len-spoof"))
                }

                // 2. Bad LFH signature
                val badLfhSigZip = root.resolve("bad-lfh-sig.zip")
                Files.write(
                    badLfhSigZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/bad-sig.txt",
                                data = "payload".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                lfhSignature = 0x04030000,
                            ),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(badLfhSigZip, SdkmanArchiveType.Zip, root.resolve("out-bad-lfh-sig"))
                }

                // 3. ZIP special Unix file modes: FIFO (0x1000) and char-device (0x2000)
                for ((label, mode) in listOf("fifo" to 0x11A4, "chardev" to 0x21A4)) {
                    val specialZip = root.resolve("special-$label.zip")
                    Files.write(
                        specialZip,
                        createRawZip(
                            listOf(
                                RawZipEntry("pkg/$label", ByteArray(0), hostOs = 3, unixMode = mode),
                            ),
                        ),
                    )
                    assertFailsWith<SdkmanArchiveException>("Expected ZIP special mode $label to be rejected") {
                        extractor.extract(specialZip, SdkmanArchiveType.Zip, root.resolve("out-special-$label"))
                    }
                }

                // 4. ZIP maxEntries exhaustion (exact boundary passes, +1 fails)
                val tightExtractor = SdkmanArchiveExtractor(ExtractionLimits(maxEntries = 2))
                val twoEntryZip = root.resolve("two-entries.zip")
                Files.write(
                    twoEntryZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/a.txt", "a".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                            RawZipEntry("pkg/b.txt", "b".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                        ),
                    ),
                )
                assertEquals(2, tightExtractor.extract(twoEntryZip, SdkmanArchiveType.Zip, root.resolve("out-two")).entryCount)

                val threeEntryZip = root.resolve("three-entries.zip")
                Files.write(
                    threeEntryZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/a.txt", "a".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                            RawZipEntry("pkg/b.txt", "b".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                            RawZipEntry("pkg/c.txt", "c".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    tightExtractor.extract(threeEntryZip, SdkmanArchiveType.Zip, root.resolve("out-three"))
                }

                // 5. ZIP file/dir collisions with symlinks and directories
                // 5a. File collides with already-created implicit directory
                val fileCollidesDirZip = root.resolve("file-collides-dir.zip")
                Files.write(
                    fileCollidesDirZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/sub/a.txt", "a".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                            RawZipEntry("pkg/sub", "file".toByteArray(), hostOs = 3, unixMode = 0x81A4),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(fileCollidesDirZip, SdkmanArchiveType.Zip, root.resolve("out-file-dir-collision"))
                }

                // 5b. Directory entry traversing symlink parent
                val dirThroughSymlinkZip = root.resolve("dir-through-symlink.zip")
                Files.write(
                    dirThroughSymlinkZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/real/", ByteArray(0), hostOs = 3, unixMode = 0x41ED),
                            RawZipEntry("pkg/link", "real".toByteArray(), hostOs = 3, unixMode = 0xA1FF),
                            RawZipEntry("pkg/link/sub/", ByteArray(0), hostOs = 3, unixMode = 0x41ED),
                        ),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(dirThroughSymlinkZip, SdkmanArchiveType.Zip, root.resolve("out-dir-through-symlink"))
                }

                // 5c. File entry colliding with pre-existing symlink in destination directory
                val preSymlinkOut = root.resolve("out-pre-symlink")
                Files.createDirectories(preSymlinkOut.resolve("pkg"))
                Files.writeString(preSymlinkOut.resolve("pkg/real.txt"), "real")
                Files.createSymbolicLink(preSymlinkOut.resolve("pkg/target"), Path.of("real.txt"))
                val fileHitsSymlinkZip = root.resolve("file-hits-symlink.zip")
                Files.write(
                    fileHitsSymlinkZip,
                    createRawZip(
                        listOf(RawZipEntry("pkg/target", "overwrite".toByteArray(), hostOs = 3, unixMode = 0x81A4)),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(fileHitsSymlinkZip, SdkmanArchiveType.Zip, preSymlinkOut)
                }

                // 5d. Directory entry colliding with pre-existing symlink in destination directory
                val dirHitsSymlinkZip = root.resolve("dir-hits-symlink.zip")
                Files.write(
                    dirHitsSymlinkZip,
                    createRawZip(
                        listOf(RawZipEntry("pkg/target/", ByteArray(0), hostOs = 3, unixMode = 0x41ED)),
                    ),
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(dirHitsSymlinkZip, SdkmanArchiveType.Zip, preSymlinkOut)
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun handlesGnuLongEntriesTarChecksumsGlobalPaxDeletionMalformedPaxAndHardlinkCollisions(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-tar-gnu-pax-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Valid GNU TAR 'L' (>100-byte file path) and 'K' (>100-byte symlink target)
                val longDir = "pkg/" + "segment-".repeat(14)
                val longFilePath = "${longDir}real-file.txt"
                val longLinkPath = "${longDir}long-link"
                val longLinkTarget = "subdir/" + "nested-".repeat(15) + "target.txt"
                assertTrue(longFilePath.length > 100)
                assertTrue(longLinkTarget.length > 100)
                val gnuValidTar = root.resolve("gnu-valid.tar.gz")
                Files.write(
                    gnuValidTar,
                    createRawTarGz { gzip ->
                        // 'L' + regular file
                        val longNameBytes = (longFilePath + "\u0000").toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader("././@LongLink", size = longNameBytes.size.toLong(), typeFlag = 'L'.code.toByte()))
                        gzip.write(longNameBytes)
                        writeRawTarPadding(gzip, longNameBytes.size.toLong())
                        val content = "gnu-long-ok".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader("truncated-name", size = content.size.toLong(), typeFlag = '0'.code.toByte()))
                        gzip.write(content)
                        writeRawTarPadding(gzip, content.size.toLong())

                        // 'L' + 'K' + symlink
                        val longLinkNameBytes = (longLinkPath + "\u0000").toByteArray(StandardCharsets.UTF_8)
                        gzip.write(
                            buildRawTarHeader("././@LongLink", size = longLinkNameBytes.size.toLong(), typeFlag = 'L'.code.toByte()),
                        )
                        gzip.write(longLinkNameBytes)
                        writeRawTarPadding(gzip, longLinkNameBytes.size.toLong())
                        val longTargetBytes = (longLinkTarget + "\u0000").toByteArray(StandardCharsets.UTF_8)
                        gzip.write(
                            buildRawTarHeader("././@LongLink", size = longTargetBytes.size.toLong(), typeFlag = 'K'.code.toByte()),
                        )
                        gzip.write(longTargetBytes)
                        writeRawTarPadding(gzip, longTargetBytes.size.toLong())
                        gzip.write(
                            buildRawTarHeader("trunc-link", size = 0L, typeFlag = '2'.code.toByte(), linkName = "trunc-target"),
                        )
                    },
                )
                val gnuValidOut = root.resolve("out-gnu-valid")
                extractor.extract(gnuValidTar, SdkmanArchiveType.TarGz, gnuValidOut)
                assertEquals("gnu-long-ok", Files.readString(gnuValidOut.resolve(longFilePath)))
                assertEquals(Path.of(longLinkTarget), Files.readSymbolicLink(gnuValidOut.resolve(longLinkPath)))

                // 2. Hostile GNU TAR 'L' traversal and 'K' escape rejected
                val hostileLTar = root.resolve("gnu-hostile-l.tar.gz")
                Files.write(
                    hostileLTar,
                    createRawTarGz { gzip ->
                        val evilName = "../escape.txt\u0000".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader("././@LongLink", size = evilName.size.toLong(), typeFlag = 'L'.code.toByte()))
                        gzip.write(evilName)
                        writeRawTarPadding(gzip, evilName.size.toLong())
                        gzip.write(buildRawTarHeader("safe.txt", size = 1L, typeFlag = '0'.code.toByte()))
                        gzip.write(byteArrayOf('x'.code.toByte()))
                        writeRawTarPadding(gzip, 1L)
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(hostileLTar, SdkmanArchiveType.TarGz, root.resolve("out-gnu-hostile-l"))
                }

                val hostileKTar = root.resolve("gnu-hostile-k.tar.gz")
                Files.write(
                    hostileKTar,
                    createRawTarGz { gzip ->
                        val evilTarget = "../../outside\u0000".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader("././@LongLink", size = evilTarget.size.toLong(), typeFlag = 'K'.code.toByte()))
                        gzip.write(evilTarget)
                        writeRawTarPadding(gzip, evilTarget.size.toLong())
                        gzip.write(buildRawTarHeader("pkg/link", size = 0L, typeFlag = '2'.code.toByte(), linkName = "safe"))
                    },
                )
                assertFailsWith<SdkmanArchiveException> {
                    extractor.extract(hostileKTar, SdkmanArchiveType.TarGz, root.resolve("out-gnu-hostile-k"))
                }

                // 3. Invalid TAR checksum rejected (mutate a valid octal digit so parseTarNumber succeeds and verifyTarChecksum rejects)
                val badChecksumTar = root.resolve("bad-checksum.tar.gz")
                Files.write(
                    badChecksumTar,
                    createRawTarGz { gzip ->
                        val hdr = buildRawTarHeader("pkg/file.txt", size = 0L, typeFlag = '0'.code.toByte())
                        hdr[153] = if (hdr[153] == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte()
                        gzip.write(hdr)
                    },
                )
                assertArchiveRejected("Invalid TAR header checksum.") {
                    extractor.extract(badChecksumTar, SdkmanArchiveType.TarGz, root.resolve("out-bad-checksum"))
                }

                // 4. PAX global `key=\n` deletion removes previously set global key
                val globalDeleteTar = root.resolve("global-pax-delete.tar.gz")
                Files.write(
                    globalDeleteTar,
                    createRawTarGz { gzip ->
                        val setGlobal = buildRawPaxRecord("path", "pkg/override-a.txt".toByteArray(StandardCharsets.UTF_8))
                        gzip.write(buildRawTarHeader("pax_global_1", size = setGlobal.size.toLong(), typeFlag = 'g'.code.toByte()))
                        gzip.write(setGlobal)
                        writeRawTarPadding(gzip, setGlobal.size.toLong())

                        val clearGlobal = buildRawPaxRecord("path", ByteArray(0))
                        gzip.write(buildRawTarHeader("pax_global_2", size = clearGlobal.size.toLong(), typeFlag = 'g'.code.toByte()))
                        gzip.write(clearGlobal)
                        writeRawTarPadding(gzip, clearGlobal.size.toLong())

                        val data = "own-name".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(buildRawTarHeader("pkg/own-name.txt", size = data.size.toLong(), typeFlag = '0'.code.toByte()))
                        gzip.write(data)
                        writeRawTarPadding(gzip, data.size.toLong())
                    },
                )
                val globalDeleteOut = root.resolve("out-global-delete")
                extractor.extract(globalDeleteTar, SdkmanArchiveType.TarGz, globalDeleteOut)
                assertEquals("own-name", Files.readString(globalDeleteOut.resolve("pkg/own-name.txt")))
                assertFalse(Files.exists(globalDeleteOut.resolve("pkg/override-a.txt")))

                // 5. Malformed PAX framing & single-header byte budget (with exact rejection reason checks)
                val badPaxPayloads =
                    listOf(
                        Triple(
                            "missing-space",
                            "12path=a\n".toByteArray(StandardCharsets.US_ASCII),
                            "missing length delimiter",
                        ),
                        Triple(
                            "non-digit-len",
                            "ab path=a\n".toByteArray(StandardCharsets.US_ASCII),
                            "Malformed PAX header record length: ab",
                        ),
                        Triple(
                            "len-too-small",
                            "2 a=b\n".toByteArray(StandardCharsets.US_ASCII),
                            "Malformed PAX header record length (2).",
                        ),
                        Triple(
                            "len-exceeds-buf",
                            "99 a=b\n".toByteArray(StandardCharsets.US_ASCII),
                            "Malformed PAX header record length (99).",
                        ),
                        Triple(
                            "missing-newline",
                            "9 path=aX".toByteArray(StandardCharsets.US_ASCII),
                            "missing trailing newline",
                        ),
                        Triple(
                            "missing-equals",
                            "11 pathabc\n".toByteArray(StandardCharsets.US_ASCII),
                            "missing key=value separator",
                        ),
                        Triple(
                            "over-pax-byte-budget",
                            buildRawPaxRecord("path", ("pkg/" + "z".repeat(70_000)).toByteArray(StandardCharsets.UTF_8)),
                            "exceeded maximum size limit",
                        ),
                    )
                for ((label, paxPayload, expectedReason) in badPaxPayloads) {
                    val badPaxTar = root.resolve("bad-pax-$label.tar.gz")
                    Files.write(
                        badPaxTar,
                        createRawTarGz { gzip ->
                            gzip.write(
                                buildRawTarHeader("PaxHeaders/$label", size = paxPayload.size.toLong(), typeFlag = 'x'.code.toByte()),
                            )
                            gzip.write(paxPayload)
                            writeRawTarPadding(gzip, paxPayload.size.toLong())
                            gzip.write(buildRawTarHeader("pkg/a.txt", size = 0L, typeFlag = '0'.code.toByte()))
                        },
                    )
                    assertArchiveRejected(expectedReason, "Expected malformed PAX '$label' to fail with '$expectedReason'") {
                        extractor.extract(badPaxTar, SdkmanArchiveType.TarGz, root.resolve("out-bad-pax-$label"))
                    }
                }

                // 6. TAR hardlink empty, root, and symlink/directory collision rejections
                val emptyHardlinkTar = root.resolve("hardlink-empty.tar.gz")
                Files.write(
                    emptyHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/a.txt", "ok".toByteArray()),
                            TarTestEntry("pkg/h", typeFlag = '1'.code.toByte(), linkName = ""),
                        ),
                    ),
                )
                assertArchiveRejected("TAR hardlink target is empty") {
                    extractor.extract(emptyHardlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-hl-empty"))
                }

                val rootHardlinkTar = root.resolve("hardlink-root.tar.gz")
                Files.write(
                    rootHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/a.txt", "ok".toByteArray()),
                            TarTestEntry("pkg/h", typeFlag = '1'.code.toByte(), linkName = "."),
                        ),
                    ),
                )
                assertArchiveRejected("TAR hardlink target resolves to extraction root") {
                    extractor.extract(rootHardlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-hl-root"))
                }

                val symlinkCollisionHardlinkTar = root.resolve("hardlink-symlink-collision.tar.gz")
                Files.write(
                    symlinkCollisionHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/a.txt", "ok".toByteArray()),
                            TarTestEntry("pkg/existing-link", typeFlag = '2'.code.toByte(), linkName = "a.txt"),
                            TarTestEntry("pkg/existing-link", typeFlag = '1'.code.toByte(), linkName = "pkg/a.txt"),
                        ),
                    ),
                )
                assertArchiveRejected("TAR hardlink entry collides with symlink or directory") {
                    extractor.extract(symlinkCollisionHardlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-hl-symlink-coll"))
                }

                val dirCollisionHardlinkTar = root.resolve("hardlink-dir-collision.tar.gz")
                Files.write(
                    dirCollisionHardlinkTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/a.txt", "ok".toByteArray()),
                            TarTestEntry("pkg/existing-dir/", typeFlag = '5'.code.toByte()),
                            TarTestEntry("pkg/existing-dir", typeFlag = '1'.code.toByte(), linkName = "pkg/a.txt"),
                        ),
                    ),
                )
                assertArchiveRejected("TAR hardlink entry collides with symlink or directory") {
                    extractor.extract(dirCollisionHardlinkTar, SdkmanArchiveType.TarGz, root.resolve("out-hl-dir-coll"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun normalizesNestedMacOsBundleRejectsHostileLayoutsWrapsPlatformExceptionsAndVerifiesSha1(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-hooks-edge-wrap-")
            try {
                // 1. Nested macOS outer/zulu-21.jdk/Contents/Home/bin/java promotion
                val nestedMacRoot = root.resolve("nested-mac")
                val nestedHome = nestedMacRoot.resolve("outer/zulu-21.jdk/Contents/Home")
                Files.createDirectories(nestedHome.resolve("bin"))
                Files.writeString(nestedHome.resolve("bin/java"), "#!/bin/sh\n")
                val promotedNested = SdkmanHookNormalizer.normalize("java", "21-zulu", SdkmanPlatform.DarwinArm64, nestedMacRoot)
                assertEquals(nestedHome.toRealPath(), promotedNested)

                // 2. Nested symlinked *.jdk pointing outside staging root is rejected
                val outsideJdk = root.resolve("outside-jdk")
                Files.createDirectories(outsideJdk.resolve("Contents/Home/bin"))
                Files.writeString(outsideJdk.resolve("Contents/Home/bin/java"), "#!/bin/sh\n")
                val nestedSymlinkRoot = root.resolve("nested-symlink-mac")
                Files.createDirectories(nestedSymlinkRoot.resolve("outer"))
                Files.createSymbolicLink(nestedSymlinkRoot.resolve("outer/zulu-21.jdk"), outsideJdk)
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("java", "21-zulu", SdkmanPlatform.DarwinArm64, nestedSymlinkRoot)
                }

                // 3. JMC symlinked bin/ directory and non-regular-file executable rejected
                val jmcSymlinkBinRoot = root.resolve("jmc-symlink-bin")
                Files.createDirectories(jmcSymlinkBinRoot.resolve("JDK Mission Control"))
                Files.writeString(jmcSymlinkBinRoot.resolve("JDK Mission Control/jmc"), "#!/bin/sh\n")
                Files.createDirectories(jmcSymlinkBinRoot.resolve("real-bin"))
                Files.createSymbolicLink(jmcSymlinkBinRoot.resolve("bin"), Path.of("real-bin"))
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, jmcSymlinkBinRoot)
                }

                val jmcDirExecRoot = root.resolve("jmc-dir-exec")
                Files.createDirectories(jmcDirExecRoot.resolve("JDK Mission Control/jmc"))
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, jmcDirExecRoot)
                }

                // 4. Empty extraction root and non-directory extraction root rejected
                val emptyRoot = root.resolve("empty-root")
                Files.createDirectories(emptyRoot)
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, emptyRoot)
                }
                val fileAsRoot = root.resolve("file-as-root")
                Files.writeString(fileAsRoot, "not-a-dir")
                assertFailsWith<SdkmanArchiveException> {
                    SdkmanHookNormalizer.normalize("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, fileAsRoot)
                }

                // 5. SdkmanArchiveException wrapping of InvalidPathException in verifySingleSymlinkContained
                val symlinkVerifyRoot = root.resolve("verify-symlink-invalid")
                Files.createDirectories(symlinkVerifyRoot.resolve("pkg"))
                Files.createSymbolicLink(symlinkVerifyRoot.resolve("pkg/link"), Path.of("bad:segment"))
                val wrappedSymlinkInvalid =
                    assertFailsWith<SdkmanArchiveException> {
                        verifySymlinkTreeContained(
                            canonicalRoot = symlinkVerifyRoot.toRealPath(),
                            resolveSegment = { parent, segment ->
                                if (':' in segment) throw InvalidPathException(segment, "Illegal char <:>")
                                parent.resolve(segment)
                            },
                        )
                    }
                assertIs<InvalidPathException>(wrappedSymlinkInvalid.cause)

                // 6. SdkmanArchiveException wrapping of IOException during extract() destination setup (destination is a regular file)
                val validZip = root.resolve("valid.zip")
                Files.write(validZip, createZipArchive(mapOf("pkg/a.txt" to "ok".toByteArray())))
                val fileDest = root.resolve("file-dest")
                Files.writeString(fileDest, "occupying-file")
                val wrappedDestIo =
                    assertFailsWith<SdkmanArchiveException> {
                        SdkmanArchiveExtractor().extract(validZip, SdkmanArchiveType.Zip, fileDest)
                    }
                assertIs<java.io.IOException>(wrappedDestIo.cause)

                // 7. SdkmanArchiveException wrapping of IOException inside SdkmanHookNormalizer (createDirectory & createSymbolicLink)
                val roJmcCreateBin = root.resolve("ro-jmc-create-bin")
                Files.createDirectories(roJmcCreateBin.resolve("JDK Mission Control"))
                Files.writeString(roJmcCreateBin.resolve("JDK Mission Control/jmc"), "#!/bin/sh\n")
                try {
                    Files.setPosixFilePermissions(
                        roJmcCreateBin,
                        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
                    )
                    if (!Files.isWritable(roJmcCreateBin)) {
                        val wrappedBinCreate =
                            assertFailsWith<SdkmanArchiveException> {
                                SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, roJmcCreateBin)
                            }
                        assertIs<java.io.IOException>(wrappedBinCreate.cause)
                    }
                } catch (_: UnsupportedOperationException) {
                    // Non-POSIX filesystem
                } finally {
                    runCatching {
                        Files.setPosixFilePermissions(
                            roJmcCreateBin,
                            setOf(
                                PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE,
                            ),
                        )
                    }
                }

                val roJmcCreateLink = root.resolve("ro-jmc-create-link")
                Files.createDirectories(roJmcCreateLink.resolve("JDK Mission Control"))
                Files.writeString(roJmcCreateLink.resolve("JDK Mission Control/jmc"), "#!/bin/sh\n")
                val roBinDir = roJmcCreateLink.resolve("bin")
                Files.createDirectories(roBinDir)
                try {
                    Files.setPosixFilePermissions(
                        roBinDir,
                        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
                    )
                    if (!Files.isWritable(roBinDir)) {
                        val wrappedLinkCreate =
                            assertFailsWith<SdkmanArchiveException> {
                                SdkmanHookNormalizer.normalize("jmc", "9.1.0-tem", SdkmanPlatform.LinuxX64, roJmcCreateLink)
                            }
                        assertIs<java.io.IOException>(wrappedLinkCreate.cause)
                    }
                } catch (_: UnsupportedOperationException) {
                    // Non-POSIX filesystem
                } finally {
                    runCatching {
                        Files.setPosixFilePermissions(
                            roBinDir,
                            setOf(
                                PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE,
                            ),
                        )
                    }
                }

                // 8. SdkmanChecksumVerifier SHA-1 / SHA1 and unreadable-file verification
                val payload = "sha1-verified-payload".toByteArray(StandardCharsets.UTF_8)
                val artifact = root.resolve("sha1-artifact.bin")
                Files.write(artifact, payload)
                val sha1 = digestHex("SHA-1", payload)
                val sha1Hyphen =
                    assertIs<ChecksumVerificationResult.Verified>(
                        SdkmanChecksumVerifier.verify(artifact, mapOf("SHA-1" to sha1), checksumEnabled = true),
                    )
                assertEquals(listOf("SHA-1"), sha1Hyphen.algorithms)
                val sha1Alias =
                    assertIs<ChecksumVerificationResult.Verified>(
                        SdkmanChecksumVerifier.verify(artifact, mapOf("SHA1" to sha1), checksumEnabled = true),
                    )
                assertEquals(listOf("SHA1"), sha1Alias.algorithms)

                val missingArtifact = root.resolve("does-not-exist.bin")
                val unreadableResult =
                    assertIs<ChecksumVerificationResult.Failed>(
                        SdkmanChecksumVerifier.verify(missingArtifact, mapOf("SHA-1" to sha1), checksumEnabled = true),
                    )
                assertTrue("Unable to read" in unreadableResult.reason, unreadableResult.reason)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun handlesGnuBase256PositiveNegativeAndOverflowAndPaxSizeOverrideAndOverflow(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-base256-pax-r10-01-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Valid positive 12-byte base-256 size (5) + valid positive 8-byte base-256 mode (0755)
                val posBase256Tar = root.resolve("pos-base256.tar.gz")
                Files.write(
                    posBase256Tar,
                    createRawTarGz { gzip ->
                        val size5 = byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 5)
                        val mode755 = byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 0, 0x01, 0xED.toByte())
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/bin/pos-tool",
                                rawSizeField = size5,
                                rawModeField = mode755,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                        gzip.write("hello".toByteArray(StandardCharsets.UTF_8))
                        writeRawTarPadding(gzip, 5L)
                    },
                )
                val posOut = root.resolve("out-pos-base256")
                extractor.extract(posBase256Tar, SdkmanArchiveType.TarGz, posOut)
                assertEquals("hello", Files.readString(posOut.resolve("pkg/bin/pos-tool")))
                assertTrue(Files.isExecutable(posOut.resolve("pkg/bin/pos-tool")))

                // 2. Valid negative 8-byte base-256 mode (-275 -> 0xFEED -> 0755 permission bits)
                val negModeTar = root.resolve("neg-mode-base256.tar.gz")
                Files.write(
                    negModeTar,
                    createRawTarGz { gzip ->
                        val negMode755 =
                            byteArrayOf(
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFE.toByte(),
                                0xED.toByte(),
                            )
                        val payload = "neg-mode".toByteArray(StandardCharsets.UTF_8)
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/bin/neg-mode-tool",
                                size = payload.size.toLong(),
                                rawModeField = negMode755,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                        gzip.write(payload)
                        writeRawTarPadding(gzip, payload.size.toLong())
                    },
                )
                val negModeOut = root.resolve("out-neg-mode")
                extractor.extract(negModeTar, SdkmanArchiveType.TarGz, negModeOut)
                assertEquals("neg-mode", Files.readString(negModeOut.resolve("pkg/bin/neg-mode-tool")))
                assertTrue(Files.isExecutable(negModeOut.resolve("pkg/bin/neg-mode-tool")))

                // 3. Valid negative 12-byte base-256 size (-1L) rejected as negative TAR size
                val negSizeTar = root.resolve("neg-size.tar.gz")
                Files.write(
                    negSizeTar,
                    createRawTarGz { gzip ->
                        val negOne = ByteArray(12) { 0xFF.toByte() }
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/neg-size.bin",
                                rawSizeField = negOne,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                    },
                )
                assertArchiveRejected("Negative TAR entry size encountered.") {
                    extractor.extract(negSizeTar, SdkmanArchiveType.TarGz, root.resolve("out-neg-size"))
                }

                // 4. Exact 2^63 positive base-256 overflow (bit 63 set with positive sign bit 0)
                val pow63OverflowTar = root.resolve("pow63-overflow.tar.gz")
                Files.write(
                    pow63OverflowTar,
                    createRawTarGz { gzip ->
                        val twoTo63 =
                            byteArrayOf(
                                0x80.toByte(),
                                0x00,
                                0x00,
                                0x00,
                                0x80.toByte(),
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                                0x00,
                            )
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/pow63.bin",
                                rawSizeField = twoTo63,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                    },
                )
                assertArchiveRejected("TAR base-256 numeric field overflows signed 64-bit integer.") {
                    extractor.extract(pow63OverflowTar, SdkmanArchiveType.TarGz, root.resolve("out-pow63"))
                }

                // 5. Negative < -2^63 base-256 underflow (bit 63 clear with negative sign bit 1)
                val negUnderflowTar = root.resolve("neg-underflow.tar.gz")
                Files.write(
                    negUnderflowTar,
                    createRawTarGz { gzip ->
                        val underflow =
                            byteArrayOf(
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0x7F,
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                                0xFF.toByte(),
                            )
                        gzip.write(
                            buildRawTarHeader(
                                name = "pkg/underflow.bin",
                                rawSizeField = underflow,
                                typeFlag = '0'.code.toByte(),
                            ),
                        )
                    },
                )
                assertArchiveRejected("TAR base-256 numeric field overflows signed 64-bit integer.") {
                    extractor.extract(negUnderflowTar, SdkmanArchiveType.TarGz, root.resolve("out-underflow"))
                }

                // 6. Valid PAX `size` override (header rawSize = 0, PAX size = 14)
                val paxSizeTar = root.resolve("pax-size-override.tar.gz")
                Files.write(
                    paxSizeTar,
                    createRawTarGz { gzip ->
                        val payload = "pax-size-14!!!".toByteArray(StandardCharsets.UTF_8)
                        val paxPayload = buildRawPaxRecord("size", payload.size.toString().toByteArray(StandardCharsets.US_ASCII))
                        gzip.write(
                            buildRawTarHeader("PaxHeaders/size", size = paxPayload.size.toLong(), typeFlag = 'x'.code.toByte()),
                        )
                        gzip.write(paxPayload)
                        writeRawTarPadding(gzip, paxPayload.size.toLong())
                        gzip.write(buildRawTarHeader("pkg/pax-sized.txt", size = 0L, typeFlag = '0'.code.toByte()))
                        gzip.write(payload)
                        writeRawTarPadding(gzip, payload.size.toLong())
                    },
                )
                val paxSizeOut = root.resolve("out-pax-size")
                extractor.extract(paxSizeTar, SdkmanArchiveType.TarGz, paxSizeOut)
                assertEquals("pax-size-14!!!", Files.readString(paxSizeOut.resolve("pkg/pax-sized.txt")))

                // 7. Signed 64-bit PAX `size` overflow (2^63 = 9223372036854775808)
                val paxOverflowTar = root.resolve("pax-size-overflow.tar.gz")
                Files.write(
                    paxOverflowTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry(
                                name = "pkg/pax-overflow.txt",
                                content = "a".toByteArray(StandardCharsets.UTF_8),
                                paxHeaders = mapOf("size" to "9223372036854775808"),
                            ),
                        ),
                    ),
                )
                assertArchiveRejected("PAX size value out of range") {
                    extractor.extract(paxOverflowTar, SdkmanArchiveType.TarGz, root.resolve("out-pax-overflow"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsMultiDiskZipZip64CorruptOffsetsCdCountMismatchAndSymlinkPendingBomb(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip-cd-bomb-r10-01-")
            try {
                val extractor = SdkmanArchiveExtractor()
                val baseZip32 =
                    createRawZip(
                        listOf(RawZipEntry("pkg/a.txt", "ok".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4)),
                    )
                val eocd32Pos = baseZip32.size - 22

                // 1. Multi-disk 32-bit ZIP (diskNumber = 1)
                val multiDisk32Bytes = baseZip32.copyOf()
                ByteBuffer.wrap(multiDisk32Bytes).order(ByteOrder.LITTLE_ENDIAN).putShort(eocd32Pos + 4, 1)
                val multiDisk32Zip = root.resolve("multidisk-32.zip")
                Files.write(multiDisk32Zip, multiDisk32Bytes)
                assertArchiveRejected("Multi-disk or inconsistent ZIP archive is not supported.") {
                    extractor.extract(multiDisk32Zip, SdkmanArchiveType.Zip, root.resolve("out-multidisk-32"))
                }

                // 2. Multi-disk ZIP64 (z64DiskNumber = 1 in ZIP64 EOCD)
                val baseZip64 =
                    createRawZip(
                        listOf(RawZipEntry("pkg/a.txt", "ok".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4)),
                        useZip64 = true,
                    )
                val locatorPos = baseZip64.size - 22 - 20
                val z64EocdPos = locatorPos - 56
                val multiDiskZ64Bytes = baseZip64.copyOf()
                ByteBuffer.wrap(multiDiskZ64Bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(z64EocdPos + 16, 1)
                val multiDiskZ64Zip = root.resolve("multidisk-z64-eocd.zip")
                Files.write(multiDiskZ64Zip, multiDiskZ64Bytes)
                assertArchiveRejected("Multi-disk or inconsistent ZIP64 archive is not supported.") {
                    extractor.extract(multiDiskZ64Zip, SdkmanArchiveType.Zip, root.resolve("out-multidisk-z64-eocd"))
                }

                // 3. Corrupt ZIP64 EOCD offset (negative and past locatorOffset - 56)
                for ((label, badOffset) in listOf("neg" to -1L, "past-limit" to (locatorPos - 10).toLong())) {
                    val badOffsetBytes = baseZip64.copyOf()
                    ByteBuffer.wrap(badOffsetBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(locatorPos + 8, badOffset)
                    val badOffsetZip = root.resolve("bad-z64-offset-$label.zip")
                    Files.write(badOffsetZip, badOffsetBytes)
                    assertArchiveRejected("Corrupt ZIP64 EOCD offset.") {
                        extractor.extract(badOffsetZip, SdkmanArchiveType.Zip, root.resolve("out-bad-z64-offset-$label"))
                    }
                }

                // 4. Corrupt LFH offset (32-bit out-of-bounds and ZIP64 negative extra offset)
                val badLfh32Zip = root.resolve("bad-lfh-32.zip")
                Files.write(
                    badLfh32Zip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/a.txt",
                                data = "ok".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                cenLocalHeaderOffsetOverride = 999_999,
                            ),
                        ),
                    ),
                )
                assertArchiveRejected("Corrupt ZIP Local File Header offset") {
                    extractor.extract(badLfh32Zip, SdkmanArchiveType.Zip, root.resolve("out-bad-lfh-32"))
                }

                val negZ64OffsetExtra =
                    ByteBuffer
                        .allocate(12)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(0x0001)
                        .putShort(8)
                        .putLong(-1L)
                        .array()
                val badLfh64Zip = root.resolve("bad-lfh-64.zip")
                Files.write(
                    badLfh64Zip,
                    createRawZip(
                        listOf(
                            RawZipEntry(
                                name = "pkg/a.txt",
                                data = "ok".toByteArray(StandardCharsets.UTF_8),
                                hostOs = 3,
                                unixMode = 0x81A4,
                                cenLocalHeaderOffsetOverride = -1,
                                cenExtra = negZ64OffsetExtra,
                            ),
                        ),
                        useZip64 = true,
                    ),
                )
                assertArchiveRejected("Corrupt ZIP Local File Header offset") {
                    extractor.extract(badLfh64Zip, SdkmanArchiveType.Zip, root.resolve("out-bad-lfh-64"))
                }

                // 5. CD entry count mismatch (EOCD claims 2 entries while CD contains 1 CEN record)
                val countMismatchBytes = baseZip32.copyOf()
                ByteBuffer
                    .wrap(countMismatchBytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(eocd32Pos + 8, 2)
                    .putShort(eocd32Pos + 10, 2)
                val countMismatchZip = root.resolve("cd-count-mismatch.zip")
                Files.write(countMismatchZip, countMismatchBytes)
                assertArchiveRejected("Corrupt ZIP Central Directory: entry count mismatch.") {
                    extractor.extract(countMismatchZip, SdkmanArchiveType.Zip, root.resolve("out-cd-mismatch"))
                }

                // 6. MAX_SYMLINK_PENDING_SEGMENTS bomb (6 hops expanding > 8192 pending segments via PAX linkpath)
                val padSegments = "x/".repeat(1500)
                val pendingBombTar = root.resolve("symlink-pending-bomb.tar.gz")
                Files.write(
                    pendingBombTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry(
                                name = "pkg/s0",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "end/$padSegments"),
                            ),
                            TarTestEntry(
                                name = "pkg/s1",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "s0/$padSegments"),
                            ),
                            TarTestEntry(
                                name = "pkg/s2",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "s1/$padSegments"),
                            ),
                            TarTestEntry(
                                name = "pkg/s3",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "s2/$padSegments"),
                            ),
                            TarTestEntry(
                                name = "pkg/s4",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "s3/$padSegments"),
                            ),
                            TarTestEntry(
                                name = "pkg/s5",
                                typeFlag = '2'.code.toByte(),
                                linkName = "placeholder",
                                paxHeaders = mapOf("linkpath" to "s4/$padSegments"),
                            ),
                        ),
                    ),
                )
                assertArchiveRejected("Symlink expansion exceeded path segment limit") {
                    extractor.extract(pendingBombTar, SdkmanArchiveType.TarGz, root.resolve("out-pending-bomb"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun handlesBackslashDelimitedZipDirsRootDotAndRejectsNonZeroDirPayload(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-zip-backslash-r05-02-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Valid Windows-style backslash ZIP directories + `.\` root entry
                val winZip = root.resolve("windows-dirs.zip")
                Files.write(
                    winZip,
                    createRawZip(
                        listOf(
                            RawZipEntry(".\\", ByteArray(0), hostOs = 0, unixMode = 0),
                            RawZipEntry("pkg\\", ByteArray(0), hostOs = 0, unixMode = 0),
                            RawZipEntry("pkg\\bin\\", ByteArray(0), hostOs = 0, unixMode = 0),
                            RawZipEntry("pkg\\bin\\tool.cmd", "echo ok\r\n".toByteArray(StandardCharsets.UTF_8), hostOs = 0, unixMode = 0),
                        ),
                    ),
                )
                val winOut = root.resolve("out-win-zip")
                val summary = extractor.extract(winZip, SdkmanArchiveType.Zip, winOut)
                assertEquals(3, summary.entryCount)
                assertTrue(Files.isDirectory(winOut.resolve("pkg/bin"), LinkOption.NOFOLLOW_LINKS))
                assertEquals("echo ok\r\n", Files.readString(winOut.resolve("pkg/bin/tool.cmd")))

                // 2. Trailing backslash directory with non-zero payload fails closed
                val nonZeroBackslashDirZip = root.resolve("nonzero-bs-dir.zip")
                Files.write(
                    nonZeroBackslashDirZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg\\", "evil-payload".toByteArray(StandardCharsets.UTF_8), hostOs = 0, unixMode = 0),
                        ),
                    ),
                )
                assertArchiveRejected("ZIP directory entry has non-zero payload size") {
                    extractor.extract(nonZeroBackslashDirZip, SdkmanArchiveType.Zip, root.resolve("out-nonzero-bs"))
                }

                // 3. Trailing forward slash directory with non-zero payload fails closed
                val nonZeroSlashDirZip = root.resolve("nonzero-slash-dir.zip")
                Files.write(
                    nonZeroSlashDirZip,
                    createRawZip(
                        listOf(
                            RawZipEntry("pkg/", "evil-payload".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x41ED),
                        ),
                    ),
                )
                assertArchiveRejected("ZIP directory entry has non-zero payload size") {
                    extractor.extract(nonZeroSlashDirZip, SdkmanArchiveType.Zip, root.resolve("out-nonzero-slash"))
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun honorsCooperativeCancellationDuringZipCdScanSymlinkVerificationAndHookNormalization(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-cancel-r05-03-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Pre-cancelled coroutine cancels during ZIP Central Directory scan before extracting files
                val zipFile = root.resolve("cancel.zip")
                Files.write(
                    zipFile,
                    createRawZip(
                        (1..10).map { i ->
                            RawZipEntry("pkg/file-$i.txt", "data-$i".toByteArray(StandardCharsets.UTF_8), hostOs = 3, unixMode = 0x81A4)
                        },
                    ),
                )
                val cancelOut = root.resolve("out-cancel-zip")
                val cancelledJob = Job().apply { cancel() }
                assertFailsWith<CancellationException> {
                    withContext(cancelledJob) {
                        extractor.extract(zipFile, SdkmanArchiveType.Zip, cancelOut)
                    }
                }
                assertFalse(Files.exists(cancelOut.resolve("pkg/file-1.txt"), LinkOption.NOFOLLOW_LINKS))

                // 2. Cooperative cancellation during verifySymlinkTreeContained
                val treeRoot = root.resolve("symlink-cancel-tree")
                Files.createDirectories(treeRoot.resolve("pkg"))
                Files.writeString(treeRoot.resolve("pkg/target.txt"), "ok")
                for (i in 1..5) {
                    Files.createSymbolicLink(treeRoot.resolve("pkg/link-$i"), Path.of("target.txt"))
                }
                var checks = 0
                assertFailsWith<CancellationException> {
                    verifySymlinkTreeContained(
                        canonicalRoot = treeRoot.toRealPath(),
                        checkActive = {
                            checks += 1
                            if (checks >= 3) throw CancellationException("cancelled during symlink verification")
                        },
                    )
                }
                assertEquals(3, checks)

                // 3. Cooperative cancellation in SdkmanHookNormalizer.normalize
                val normJob = Job().apply { cancel() }
                assertFailsWith<CancellationException> {
                    withContext(normJob) {
                        SdkmanHookNormalizer.normalize("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, treeRoot)
                    }
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun normalizesFlatMacOsContentsHomeAndRejectsHostileSymlinkedContents(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-flat-macos-r05-04-")
            try {
                val extractor = SdkmanArchiveExtractor()

                // 1. Safe flat macOS Contents/Home JDK archive directly at extraction root
                val flatMacTar = root.resolve("flat-mac-jdk.tar.gz")
                Files.write(
                    flatMacTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("Contents/Home/bin/java", "#!/bin/sh\n".toByteArray(StandardCharsets.UTF_8)),
                            TarTestEntry("Contents/Home/release", "JAVA_VERSION=\"25\"\n".toByteArray(StandardCharsets.UTF_8)),
                            TarTestEntry("Contents/Info.plist", "<plist/>".toByteArray(StandardCharsets.UTF_8)),
                        ),
                    ),
                )
                val flatExtract = root.resolve("flat-mac-extract")
                extractor.extract(flatMacTar, SdkmanArchiveType.TarGz, flatExtract)
                val normalizedFlat = SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, flatExtract)
                assertEquals(flatExtract.resolve("Contents/Home").toRealPath(), normalizedFlat)
                assertTrue(Files.isRegularFile(normalizedFlat.resolve("bin/java"), LinkOption.NOFOLLOW_LINKS))
                assertTrue(Files.isRegularFile(normalizedFlat.resolve("release"), LinkOption.NOFOLLOW_LINKS))

                // 2. Hostile flat macOS archive with top-level symlinked Contents pointing outside
                val outside = root.resolve("outside-flat-mac")
                Files.createDirectories(outside.resolve("Home/bin"))
                Files.writeString(outside.resolve("Home/bin/java"), "#!/bin/sh\n")
                val hostileOutsideRoot = root.resolve("hostile-flat-outside")
                Files.createDirectories(hostileOutsideRoot)
                Files.createSymbolicLink(hostileOutsideRoot.resolve("Contents"), outside)
                assertArchiveRejected("Refusing absolute symlink target") {
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, hostileOutsideRoot)
                }

                // 3. Hostile flat macOS archive with top-level symlinked Contents pointing to internal sibling is NOT unwrapped
                val internalSymlinkRoot = root.resolve("hostile-flat-internal")
                Files.createDirectories(internalSymlinkRoot.resolve("real_contents/Home/bin"))
                Files.writeString(internalSymlinkRoot.resolve("real_contents/Home/bin/java"), "#!/bin/sh\n")
                Files.createSymbolicLink(internalSymlinkRoot.resolve("Contents"), Path.of("real_contents"))
                val normalizedInternal =
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, internalSymlinkRoot)
                assertEquals(internalSymlinkRoot.toRealPath(), normalizedInternal)

                // 4. Hostile flat macOS archive with real Contents/ and escaping Contents/Home symlink
                val escapingHomeRoot = root.resolve("hostile-flat-home-link")
                Files.createDirectories(escapingHomeRoot.resolve("Contents"))
                Files.createSymbolicLink(escapingHomeRoot.resolve("Contents/Home"), Path.of("../../outside-flat-mac/Home"))
                assertArchiveRejected("Refusing symlink chain escaping promoted root") {
                    SdkmanHookNormalizer.normalize("java", "25-tem", SdkmanPlatform.DarwinArm64, escapingHomeRoot)
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    @Test
    fun isolatesTarRegularFileOverwriteFromPreviousHardlinkSibling(): Unit =
        runBlocking {
            val root = sdkmanTestDirectory("sdkman-tar-hardlink-overwrite-r05-06-")
            try {
                val extractor = SdkmanArchiveExtractor()
                val overwriteTar = root.resolve("hardlink-overwrite.tar.gz")
                Files.write(
                    overwriteTar,
                    createTarGzArchive(
                        listOf(
                            TarTestEntry("pkg/original.txt", "original-content".toByteArray(StandardCharsets.UTF_8)),
                            TarTestEntry("pkg/alias.txt", typeFlag = '1'.code.toByte(), linkName = "pkg/original.txt"),
                            TarTestEntry("pkg/alias.txt", "overwritten-content".toByteArray(StandardCharsets.UTF_8)),
                        ),
                    ),
                )
                val out = root.resolve("out-overwrite")
                extractor.extract(overwriteTar, SdkmanArchiveType.TarGz, out)
                val original = out.resolve("pkg/original.txt")
                val alias = out.resolve("pkg/alias.txt")
                assertEquals("original-content", Files.readString(original))
                assertEquals("overwritten-content", Files.readString(alias))
                assertFalse(Files.isSameFile(original, alias), "Overwritten path must not share inode with hardlink sibling")
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    private suspend fun assertArchiveRejected(
        expectedReasonSubstring: String,
        message: String? = null,
        block: suspend () -> Unit,
    ) {
        val failure = assertFailsWith<SdkmanArchiveException>(message = message) { block() }
        val actual = failure.message.orEmpty()
        assertTrue(
            expectedReasonSubstring in actual,
            "Expected SdkmanArchiveException containing '$expectedReasonSubstring', got '$actual'",
        )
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
    ): ByteArray =
        createRawZip(
            listOf(
                RawZipEntry(
                    name = entryName,
                    data = linkTarget.toByteArray(StandardCharsets.UTF_8),
                    hostOs = 3,
                    unixMode = 0xA1FF,
                ),
            ),
        )

    private data class RawZipEntry(
        val nameBytes: ByteArray,
        val data: ByteArray,
        val hostOs: Int = 3,
        val unixMode: Int = 0,
        val deflated: Boolean = false,
        val lfhNameBytes: ByteArray = nameBytes,
        val crcOverride: Int? = null,
        val uncompressedSizeOverride: Int? = null,
        val corruptStoredPayloadByteIndex: Int? = null,
        val lfhSignature: Int = 0x04034B50,
        val cenCompressedSizeOverride: Int? = null,
        val cenUncompressedSizeOverride: Int? = null,
        val cenLocalHeaderOffsetOverride: Int? = null,
        val cenExtra: ByteArray = ByteArray(0),
    ) {
        constructor(
            name: String,
            data: ByteArray,
            hostOs: Int = 3,
            unixMode: Int = 0,
            deflated: Boolean = false,
            crcOverride: Int? = null,
            uncompressedSizeOverride: Int? = null,
            corruptStoredPayloadByteIndex: Int? = null,
            lfhSignature: Int = 0x04034B50,
            cenCompressedSizeOverride: Int? = null,
            cenUncompressedSizeOverride: Int? = null,
            cenLocalHeaderOffsetOverride: Int? = null,
            cenExtra: ByteArray = ByteArray(0),
        ) : this(
            nameBytes = name.toByteArray(StandardCharsets.UTF_8),
            data = data,
            hostOs = hostOs,
            unixMode = unixMode,
            deflated = deflated,
            crcOverride = crcOverride,
            uncompressedSizeOverride = uncompressedSizeOverride,
            corruptStoredPayloadByteIndex = corruptStoredPayloadByteIndex,
            lfhSignature = lfhSignature,
            cenCompressedSizeOverride = cenCompressedSizeOverride,
            cenUncompressedSizeOverride = cenUncompressedSizeOverride,
            cenLocalHeaderOffsetOverride = cenLocalHeaderOffsetOverride,
            cenExtra = cenExtra,
        )
    }

    private fun deflateRaw(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun createRawZip(
        entries: List<RawZipEntry>,
        useZip64: Boolean = false,
        useZip64EocdSentinels: Boolean = useZip64,
        cdToEocdGap: Int = 0,
        zip64EocdToLocatorGap: Int = 0,
        eocdComment: ByteArray = ByteArray(0),
    ): ByteArray {
        val versionNeeded = if (useZip64) 45 else 20
        val out = ByteArrayOutputStream()
        val offsets = IntArray(entries.size)
        val crcs = IntArray(entries.size)
        val compressedSizes = IntArray(entries.size)
        val uncompressedSizes = IntArray(entries.size)
        val methods = ShortArray(entries.size)

        entries.forEachIndexed { idx, entry ->
            offsets[idx] = out.size()
            val crc = entry.crcOverride ?: CRC32().apply { update(entry.data) }.value.toInt()
            crcs[idx] = crc
            val payload =
                if (entry.deflated) {
                    deflateRaw(entry.data)
                } else {
                    entry.data.copyOf().also { copy ->
                        entry.corruptStoredPayloadByteIndex?.let { flipIdx ->
                            copy[flipIdx] = (copy[flipIdx].toInt() xor 0xFF).toByte()
                        }
                    }
                }
            val method: Short = if (entry.deflated) 8 else 0
            methods[idx] = method
            compressedSizes[idx] = payload.size
            uncompressedSizes[idx] = entry.uncompressedSizeOverride ?: entry.data.size
            val lfh =
                ByteBuffer
                    .allocate(30 + entry.lfhNameBytes.size)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(entry.lfhSignature)
                    .putShort(versionNeeded.toShort())
                    .putShort(0x0800)
                    .putShort(method)
                    .putShort(0)
                    .putShort(0)
                    .putInt(crc)
                    .putInt(compressedSizes[idx])
                    .putInt(uncompressedSizes[idx])
                    .putShort(entry.lfhNameBytes.size.toShort())
                    .putShort(0)
                    .put(entry.lfhNameBytes)
            out.write(lfh.array())
            out.write(payload)
        }

        val cdOffset = out.size()
        entries.forEachIndexed { idx, entry ->
            val cen =
                ByteBuffer
                    .allocate(46 + entry.nameBytes.size + entry.cenExtra.size)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x02014B50)
                    .putShort(((entry.hostOs shl 8) or versionNeeded).toShort())
                    .putShort(versionNeeded.toShort())
                    .putShort(0x0800)
                    .putShort(methods[idx])
                    .putShort(0)
                    .putShort(0)
                    .putInt(crcs[idx])
                    .putInt(entry.cenCompressedSizeOverride ?: compressedSizes[idx])
                    .putInt(entry.cenUncompressedSizeOverride ?: uncompressedSizes[idx])
                    .putShort(entry.nameBytes.size.toShort())
                    .putShort(entry.cenExtra.size.toShort())
                    .putShort(0)
                    .putShort(0)
                    .putShort(0)
                    .putInt(entry.unixMode shl 16)
                    .putInt(entry.cenLocalHeaderOffsetOverride ?: offsets[idx])
                    .put(entry.nameBytes)
                    .put(entry.cenExtra)
            out.write(cen.array())
        }
        val cdSize = out.size() - cdOffset
        if (cdToEocdGap > 0) {
            out.write(ByteArray(cdToEocdGap))
        }

        if (useZip64) {
            val zip64EocdOffset = out.size().toLong()
            val z64Eocd =
                ByteBuffer
                    .allocate(56)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x06064B50)
                    .putLong(44L)
                    .putShort(((3 shl 8) or 45).toShort())
                    .putShort(45)
                    .putInt(0)
                    .putInt(0)
                    .putLong(entries.size.toLong())
                    .putLong(entries.size.toLong())
                    .putLong(cdSize.toLong())
                    .putLong(cdOffset.toLong())
            out.write(z64Eocd.array())
            if (zip64EocdToLocatorGap > 0) {
                out.write(ByteArray(zip64EocdToLocatorGap))
            }

            val z64Locator =
                ByteBuffer
                    .allocate(20)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x07064B50)
                    .putInt(0)
                    .putLong(zip64EocdOffset)
                    .putInt(1)
            out.write(z64Locator.array())
        }

        val eocd =
            ByteBuffer
                .allocate(22 + eocdComment.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x06054B50)
                .putShort(0)
                .putShort(0)
                .putShort(if (useZip64EocdSentinels) 0xFFFF.toShort() else entries.size.toShort())
                .putShort(if (useZip64EocdSentinels) 0xFFFF.toShort() else entries.size.toShort())
                .putInt(if (useZip64EocdSentinels) -1 else cdSize)
                .putInt(if (useZip64EocdSentinels) -1 else cdOffset)
                .putShort(eocdComment.size.toShort())
                .put(eocdComment)
        out.write(eocd.array())
        return out.toByteArray()
    }

    private fun createRawTarGz(writeBlocks: (GZIPOutputStream) -> Unit): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gzip ->
            writeBlocks(gzip)
            gzip.write(ByteArray(1024))
        }
        return baos.toByteArray()
    }

    private fun buildRawPaxRecord(
        key: String,
        value: ByteArray,
    ): ByteArray {
        val keyBytes = key.toByteArray(StandardCharsets.UTF_8)
        val suffixLen = 1 + keyBytes.size + 1 + value.size + 1 // ' ' + key + '=' + value + '\n'
        var totalLen = suffixLen + 1
        while (true) {
            val lenStr = totalLen.toString().toByteArray(StandardCharsets.US_ASCII)
            if (lenStr.size + suffixLen == totalLen) {
                return ByteArrayOutputStream(totalLen)
                    .apply {
                        write(lenStr)
                        write(' '.code)
                        write(keyBytes)
                        write('='.code)
                        write(value)
                        write('\n'.code)
                    }.toByteArray()
            }
            totalLen = lenStr.size + suffixLen
        }
    }

    private fun buildRawTarHeader(
        name: String,
        size: Long = 0L,
        rawSizeField: ByteArray? = null,
        typeFlag: Byte = '0'.code.toByte(),
        linkName: String = "",
        mode: Int = 0b111_101_101,
        rawModeField: ByteArray? = null,
        magic: String = "ustar\u0000",
        version: String = "00",
        prefixField: String = "",
    ): ByteArray {
        val header = ByteArray(512)
        putRawBytes(header, 0, 100, name.toByteArray(StandardCharsets.UTF_8))
        if (rawModeField != null) {
            System.arraycopy(rawModeField, 0, header, 100, minOf(rawModeField.size, 8))
        } else {
            putRawOctal(header, 100, 8, mode.toLong())
        }
        putRawOctal(header, 108, 8, 0L)
        putRawOctal(header, 116, 8, 0L)
        if (rawSizeField != null) {
            System.arraycopy(rawSizeField, 0, header, 124, minOf(rawSizeField.size, 12))
        } else {
            putRawOctal(header, 124, 12, size)
        }
        putRawOctal(header, 136, 12, 1_700_000_000L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag
        putRawBytes(header, 157, 100, linkName.toByteArray(StandardCharsets.UTF_8))
        putRawBytes(header, 257, 6, magic.toByteArray(StandardCharsets.US_ASCII))
        putRawBytes(header, 263, 2, version.toByteArray(StandardCharsets.US_ASCII))
        if (prefixField.isNotEmpty()) {
            putRawBytes(header, 345, 155, prefixField.toByteArray(StandardCharsets.UTF_8))
        }
        var checksum = 0L
        for (b in header) checksum += (b.toInt() and 0xFF)
        val oct = checksum.toString(8).padStart(6, '0')
        putRawBytes(header, 148, 6, oct.toByteArray(StandardCharsets.US_ASCII))
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    private fun putRawBytes(
        buf: ByteArray,
        offset: Int,
        maxLen: Int,
        bytes: ByteArray,
    ) {
        System.arraycopy(bytes, 0, buf, offset, minOf(bytes.size, maxLen))
    }

    private fun putRawOctal(
        buf: ByteArray,
        offset: Int,
        fieldLen: Int,
        value: Long,
    ) {
        val str = value.toString(8).padStart(fieldLen - 1, '0').toByteArray(StandardCharsets.US_ASCII)
        putRawBytes(buf, offset, fieldLen - 1, str)
        buf[offset + fieldLen - 1] = 0
    }

    private fun writeRawTarPadding(
        out: GZIPOutputStream,
        size: Long,
    ) {
        val rem = (size % 512L).toInt()
        if (rem != 0) {
            out.write(ByteArray(512 - rem))
        }
    }
}
