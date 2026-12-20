package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal class SdkmanFilesystemManager {
    /**
     * Ensures [sdkmanHome] has the canonical SDKMAN directory layout (`candidates/`, `etc/`, `var/`,
     * `var/metadata/`, `tmp/`, `ext/`) without touching any existing CLI files or user extensions.
     */
    fun bootstrapStandaloneHome(
        sdkmanHome: Path,
        platform: SdkmanPlatform,
    ) {
        val normalizedHome = sdkmanHome.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(normalizedHome)) {
            throw IOException("Refusing to initialize symlinked SDKMAN home directory.")
        }
        if (Files.exists(normalizedHome, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(normalizedHome, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("SDKMAN home path exists and is not a directory.")
        }
        Files.createDirectories(normalizedHome)
        val canonicalHome = normalizedHome.toRealPath(LinkOption.NOFOLLOW_LINKS)
        for (dirName in listOf("candidates", "etc", "ext", "tmp", "var")) {
            ensureSafeSubdirectory(canonicalHome, dirName)
        }
        val varDir = canonicalHome.resolve("var")
        ensureSafeSubdirectory(varDir, "metadata")

        val platformFile = varDir.resolve("platform")
        if (!Files.exists(platformFile, LinkOption.NOFOLLOW_LINKS)) {
            writeAtomicText(platformFile, "${platform.apiCode}\n")
        }
        val configFile = canonicalHome.resolve("etc").resolve("config")
        if (!Files.exists(configFile, LinkOption.NOFOLLOW_LINKS)) {
            writeAtomicText(configFile, SdkmanConfig.defaultConfigContent())
        }
    }

    fun readInstalledCliVersion(sdkmanHome: Path): String? {
        val varDir = sdkmanHome.resolve("var")
        if (Files.isSymbolicLink(varDir)) return null
        val versionFile = varDir.resolve("version")
        return try {
            AtomicDocumentStore(versionFile)
                .read()
                ?.lineSequence()
                ?.firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.take(MAX_VERSION_STRING_LENGTH)
                ?.takeIf(String::isNotBlank)
        } catch (_: Exception) {
            null
        }
    }

    fun writeCandidatesCache(
        sdkmanHome: Path,
        candidateIds: List<String>,
    ) {
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val varDir = ensureSafeSubdirectory(canonicalHome, "var")
        val target = varDir.resolve("candidates")
        val content = candidateIds.joinToString(",")
        writeAtomicText(target, content)
    }

    fun writeMetadataHeaders(
        sdkmanHome: Path,
        candidate: String,
        version: String,
        headers: Map<String, String>,
    ) {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid candidate identifier." }
        require(isValidSdkmanVersion(version)) { "Invalid version identifier." }
        if (headers.isEmpty()) return
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val varDir = ensureSafeSubdirectory(canonicalHome, "var")
        val metadataDir = ensureSafeSubdirectory(varDir, "metadata")
        val target = metadataDir.resolve("$candidate-$version.headers")
        val content =
            headers.entries
                .sortedBy { it.key.lowercase() }
                .joinToString("\n", postfix = "\n") { (k, v) -> "$k: $v" }
        writeAtomicText(target, content)
    }

    private fun writeAtomicText(
        target: Path,
        content: String,
    ) {
        try {
            AtomicDocumentStore(target).replace(content)
        } catch (exception: IllegalStateException) {
            throw IOException("Unable to atomically write ${target.fileName}: ${exception.message}", exception)
        }
    }

    fun createOperationStagingDir(
        sdkmanHome: Path,
        operationId: String = UUID.randomUUID().toString(),
    ): Path {
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val tmpDir = ensureSafeSubdirectory(canonicalHome, "tmp")
        val stageRoot = ensureSafeSubdirectory(tmpDir, "stage")
        val opDir = stageRoot.resolve("op-$operationId")
        Files.createDirectories(opDir)
        return opDir
    }

    fun promoteStagedVersion(
        sdkmanHome: Path,
        candidate: String,
        version: String,
        normalizedSource: Path,
    ) {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid candidate identifier." }
        require(isValidSdkmanVersion(version)) { "Invalid version identifier." }
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val candidatesDir = ensureSafeSubdirectory(canonicalHome, "candidates")
        val candidateDir = ensureSafeSubdirectory(candidatesDir, candidate)
        val destination = candidateDir.resolve(version)
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(destination)) {
            throw IOException("Target version directory already exists: $candidate/$version")
        }
        val canonicalSource = normalizedSource.toRealPath(LinkOption.NOFOLLOW_LINKS)
        if (!canonicalSource.startsWith(canonicalHome)) {
            throw IOException("Staged source directory escaped SDKMAN home trust boundary.")
        }
        try {
            Files.move(canonicalSource, destination, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(canonicalSource, destination)
        }
    }

    /**
     * Atomically switches `$SDKMAN_DIR/candidates/<candidate>/current` to a relative symlink pointing
     * to `<version>`, matching `ln -s "${version}" .../current` with zero window where `current` is absent.
     */
    fun setDefaultLink(
        sdkmanHome: Path,
        candidate: String,
        version: String,
    ) {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid candidate identifier." }
        require(isValidSdkmanVersion(version)) { "Invalid version identifier." }
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val candidatesDir = requireExistingSafeDirectory(canonicalHome.resolve("candidates"), "candidates")
        val candidateDir = requireExistingSafeDirectory(candidatesDir.resolve(candidate), candidate)
        val versionDir = candidateDir.resolve(version)
        if (Files.isSymbolicLink(versionDir) || !Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Installed version directory not found or unsafe: $candidate/$version")
        }

        val currentLink = candidateDir.resolve("current")
        if (Files.exists(currentLink, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(currentLink)) {
            throw IOException("SDKMAN current entry for $candidate is not a symbolic link.")
        }
        val tempLink = candidateDir.resolve(".current.${UUID.randomUUID()}.tmp")
        try {
            Files.createSymbolicLink(tempLink, Path.of(version))
            try {
                Files.move(
                    tempLink,
                    currentLink,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempLink, currentLink, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(tempLink) }
            throw failure
        }
    }

    /**
     * Safely removes `$SDKMAN_DIR/candidates/<candidate>/<version>` without following symlinks.
     * If [removeCurrentIfPointingToVersion] is true and `current` resolves to `<version>`, unlinks `current` first.
     */
    fun uninstallVersion(
        sdkmanHome: Path,
        candidate: String,
        version: String,
        removeCurrentIfPointingToVersion: Boolean = false,
    ) {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid candidate identifier." }
        require(isValidSdkmanVersion(version)) { "Invalid version identifier." }
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val candidatesDir = requireExistingSafeDirectory(canonicalHome.resolve("candidates"), "candidates")
        val candidateDir = requireExistingSafeDirectory(candidatesDir.resolve(candidate), candidate)
        val versionDir = candidateDir.resolve(version)
        if (!Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(versionDir)) {
            return
        }
        if (Files.isSymbolicLink(versionDir) || !Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Refusing to remove unsafe or non-directory version entry: $candidate/$version")
        }
        val currentLink = candidateDir.resolve("current")
        if (Files.isSymbolicLink(currentLink)) {
            val targetName =
                runCatching { Files.readSymbolicLink(currentLink) }
                    .getOrNull()
                    ?.fileName
                    ?.toString()
            if (targetName == version) {
                if (!removeCurrentIfPointingToVersion) {
                    throw IOException("Refusing to uninstall active default version $candidate $version.")
                }
                Files.deleteIfExists(currentLink)
            }
        }
        deleteDirectoryNoFollow(versionDir)
    }

    fun deleteDirectoryNoFollow(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) return
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root)
            return
        }
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        Files.deleteIfExists(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun requireCanonicalHome(sdkmanHome: Path): Path {
        val normalized = sdkmanHome.toAbsolutePath().normalize()
        val canonical = normalized.toRealPath(LinkOption.NOFOLLOW_LINKS)
        if (canonical != normalized) {
            throw IOException("SDKMAN home path resolves through a symbolic link.")
        }
        return canonical
    }

    private fun ensureSafeSubdirectory(
        parent: Path,
        childName: String,
    ): Path {
        val child = parent.resolve(childName)
        if (Files.isSymbolicLink(child)) {
            throw IOException("SDKMAN $childName directory must not be a symbolic link.")
        }
        if (Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("SDKMAN $childName path exists and is not a directory.")
            }
        } else {
            Files.createDirectory(child)
        }
        return child
    }

    private fun requireExistingSafeDirectory(
        directory: Path,
        label: String,
    ): Path {
        if (Files.isSymbolicLink(directory)) {
            throw IOException("SDKMAN $label directory must not be a symbolic link.")
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("SDKMAN $label directory does not exist.")
        }
        return directory
    }

    private companion object {
        const val MAX_VERSION_FILE_BYTES = 1024
        const val MAX_VERSION_STRING_LENGTH = 64
    }
}

/**
 * Validates that [sdkmanHome] is a safe, absolute SDKMAN home directory without requiring
 * `bin/sdkman-init.sh` or external Bash scripts. Rejects symlinked core directories and
 * unsafe coexisting CLI directories if present.
 */
internal fun validateNativeSdkmanHome(sdkmanHome: String): String? {
    val path =
        try {
            Path.of(sdkmanHome)
        } catch (_: InvalidPathException) {
            return "SDKMAN home path is invalid."
        }
    return validateNativeSdkmanHome(path)
}

internal fun validateNativeSdkmanHome(path: Path): String? {
    if (!path.isAbsolute) {
        return "SDKMAN home path must be absolute."
    }
    return try {
        val normalized = path.normalize()
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return "The selected SDKMAN home directory does not exist."
        }
        if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return "The selected SDKMAN home must be a real directory, not a symbolic link."
        }
        val candidates = normalized.resolve("candidates")
        if (Files.isSymbolicLink(candidates)) {
            return "The selected SDKMAN candidates directory must not be a symbolic link."
        }
        if (!Files.isDirectory(candidates, LinkOption.NOFOLLOW_LINKS)) {
            return "The selected directory does not contain a candidates directory."
        }
        for (optionalDir in listOf("etc", "var", "tmp", "bin", "src")) {
            val child = normalized.resolve(optionalDir)
            if (Files.isSymbolicLink(child)) {
                return "The selected SDKMAN $optionalDir directory must not be a symbolic link."
            }
            if (Files.exists(child, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                return "The selected SDKMAN $optionalDir entry must be a directory."
            }
        }
        val initScript = normalized.resolve("bin").resolve("sdkman-init.sh")
        if (Files.isSymbolicLink(initScript)) {
            return "The selected bin/sdkman-init.sh must not be a symbolic link."
        }
        null
    } catch (exception: IOException) {
        ZephyrLogger.warn("Unable to validate SDKMAN home directory.", exception)
        "Unable to inspect the selected SDKMAN home directory."
    }
}
