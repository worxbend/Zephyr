package com.worxbend.zephyr.sdkman

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * Native Kotlin implementation of upstream `sdkman-hooks` post-install layout normalization.
 * Never downloads or executes remote shell scripts.
 */
internal object SdkmanHookNormalizer {
    private val JMC_VENDOR_BUNDLE_DIRS =
        setOf(
            "JDK Mission Control",
            "JDK Mission Control.app",
            "Azul Mission Control",
            "Azul Mission Control.app",
        )

    /**
     * Resolves the normalized candidate root directory inside [extractedRoot] and applies any
     * candidate/platform-specific structural normalization (such as macOS `.jdk/Contents/Home`
     * unwrapping or JMC `bin/jmc` relative symlink creation).
     *
     * Always returns a verified non-empty directory strictly contained within [extractedRoot]
     * whose entire symlink tree resolves within the returned root.
     */
    suspend fun normalize(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        extractedRoot: Path,
    ): Path =
        try {
            val context = currentCoroutineContext()
            context.ensureActive()
            val canonicalRoot =
                try {
                    extractedRoot.toRealPath()
                } catch (exception: IOException) {
                    throw SdkmanArchiveException(
                        "Unable to canonicalize extraction root for $candidate $version.",
                        exception,
                    )
                }
            if (!Files.isDirectory(canonicalRoot)) {
                throw SdkmanArchiveException("Extraction root for $candidate $version is not a directory.")
            }
            val topEntries = listEntries(canonicalRoot)
            if (topEntries.isEmpty()) {
                throw SdkmanArchiveException("Extracted archive for $candidate $version is empty.")
            }

            val directMacOsBundleHome =
                if (candidate == "java" && platform.isMacOs) {
                    val directContentsHome = canonicalRoot.resolve("Contents").resolve("Home")
                    if (isSafeDirectoryInside(canonicalRoot, directContentsHome)) {
                        verifyContainedNoSymlinkPath(canonicalRoot, directContentsHome)
                    } else {
                        null
                    }
                } else {
                    null
                }
            val normalized =
                when {
                    directMacOsBundleHome != null -> {
                        directMacOsBundleHome
                    }

                    candidate == "jmc" -> {
                        val unwrapped = unwrapJmcTopDirectory(canonicalRoot, topEntries, version, platform)
                        normalizeJmcLayout(canonicalRoot, unwrapped, version, platform)
                    }

                    candidate == "java" && platform.isMacOs -> {
                        val unwrapped = unwrapSingleTopDirectory(canonicalRoot, topEntries)
                        normalizeMacOsJdkBundle(canonicalRoot, unwrapped)
                    }

                    else -> {
                        unwrapSingleTopDirectory(canonicalRoot, topEntries)
                    }
                }

            val verified = verifyContainedNoSymlinkPath(canonicalRoot, normalized)
            if (!Files.isDirectory(verified, LinkOption.NOFOLLOW_LINKS)) {
                throw SdkmanArchiveException("Normalized candidate root is not a directory for $candidate $version.")
            }
            if (listEntries(verified).isEmpty()) {
                throw SdkmanArchiveException("Normalized candidate directory for $candidate $version is empty.")
            }
            verifySymlinkTreeContained(verified, checkActive = context::ensureActive)
            verified
        } catch (exception: SdkmanArchiveException) {
            throw exception
        } catch (exception: InvalidPathException) {
            throw SdkmanArchiveException(
                "Invalid path while normalizing $candidate $version: ${exception.message ?: "invalid path"}",
                exception,
            )
        } catch (exception: IOException) {
            throw SdkmanArchiveException(
                "Filesystem I/O error while normalizing $candidate $version: ${exception.message ?: "I/O error"}",
                exception,
            )
        }

    private fun meaningfulTopEntries(topEntries: List<Path>): List<Path> =
        topEntries.filterNot { entry ->
            val name = entry.fileName?.toString().orEmpty()
            name == "__MACOSX" || name == ".DS_Store"
        }

    private fun unwrapSingleTopDirectory(
        canonicalRoot: Path,
        topEntries: List<Path>,
    ): Path {
        // Ignore macOS AppleDouble/metadata clutter if present alongside a single real directory.
        val meaningful = meaningfulTopEntries(topEntries)
        if (meaningful.size == 1) {
            val single = meaningful.single()
            if (!Files.isSymbolicLink(single) && Files.isDirectory(single, LinkOption.NOFOLLOW_LINKS)) {
                return single
            }
        }
        return canonicalRoot
    }

