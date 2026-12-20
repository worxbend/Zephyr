package com.worxbend.zephyr.sdkman

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Native Kotlin implementation of upstream `sdkman-hooks` post-install layout normalization.
 * Never downloads or executes remote shell scripts.
 */
internal object SdkmanHookNormalizer {
    /**
     * Resolves the normalized candidate root directory inside [extractedRoot] and applies any
     * candidate/platform-specific structural normalization (such as macOS `.jdk/Contents/Home`
     * unwrapping or JMC `bin/jmc` relative symlink creation).
     *
     * Always returns a verified non-empty directory strictly contained within [extractedRoot].
     */
    fun normalize(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        extractedRoot: Path,
    ): Path {
        val canonicalRoot = extractedRoot.toRealPath(LinkOption.NOFOLLOW_LINKS)
        val topEntries = listEntries(canonicalRoot)
        if (topEntries.isEmpty()) {
            throw SdkmanArchiveException("Extracted archive for $candidate $version is empty.")
        }

        val unwrapped = unwrapSingleTopDirectory(canonicalRoot, topEntries)
        val normalized =
            when {
                candidate == "java" && platform.isMacOs -> normalizeMacOsJdkBundle(canonicalRoot, unwrapped)
                candidate == "jmc" -> normalizeJmcLayout(canonicalRoot, unwrapped, version, platform)
                else -> unwrapped
            }

        val verified = normalized.toRealPath(LinkOption.NOFOLLOW_LINKS)
        if (!verified.startsWith(canonicalRoot) || !Files.isDirectory(verified, LinkOption.NOFOLLOW_LINKS)) {
            throw SdkmanArchiveException("Normalized candidate root escaped staging boundary for $candidate $version.")
        }
        if (listEntries(verified).isEmpty()) {
            throw SdkmanArchiveException("Normalized candidate directory for $candidate $version is empty.")
        }
        return verified
    }

    private fun unwrapSingleTopDirectory(
        canonicalRoot: Path,
        topEntries: List<Path>,
    ): Path {
        // Ignore macOS AppleDouble/metadata clutter if present alongside a single real directory.
        val meaningful =
            topEntries.filterNot { entry ->
                val name = entry.fileName?.toString().orEmpty()
                name == "__MACOSX" || name == ".DS_Store"
            }
        if (meaningful.size == 1) {
            val single = meaningful.single()
            if (!Files.isSymbolicLink(single) && Files.isDirectory(single, LinkOption.NOFOLLOW_LINKS)) {
                return single
            }
        }
        return canonicalRoot
    }

    private fun normalizeMacOsJdkBundle(
        canonicalRoot: Path,
        candidateRoot: Path,
    ): Path {
        // Matches upstream `java_post_osx_tarball.scala.txt`:
        // Detect bundle (`*.jdk/Contents/Home` or `<dir>/Contents/Home`) vs flat Linux-style root.
        val directBundleHome = candidateRoot.resolve("Contents").resolve("Home")
        if (isSafeDirectoryInside(canonicalRoot, directBundleHome)) {
            return directBundleHome
        }
        val nestedJdkBundle =
            listEntries(candidateRoot)
                .firstOrNull { child ->
                    !Files.isSymbolicLink(child) &&
                        Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) &&
                        isSafeDirectoryInside(canonicalRoot, child.resolve("Contents").resolve("Home"))
                }?.resolve("Contents")
                ?.resolve("Home")
        return nestedJdkBundle ?: candidateRoot
    }

    private fun normalizeJmcLayout(
        canonicalRoot: Path,
        candidateRoot: Path,
        version: String,
        platform: SdkmanPlatform,
    ): Path {
        // Matches upstream `jmc_post_unix_tarball` / `jmc_post_win_zip` / `jmc_relocate_*`.
        val vendor = version.substringAfterLast('-', missingDelimiterValue = "").lowercase()
        val executableRelativePath = jmcExecutableRelativePath(vendor, platform)
        val expectedBinary = candidateRoot.resolve(executableRelativePath).normalize()
        if (!expectedBinary.startsWith(canonicalRoot) ||
            !Files.exists(expectedBinary, LinkOption.NOFOLLOW_LINKS)
        ) {
            // If an archive already ships bin/jmc (or uses a different layout), leave it intact without fabricating a broken link.
            return candidateRoot
        }
        val binDir = candidateRoot.resolve("bin")
        if (Files.isSymbolicLink(binDir)) {
            throw SdkmanArchiveException("JMC archive contains an unsafe symlinked bin directory.")
        }
        if (!Files.exists(binDir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(binDir)
        }
        val jmcLink = binDir.resolve("jmc")
        if (!Files.exists(jmcLink, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(jmcLink)) {
            val relativeTarget = Path.of("..").resolve(executableRelativePath)
            Files.createSymbolicLink(jmcLink, relativeTarget)
        }
        return candidateRoot
    }

    internal fun jmcExecutableRelativePath(
        vendor: String,
        platform: SdkmanPlatform,
    ): String =
        when {
            vendor == "zulu" && platform.isMacOs -> "Azul Mission Control.app/Contents/MacOS/zmc"
            vendor == "zulu" && platform.isWindows -> "Azul Mission Control/zmc.exe"
            vendor == "zulu" -> "Azul Mission Control/zmc"
            platform.isMacOs -> "JDK Mission Control.app/Contents/MacOS/jmc"
            platform.isWindows -> "JDK Mission Control/jmc.exe"
            else -> "JDK Mission Control/jmc"
        }

    private fun isSafeDirectoryInside(
        canonicalRoot: Path,
        candidate: Path,
    ): Boolean {
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(candidate)) {
            return false
        }
        if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            candidate.toRealPath(LinkOption.NOFOLLOW_LINKS).startsWith(canonicalRoot)
        } catch (_: IOException) {
            false
        }
    }

    private fun listEntries(directory: Path): List<Path> =
        Files.list(directory).use { stream ->
            stream.toList().sortedBy { it.fileName?.toString().orEmpty() }
        }
}
