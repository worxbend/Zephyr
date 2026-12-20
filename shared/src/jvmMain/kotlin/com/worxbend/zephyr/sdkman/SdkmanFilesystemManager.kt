package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet
import java.util.UUID

internal val SDKMAN_OPTIONAL_CORE_DIRS: List<String> =
    listOf(
        "etc",
        "var",
        "tmp",
        "bin",
        "src",
        "var/metadata",
        "tmp/stage",
    )

internal class SdkmanFilesystemManager(
    private val readSymbolicLink: (Path) -> Path = Files::readSymbolicLink,
    private val moveDirectory: (Path, Path) -> Unit = ::moveDirectoryAtomicallyOrFallback,
) {
    /**
     * Initializes a new standalone [sdkmanHome] with the canonical SDKMAN directory layout
     * (`candidates/`, `etc/`, `ext/`, `tmp/`, `var/`, `var/metadata/`) plus default `var/platform`
     * and `etc/config` files when missing.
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
        if (Files.isSymbolicLink(normalizedHome)) {
            throw IOException("Refusing to initialize symlinked SDKMAN home directory.")
        }
        val canonicalHome = normalizedHome.toRealPath()
        ensureSafeSubdirectory(canonicalHome, "ext")
        ensureRuntimeLayoutInCanonicalHome(canonicalHome, platform)
    }

    /**
     * Ensures an existing or coexisting [sdkmanHome] has the runtime directories and default
     * metadata files Zephyr operates on (`candidates/`, `etc/`, `tmp/`, `var/`, `var/metadata/`,
     * `var/platform`, `etc/config`) while leaving CLI/user directories such as `ext/`, `bin/`,
     * `src/`, `libexec/`, and `contrib/` untouched per `docs/SDKMAN_CORE_SPEC.md` §4.2.
     */
    fun ensureRuntimeLayout(
        sdkmanHome: Path,
        platform: SdkmanPlatform,
    ) {
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        ensureRuntimeLayoutInCanonicalHome(canonicalHome, platform)
    }

    private fun ensureRuntimeLayoutInCanonicalHome(
        canonicalHome: Path,
        platform: SdkmanPlatform,
    ) {
        for (dirName in listOf("candidates", "etc", "tmp", "var")) {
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
        val opDir = stageRoot.resolve("$OP_STAGE_PREFIX$operationId")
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
        val tmpDir = requireExistingSafeDirectory(canonicalHome.resolve("tmp"), "tmp")
        val stageRoot = requireExistingSafeDirectory(tmpDir.resolve("stage"), "tmp/stage")
        val canonicalStageRoot = stageRoot.toRealPath()
        if (!canonicalStageRoot.startsWith(canonicalHome) || canonicalStageRoot != stageRoot) {
            throw IOException("SDKMAN tmp/stage directory escaped SDKMAN home trust boundary.")
        }
        val candidatesDir = ensureSafeSubdirectory(canonicalHome, "candidates")
        val candidateDir = ensureSafeSubdirectory(candidatesDir, candidate)
        val destination = candidateDir.resolve(version)
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(destination)) {
            throw IOException("Target version directory already exists: $candidate/$version")
        }
        val normalizedSourcePath = normalizedSource.toAbsolutePath().normalize()
        if (!normalizedSourcePath.startsWith(canonicalStageRoot) || normalizedSourcePath == canonicalStageRoot) {
            throw IOException("Staged source directory must reside strictly inside SDKMAN tmp/stage.")
        }
        val relativeSource = canonicalStageRoot.relativize(normalizedSourcePath)
        var current = canonicalStageRoot
        for (component in relativeSource) {
            current = current.resolve(component)
            if (Files.isSymbolicLink(current)) {
                throw IOException("Staged source directory traverses a symbolic link.")
            }
        }
        val canonicalSource = normalizedSourcePath.toRealPath()
        if (!canonicalSource.startsWith(canonicalStageRoot) || canonicalSource == canonicalStageRoot) {
            throw IOException("Staged source directory escaped SDKMAN tmp/stage trust boundary.")
        }
        if (!Files.isDirectory(canonicalSource, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Staged source path is not a directory.")
        }
        moveDirectory(canonicalSource, destination)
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
        val tempLink = candidateDir.resolve("$CURRENT_TEMP_LINK_PREFIX${UUID.randomUUID()}$CURRENT_TEMP_LINK_SUFFIX")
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
     * Atomically stages `$SDKMAN_DIR/candidates/<candidate>/<version>` into `tmp/stage/uninstall-*`
     * without performing recursive deletion. Returns the staged directory path to be deleted with
     * [deleteDirectoryNoFollow], or `null` if the version directory is already absent.
     *
     * Validates/creates `tmp` and `tmp/stage` before unlinking `current`, and restores `current`
     * if moving the version directory fails.
     */
    fun stageUninstallVersion(
        sdkmanHome: Path,
        candidate: String,
        version: String,
        removeCurrentIfPointingToVersion: Boolean = false,
    ): Path? {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid candidate identifier." }
        require(isValidSdkmanVersion(version)) { "Invalid version identifier." }
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val candidatesDir = requireExistingSafeDirectory(canonicalHome.resolve("candidates"), "candidates")
        val candidateDir = requireExistingSafeDirectory(candidatesDir.resolve(candidate), candidate)
        val versionDir = candidateDir.resolve(version)
        if (!Files.exists(versionDir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(versionDir)) {
            return null
        }
        if (Files.isSymbolicLink(versionDir) || !Files.isDirectory(versionDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Refusing to remove unsafe or non-directory version entry: $candidate/$version")
        }
        val currentLink = candidateDir.resolve("current")
        var deletedCurrentTarget: Path? = null
        if (Files.isSymbolicLink(currentLink)) {
            val rawTarget = readSymbolicLink(currentLink)
            if (linkTargetsVersionDir(candidateDir, versionDir, rawTarget)) {
                if (!removeCurrentIfPointingToVersion) {
                    throw IOException("Refusing to uninstall active default version $candidate $version.")
                }
                deletedCurrentTarget = rawTarget
            }
        } else if (Files.exists(currentLink, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("SDKMAN current entry for $candidate is not a symbolic link.")
        }
        val tmpDir = ensureSafeSubdirectory(canonicalHome, "tmp")
        val stageRoot = ensureSafeSubdirectory(tmpDir, "stage")
        val stagedUninstallDir = stageRoot.resolve("$UNINSTALL_STAGE_PREFIX${UUID.randomUUID()}")
        ensureOwnerDirectoryWritable(versionDir)
        if (deletedCurrentTarget != null) {
            Files.deleteIfExists(currentLink)
        }
        try {
            moveDirectory(versionDir, stagedUninstallDir)
        } catch (failure: Throwable) {
            if (deletedCurrentTarget != null) {
                try {
                    Files.createSymbolicLink(currentLink, deletedCurrentTarget)
                } catch (rollbackError: Throwable) {
                    failure.addSuppressed(rollbackError)
                }
            }
            throw failure
        }
        return stagedUninstallDir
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
        val stagedUninstallDir =
            stageUninstallVersion(
                sdkmanHome = sdkmanHome,
                candidate = candidate,
                version = version,
                removeCurrentIfPointingToVersion = removeCurrentIfPointingToVersion,
            ) ?: return
        deleteDirectoryNoFollow(stagedUninstallDir)
    }

    /**
     * Safely removes abandoned per-operation staging directories (`tmp/stage/op-*`,
     * `tmp/stage/uninstall-*`) and stale temporary default symlinks
     * (`candidates/<candidate>/.current.*.tmp`) without following any symbolic links.
     *
     * Callers must invoke this only under single-operation ownership so active staging directories
     * or in-flight `.current.*.tmp` symlinks are never removed.
     */
    fun recoverAbandonedArtifacts(sdkmanHome: Path): Int {
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        var removedCount = 0

        val tmpDir = canonicalHome.resolve("tmp")
        if (!Files.isSymbolicLink(tmpDir) && Files.isDirectory(tmpDir, LinkOption.NOFOLLOW_LINKS)) {
            val stageRoot = tmpDir.resolve("stage")
            if (!Files.isSymbolicLink(stageRoot) && Files.isDirectory(stageRoot, LinkOption.NOFOLLOW_LINKS)) {
                val stageEntries =
                    try {
                        Files.list(stageRoot).use { stream -> stream.toList() }
                    } catch (exception: IOException) {
                        ZephyrLogger.warn("Unable to list SDKMAN staging directory during recovery sweep.", exception)
                        emptyList()
                    }
                for (entry in stageEntries) {
                    val name = entry.fileName?.toString() ?: continue
                    if (!name.startsWith(OP_STAGE_PREFIX) && !name.startsWith(UNINSTALL_STAGE_PREFIX)) continue
                    try {
                        deleteDirectoryNoFollow(entry)
                        removedCount += 1
                    } catch (exception: IOException) {
                        ZephyrLogger.warn("Unable to clean abandoned SDKMAN staging entry '$name'.", exception)
                    }
                }
            }
        }

        val candidatesDir = canonicalHome.resolve("candidates")
        if (!Files.isSymbolicLink(candidatesDir) && Files.isDirectory(candidatesDir, LinkOption.NOFOLLOW_LINKS)) {
            val candidateEntries =
                try {
                    Files.list(candidatesDir).use { stream -> stream.toList() }
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to list SDKMAN candidates directory during recovery sweep.", exception)
                    emptyList()
                }
            for (candidateDir in candidateEntries) {
                if (Files.isSymbolicLink(candidateDir) || !Files.isDirectory(candidateDir, LinkOption.NOFOLLOW_LINKS)) {
                    continue
                }
                val entries =
                    try {
                        Files.list(candidateDir).use { stream -> stream.toList() }
                    } catch (exception: IOException) {
                        ZephyrLogger.warn(
                            "Unable to list SDKMAN candidate directory '${candidateDir.fileName}' during recovery sweep.",
                            exception,
                        )
                        continue
                    }
                for (entry in entries) {
                    val name = entry.fileName?.toString() ?: continue
                    if (isStaleCurrentTempLinkName(name) && Files.isSymbolicLink(entry)) {
                        try {
                            if (Files.deleteIfExists(entry)) {
                                removedCount += 1
                            }
                        } catch (exception: IOException) {
                            ZephyrLogger.warn("Unable to clean stale temporary default link '$name'.", exception)
                        }
                    }
                }
            }
        }

        return removedCount
    }

    fun deleteDirectoryNoFollow(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) return
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root)
            return
        }
        val stack = ArrayDeque<Pair<Path, Boolean>>()
        stack.addLast(root to false)
        while (stack.isNotEmpty()) {
            val (dir, visited) = stack.removeLast()
            if (Files.isSymbolicLink(dir)) {
                Files.deleteIfExists(dir)
                continue
            }
            if (visited) {
                Files.deleteIfExists(dir)
                continue
            }
            ensureOwnerDirectoryWritable(dir)
            stack.addLast(dir to true)
            val children =
                try {
                    Files.list(dir).use { stream -> stream.toList() }
                } catch (_: NoSuchFileException) {
                    continue
                }
            for (child in children) {
                if (Files.isSymbolicLink(child) || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(child)
                } else {
                    stack.addLast(child to false)
                }
            }
        }
    }

    private fun linkTargetsVersionDir(
        candidateDir: Path,
        versionDir: Path,
        rawTarget: Path,
    ): Boolean {
        val resolved =
            if (rawTarget.isAbsolute) {
                rawTarget.normalize()
            } else {
                candidateDir.resolve(rawTarget).normalize()
            }
        if (resolved == versionDir) {
            return true
        }
        if (Files.exists(resolved)) {
            val canonicalTarget =
                try {
                    resolved.toRealPath()
                } catch (_: NoSuchFileException) {
                    return false
                }
            return canonicalTarget == versionDir
        }
        return false
    }

    private fun ensureOwnerDirectoryWritable(dir: Path) {
        if (Files.isSymbolicLink(dir)) return
        val existing =
            try {
                Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS)
            } catch (_: UnsupportedOperationException) {
                return
            } catch (_: IOException) {
                return
            }
        val updated = EnumSet.noneOf(PosixFilePermission::class.java)
        updated.addAll(existing)
        val required =
            EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
        if (updated.addAll(required) && !Files.isSymbolicLink(dir)) {
            try {
                Files.setPosixFilePermissions(dir, updated)
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem
            } catch (_: IOException) {
                // Defer genuine permission errors to subsequent directory listing or deletion.
            }
        }
    }

    private fun isStaleCurrentTempLinkName(name: String): Boolean =
        name.startsWith(CURRENT_TEMP_LINK_PREFIX) &&
            name.endsWith(CURRENT_TEMP_LINK_SUFFIX) &&
            name.length > CURRENT_TEMP_LINK_PREFIX.length + CURRENT_TEMP_LINK_SUFFIX.length

    private fun requireCanonicalHome(sdkmanHome: Path): Path {
        val normalized = sdkmanHome.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(normalized)) {
            throw IOException("SDKMAN home path must not be a symbolic link.")
        }
        val canonical = normalized.toRealPath()
        if (canonical != normalized) {
            throw IOException("SDKMAN home path resolves through a symbolic link.")
        }
        if (!Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("SDKMAN home path is not a directory.")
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
        const val MAX_VERSION_STRING_LENGTH = 64
        const val OP_STAGE_PREFIX = "op-"
        const val UNINSTALL_STAGE_PREFIX = "uninstall-"
        const val CURRENT_TEMP_LINK_PREFIX = ".current."
        const val CURRENT_TEMP_LINK_SUFFIX = ".tmp"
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
        for (optionalDir in SDKMAN_OPTIONAL_CORE_DIRS) {
            val child = normalized.resolveRelativeSegments(optionalDir)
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
        if (Files.exists(initScript, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(initScript, LinkOption.NOFOLLOW_LINKS)
        ) {
            return "The selected bin/sdkman-init.sh must be a regular file."
        }
        null
    } catch (exception: IOException) {
        ZephyrLogger.warn("Unable to validate SDKMAN home directory.", exception)
        "Unable to inspect the selected SDKMAN home directory."
    }
}

private fun moveDirectoryAtomicallyOrFallback(
    source: Path,
    destination: Path,
) {
    try {
        Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, destination)
    }
}

private fun Path.resolveRelativeSegments(relativePath: String): Path = relativePath.split('/').fold(this, Path::resolve)