    private fun unwrapJmcTopDirectory(
        canonicalRoot: Path,
        topEntries: List<Path>,
        version: String,
        platform: SdkmanPlatform,
    ): Path {
        val vendor = version.substringAfterLast('-', missingDelimiterValue = "").lowercase()
        val executableRelativePath = jmcExecutableRelativePath(vendor, platform)
        val directBinary = canonicalRoot.resolve(executableRelativePath).normalize()
        if (directBinary.startsWith(canonicalRoot) &&
            (Files.exists(directBinary, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directBinary))
        ) {
            return canonicalRoot
        }
        val meaningful = meaningfulTopEntries(topEntries)
        if (meaningful.size == 1) {
            val single = meaningful.single()
            val singleName = single.fileName?.toString().orEmpty()
            if (singleName in JMC_VENDOR_BUNDLE_DIRS) {
                return canonicalRoot
            }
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
        val verifiedCandidateRoot = verifyContainedNoSymlinkPath(canonicalRoot, candidateRoot)
        val vendor = version.substringAfterLast('-', missingDelimiterValue = "").lowercase()
        val executableRelativePath = jmcExecutableRelativePath(vendor, platform)
        val expectedBinary = verifiedCandidateRoot.resolve(executableRelativePath).normalize()
        if (!expectedBinary.startsWith(verifiedCandidateRoot) || !expectedBinary.startsWith(canonicalRoot)) {
            throw SdkmanArchiveException("JMC executable path escaped candidate root: $executableRelativePath")
        }

        // Verify every ancestor component inside candidateRoot is a non-symlink directory, and that
        // expectedBinary itself is a regular non-symlink file.
        val relative = verifiedCandidateRoot.relativize(expectedBinary)
        val nameCount = relative.nameCount
        var current = verifiedCandidateRoot
        for (index in 0 until nameCount) {
            current = current.resolve(relative.getName(index))
            val isFinal = index == nameCount - 1
            if (Files.isSymbolicLink(current)) {
                throw SdkmanArchiveException("JMC executable path traverses symbolic link: $executableRelativePath")
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                // If an archive already ships bin/jmc (or uses a different layout), leave it intact without fabricating a broken link.
                return verifiedCandidateRoot
            }
            if (isFinal) {
                if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw SdkmanArchiveException("JMC executable is not a regular file: $executableRelativePath")
                }
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                return verifiedCandidateRoot
            }
        }

        val realBinary = verifyContainedNoSymlinkPath(verifiedCandidateRoot, expectedBinary)
        if (!realBinary.startsWith(canonicalRoot)) {
            throw SdkmanArchiveException("JMC executable escaped staging root: $executableRelativePath")
        }
        if (!platform.isWindows) {
            ensureExecutablePosixPermissions(realBinary)
        }

        val binDir = verifiedCandidateRoot.resolve("bin")
        if (Files.isSymbolicLink(binDir)) {
            throw SdkmanArchiveException("JMC archive contains an unsafe symlinked bin directory.")
        }
        if (Files.exists(binDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(binDir, LinkOption.NOFOLLOW_LINKS)) {
                throw SdkmanArchiveException("JMC archive contains a non-directory entry at 'bin'.")
            }
        } else {
            try {
                Files.createDirectory(binDir)
            } catch (exception: IOException) {
                throw SdkmanArchiveException(
                    "Unable to create JMC bin directory for $version: ${exception.message ?: "I/O error"}",
                    exception,
                )
            }
        }
        val jmcLink = binDir.resolve("jmc")
        if (!Files.exists(jmcLink, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(jmcLink)) {
            try {
                val relativeTarget = Path.of("..").resolve(executableRelativePath)
                Files.createSymbolicLink(jmcLink, relativeTarget)
            } catch (exception: InvalidPathException) {
                throw SdkmanArchiveException(
                    "Invalid JMC executable symlink target '$executableRelativePath' for $version: ${exception.message ?: "invalid path"}",
                    exception,
                )
            } catch (exception: IOException) {
                throw SdkmanArchiveException(
                    "Unable to create JMC executable symlink for $version: ${exception.message ?: "I/O error"}",
                    exception,
                )
            }
        }
        return verifiedCandidateRoot
    }

    private fun ensureExecutablePosixPermissions(binary: Path) {
        runCatching {
            val perms = Files.getPosixFilePermissions(binary, LinkOption.NOFOLLOW_LINKS).toMutableSet()
            perms += PosixFilePermission.OWNER_READ
            perms += PosixFilePermission.OWNER_EXECUTE
            if (PosixFilePermission.GROUP_READ in perms) {
                perms += PosixFilePermission.GROUP_EXECUTE
            }
            if (PosixFilePermission.OTHERS_READ in perms) {
                perms += PosixFilePermission.OTHERS_EXECUTE
            }
            Files.setPosixFilePermissions(binary, perms)
        }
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
        val normalized = candidate.toAbsolutePath().normalize()
        if (!normalized.startsWith(canonicalRoot)) {
            return false
        }
        if (normalized != canonicalRoot) {
            val relative = canonicalRoot.relativize(normalized)
            var current = canonicalRoot
            for (part in relative) {
                current = current.resolve(part)
                if (Files.isSymbolicLink(current) || !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
            }
        }
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        return try {
            val real = normalized.toRealPath()
            real.startsWith(canonicalRoot) && real == normalized
        } catch (_: IOException) {
            false
        }
    }

    private fun listEntries(directory: Path): List<Path> =
        try {
            Files.list(directory).use { stream ->
                stream.toList().sortedBy { it.fileName?.toString().orEmpty() }
            }
        } catch (exception: IOException) {
            throw SdkmanArchiveException(
                "Unable to inspect extracted directory '$directory': ${exception.message ?: "I/O error"}",
                exception,
            )
        }
}
