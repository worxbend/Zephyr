package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import okio.Path.Companion.toPath
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import kotlin.io.path.deleteIfExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JvmCandidateMetadataCacheStoreTest {
    @Test
    fun replacementDoesNotFollowDestinationSymlink() {
        val root = sdkmanTestDirectory("zephyr-cache-link-")
        try {
            val target = root.resolve("external")
            val path = root.resolve("catalog.cache")
            Files.writeString(target, "external fixture")
            Files.createSymbolicLink(path, target)
            JvmCandidateMetadataCacheStore(path) { 42L }.save(emptyList())
            assertEquals("external fixture", Files.readString(target))
            assertEquals(false, Files.isSymbolicLink(path))
            assertEquals(42L, JvmCandidateMetadataCacheStore(path).load()?.cachedAtEpochMillis)
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun failedAtomicReplacementRetainsPriorCacheAndRemovesTemporaryFile() {
        val root = sdkmanTestDirectory("zephyr-cache-failure-")
        try {
            val path = root.resolve("catalog.cache")
            JvmCandidateMetadataCacheStore(path) { 42L }.save(emptyList())
            val before = Files.readAllBytes(path)
            JvmCandidateMetadataCacheStore(path, replace = { _, _ -> throw java.io.IOException("synthetic failure") }) { 99L }
                .save(emptyList())
            kotlin.test.assertContentEquals(before, Files.readAllBytes(path))
            assertEquals(42L, JvmCandidateMetadataCacheStore(path).load()?.cachedAtEpochMillis)
            Files.list(root).use { assertEquals(listOf(path), it.toList()) }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun rejectsSymlinkedCacheDirectoryWithoutExternalWrites() {
        val root = sdkmanTestDirectory("zephyr-cache-parent-")
        try {
            val outside = root.resolve("outside")
            Files.createDirectory(outside)
            Files.createSymbolicLink(root.resolve("zephyr"), outside)
            JvmCandidateMetadataCacheStore(root.resolve("zephyr/catalog.cache")).save(emptyList())
            Files.list(outside).use { assertEquals(0L, it.count()) }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun oversizedCacheIsIgnoredWithoutChangingItsBytes() {
        val root = sdkmanTestDirectory("zephyr-cache-size-")
        try {
            val path = root.resolve("catalog.cache")
            val content = "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" + "\n".repeat(8 * 1_024 * 1_024)
            Files.writeString(path, content)

            assertEquals(null, JvmCandidateMetadataCacheStore(path).load())
            assertEquals(content.length.toLong(), Files.size(path))
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun oversizedReplacementRetainsPreviousCacheAndCleansTemporaryFile() {
        val root = sdkmanTestDirectory("zephyr-cache-save-size-")
        try {
            val path = root.resolve("catalog.cache")
            val store = JvmCandidateMetadataCacheStore(path) { 42L }
            store.save(emptyList())
            val before = Files.readAllBytes(path)
            val item = CandidateCatalogItem("java", "Java", null, "x".repeat(7 * 1_024 * 1_024), null, CandidateKind.Sdk, false)

            store.save(listOf(item))

            kotlin.test.assertContentEquals(before, Files.readAllBytes(path))
            Files.list(root).use { assertEquals(listOf(path), it.toList()) }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun cacheRoundTripsMetadataAndTimestampDeterministically() {
        val root = sdkmanTestDirectory("zephyr-catalog-")
        val path = root.resolve("catalog.cache")
        try {
            val items =
                listOf(
                    CandidateCatalogItem(
                        name = "gradle",
                        displayName = "Gradle",
                        stableVersion = "8.14",
                        description = "Build automation\twith unicode ✓",
                        websiteUrl = "https://gradle.org",
                        kind = CandidateKind.Sdk,
                        isInstalled = true,
                    ),
                )
            val store = JvmCandidateMetadataCacheStore(path) { 42L }

            store.save(items)

            val loaded = store.load()!!
            assertEquals(42L, loaded.cachedAtEpochMillis)
            assertEquals(items.map { it.copy(isInstalled = false) }, loaded.items)
            assertEquals(
                renderCandidateCache(loaded),
                renderCandidateCache(parseCandidateCache(renderCandidateCache(loaded))),
            )
        } finally {
            path.deleteIfExists()
            Files.delete(root)
        }
    }

    @Test
    fun defaultCandidateCachePathFallsBackForRelativeOrInvalidXdgCacheHome() {
        val fallback = Path.of("/home/tester", ".cache", "zephyr", "candidate-catalog-v1.cache")
        assertEquals(fallback, defaultCandidateCachePath(xdgCacheHome = "relative/cache", userHome = "/home/tester"))
        assertEquals(fallback, defaultCandidateCachePath(xdgCacheHome = "bad\u0000cache", userHome = "/home/tester"))
        assertEquals(
            Path.of("/var/tmp/xdg-cache/zephyr/candidate-catalog-v1.cache"),
            defaultCandidateCachePath(xdgCacheHome = "/var/tmp/xdg-cache", userHome = "/home/tester"),
        )
    }

    @Test
    fun defaultCandidateCachePathRejectsMissingOrBlankUserHome() {
        assertFailsWith<IllegalArgumentException> { defaultCandidateCachePath(xdgCacheHome = null, userHome = null) }
        assertFailsWith<IllegalArgumentException> { defaultCandidateCachePath(xdgCacheHome = null, userHome = "   ") }
    }

    @Test
    fun toleratesPreExistingSymlinkedAncestorAndAppliesOwnerOnlyPermissions() {
        val root = sdkmanTestDirectory("zephyr-cache-ancestor-")
        try {
            val realHome = Files.createDirectories(root.resolve("var-home/alice"))
            val linkedHome = root.resolve("home")
            Files.createSymbolicLink(linkedHome, root.resolve("var-home"))

            val cachePath = linkedHome.resolve("alice/.cache/zephyr/catalog.cache")
            val item = CandidateCatalogItem("java", "Java", "21.0.5-tem", "JDK", "https://adoptium.net", CandidateKind.Jdk, false)
            val store = JvmCandidateMetadataCacheStore(cachePath) { 77L }

            assertEquals(null, store.load())
            store.save(listOf(item))

            val loaded = store.load()!!
            assertEquals(77L, loaded.cachedAtEpochMillis)
            assertEquals(listOf(item), loaded.items)

            val expectedDirPermissions =
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                )
            val expectedFilePermissions = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            assertEquals(expectedDirPermissions, Files.getPosixFilePermissions(realHome.resolve(".cache")))
            assertEquals(expectedDirPermissions, Files.getPosixFilePermissions(realHome.resolve(".cache/zephyr")))
            assertEquals(expectedFilePermissions, Files.getPosixFilePermissions(realHome.resolve(".cache/zephyr/catalog.cache")))
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun validateCacheParentHandlesConcurrentDirectoryCreationAndRejectsRacingSymlink() {
        val root = sdkmanTestDirectory("zephyr-cache-concurrent-")
        try {
            val concurrentTarget = root.resolve("nested/zephyr")
            val resolved =
                validateCacheParent(
                    parent = concurrentTarget,
                    create = true,
                    createDirectory = { dir ->
                        Files.createDirectory(dir)
                        throw FileAlreadyExistsException(dir.toString())
                    },
                )
            assertEquals(concurrentTarget.toRealPath(), resolved)

            val outside = Files.createDirectory(root.resolve("outside"))
            val racedSymlinkTarget = root.resolve("raced/zephyr")
            assertFailsWith<IllegalArgumentException> {
                validateCacheParent(
                    parent = racedSymlinkTarget,
                    create = true,
                    createDirectory = { dir ->
                        Files.createSymbolicLink(dir, outside)
                        throw FileAlreadyExistsException(dir.toString())
                    },
                )
            }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun parseCandidateCacheRejectsInvalidUtf8NegativeTimestampAndInvalidFields() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val invalidUtf8 = encoder.encodeToString(byteArrayOf(0xc3.toByte(), 0x28))
        val validName = encoder.encodeToString("java".toByteArray())
        val validDisplay = encoder.encodeToString("Java".toByteArray())

        assertFailsWith<IllegalArgumentException> {
            parseCandidateCache("zephyr-candidate-cache=1\ncached-at-epoch-millis=-1\n")
        }
        assertFailsWith<IllegalArgumentException> {
            parseCandidateCache("zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n$invalidUtf8\t$validDisplay\t-\t-\t-\tSdk\n")
        }
        assertFailsWith<IllegalArgumentException> {
            parseCandidateCache("zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n$validName\t$invalidUtf8\t-\t-\t-\tSdk\n")
        }
        assertFailsWith<IllegalArgumentException> {
            val badName = encoder.encodeToString("../evil".toByteArray())
            parseCandidateCache("zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n$badName\t$validDisplay\t-\t-\t-\tSdk\n")
        }
        assertFailsWith<IllegalArgumentException> {
            val blankDisplay = encoder.encodeToString("   ".toByteArray())
            parseCandidateCache("zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n$validName\t$blankDisplay\t-\t-\t-\tSdk\n")
        }
        assertFailsWith<IllegalArgumentException> {
            val controlVersion = encoder.encodeToString("21.0\n-tem".toByteArray())
            val cache =
                "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                    "$validName\t$validDisplay\t$controlVersion\t-\t-\tSdk\n"
            parseCandidateCache(cache)
        }
    }

    @Test
    fun rejectsSymlinkedOrNonDirectoryExistingAnchorWhenCreatingMissingCacheSubdirectories() {
        val root = sdkmanTestDirectory("zephyr-cache-anchor-link-")
        try {
            val outside = Files.createDirectory(root.resolve("outside"))
            val symlinkAnchor = root.resolve("cache-link")
            Files.createSymbolicLink(symlinkAnchor, outside)

            assertFailsWith<IllegalArgumentException> {
                validateCacheParent(symlinkAnchor.resolve("zephyr/nested"), create = true)
            }
            JvmCandidateMetadataCacheStore(symlinkAnchor.resolve("zephyr/catalog.cache")).save(emptyList())
            Files.list(outside).use { assertEquals(0L, it.count()) }

            val fileAnchor = Files.writeString(root.resolve("not-a-directory"), "fixture")
            assertFailsWith<IllegalArgumentException> {
                validateCacheParent(fileAnchor.resolve("zephyr"), create = true)
            }

            val danglingAnchor = root.resolve("dangling-link")
            Files.createSymbolicLink(danglingAnchor, root.resolve("does-not-exist"))
            assertFailsWith<IllegalArgumentException> {
                validateCacheParent(danglingAnchor.resolve("zephyr"), create = true)
            }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun saveRethrowsNonExceptionThrowableAndAttachesSuppressedTemporaryCleanupFailure() {
        val root = sdkmanTestDirectory("zephyr-cache-error-")
        try {
            val path = root.resolve("catalog.cache")
            val store =
                JvmCandidateMetadataCacheStore(
                    path = path,
                    replace = { _, _ -> throw AssertionError("fatal cache move error") },
                    deleteTemporary = { throw java.io.IOException("cleanup failure") },
                ) { 42L }

            val error = assertFailsWith<AssertionError> { store.save(emptyList()) }
            assertEquals("fatal cache move error", error.message)
            assertEquals(listOf("cleanup failure"), error.suppressed.map { it.message })
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun parseCandidateCacheRejectsDisplayNameControlCharactersAndInvalidWebsiteUrls() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val validName = encoder.encodeToString("gradle".toByteArray())
        val validDisplay = encoder.encodeToString("Gradle".toByteArray())

        for (badDisplay in listOf("Gradle\nNext", "Gradle\u0000", "Gradle\u007F", "Gradle\u0085")) {
            val encodedDisplay = encoder.encodeToString(badDisplay.toByteArray())
            assertFailsWith<IllegalArgumentException>("Expected rejection for displayName '$badDisplay'") {
                parseCandidateCache(
                    "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                        "$validName\t$encodedDisplay\t-\t-\t-\tSdk\n",
                )
            }
        }

        val invalidUrls =
            listOf(
                "javascript:alert(1)",
                "file:///etc/passwd",
                "ftp://gradle.org",
                "https://",
                "http://",
                "https:///path",
                "https://:8080/path",
                "https://user@/path",
                "https://gradle.org/with space",
                " https://gradle.org",
                "https://gradle.org/\nnewline",
                "https://gradle.org/\u0000null",
                "https://gradle.org/\u007Fdel",
            )
        for (badUrl in invalidUrls) {
            val encodedUrl = encoder.encodeToString(badUrl.toByteArray())
            assertFailsWith<IllegalArgumentException>("Expected rejection for websiteUrl '$badUrl'") {
                parseCandidateCache(
                    "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                        "$validName\t$validDisplay\t-\t-\t$encodedUrl\tSdk\n",
                )
            }
        }

        for (validUrl in listOf("https://gradle.org/releases", "http://sdkman.io")) {
            val encodedUrl = encoder.encodeToString(validUrl.toByteArray())
            val parsed =
                parseCandidateCache(
                    "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                        "$validName\t$validDisplay\t-\t-\t$encodedUrl\tSdk\n",
                )
            assertEquals(validUrl, parsed.items.single().websiteUrl)
        }
    }

    @Test
    fun saveLogsTemporaryCleanupFailureWhenSaveExceptionIsSwallowed() {
        val root = sdkmanTestDirectory("zephyr-cache-cleanup-log-")
        val originalErr = System.err
        val captured = ByteArrayOutputStream()
        try {
            val path = root.resolve("catalog.cache")
            JvmCandidateMetadataCacheStore(path) { 42L }.save(emptyList())
            val store =
                JvmCandidateMetadataCacheStore(
                    path = path,
                    replace = { _, _ -> throw java.io.IOException("synthetic move failure") },
                    deleteTemporary = { throw java.io.IOException("synthetic temp cleanup failure") },
                ) { 99L }

            System.setErr(PrintStream(captured, true, StandardCharsets.UTF_8))
            store.save(emptyList())

            val output = captured.toString(StandardCharsets.UTF_8)
            assertTrue("synthetic move failure" in output, "Expected primary move failure in warning log: $output")
            assertTrue("synthetic temp cleanup failure" in output, "Expected cleanup failure in warning log: $output")
            assertEquals(42L, JvmCandidateMetadataCacheStore(path).load()?.cachedAtEpochMillis)
        } finally {
            System.setErr(originalErr)
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun saveRethrowsFatalCleanupThrowableAfterSwallowedSaveException() {
        val root = sdkmanTestDirectory("zephyr-cache-cleanup-error-")
        try {
            val path = root.resolve("catalog.cache")
            val store =
                JvmCandidateMetadataCacheStore(
                    path = path,
                    replace = { _, _ -> throw java.io.IOException("synthetic move failure") },
                    deleteTemporary = { throw AssertionError("fatal temp cleanup error") },
                ) { 99L }

            val error = assertFailsWith<AssertionError> { store.save(emptyList()) }
            assertEquals("fatal temp cleanup error", error.message)
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }

    @Test
    fun parseCandidateCacheRejectsEmbeddedUserinfoAndOversizedWebsiteUrls() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val validName = encoder.encodeToString("gradle".toByteArray())
        val validDisplay = encoder.encodeToString("Gradle".toByteArray())
        val maxLengthUrl = "https://gradle.org/" + "a".repeat(2_048 - "https://gradle.org/".length)
        val oversizedUrl = maxLengthUrl + "a"

        val rejectedUrls =
            listOf(
                "https://user:pass@gradle.org/releases",
                "https://user@gradle.org",
                "https://@gradle.org/releases",
                "http://token@sdkman.io/path",
                oversizedUrl,
            )
        for (badUrl in rejectedUrls) {
            val encodedUrl = encoder.encodeToString(badUrl.toByteArray())
            assertFailsWith<IllegalArgumentException>("Expected rejection for websiteUrl '$badUrl'") {
                parseCandidateCache(
                    "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                        "$validName\t$validDisplay\t-\t-\t$encodedUrl\tSdk\n",
                )
            }
        }

        val acceptedUrls =
            listOf(
                maxLengthUrl,
                "https://gradle.org/@team/releases",
                "http://sdkman.io:8080/candidates",
            )
        for (validUrl in acceptedUrls) {
            val encodedUrl = encoder.encodeToString(validUrl.toByteArray())
            val parsed =
                parseCandidateCache(
                    "zephyr-candidate-cache=1\ncached-at-epoch-millis=42\n" +
                        "$validName\t$validDisplay\t-\t-\t$encodedUrl\tSdk\n",
                )
            assertEquals(validUrl, parsed.items.single().websiteUrl)
        }
    }

    @Test
    fun saveRejectsMalformedPayloadWithoutOverwritingHealthyCache() {
        val root = sdkmanTestDirectory("zephyr-cache-write-parity-")
        try {
            val path = root.resolve("catalog.cache")
            val healthy =
                listOf(
                    CandidateCatalogItem(
                        name = "gradle",
                        displayName = "Gradle",
                        stableVersion = "8.14",
                        description = "Build tool",
                        websiteUrl = "https://gradle.org",
                        kind = CandidateKind.Sdk,
                        isInstalled = false,
                    ),
                )
            val store = JvmCandidateMetadataCacheStore(path) { 42L }
            store.save(healthy)
            val before = Files.readAllBytes(path)

            val malformedPayloads =
                listOf(
                    listOf(healthy.single().copy(name = "../evil")),
                    listOf(healthy.single().copy(displayName = "   ")),
                    listOf(healthy.single().copy(displayName = "Gradle\u0007")),
                    listOf(healthy.single().copy(stableVersion = "8.14\nnext")),
                    listOf(healthy.single().copy(websiteUrl = "https://user:pass@gradle.org")),
                    listOf(healthy.single(), healthy.single().copy(displayName = "Duplicate")),
                )
            malformedPayloads.forEach { payload ->
                JvmCandidateMetadataCacheStore(path) { 99L }.save(payload)
                kotlin.test.assertContentEquals(before, Files.readAllBytes(path))
            }

            JvmCandidateMetadataCacheStore(path) { -1L }.save(healthy)
            kotlin.test.assertContentEquals(before, Files.readAllBytes(path))
            assertEquals(42L, store.load()?.cachedAtEpochMillis)
            assertEquals(healthy, store.load()?.items)
            Files.list(root).use { assertEquals(listOf(path), it.toList()) }
        } finally {
            okio.FileSystem.SYSTEM.deleteRecursively(root.toString().toPath())
        }
    }
}
