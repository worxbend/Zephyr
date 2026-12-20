package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.AtomicDocumentStore
import com.worxbend.zephyr.storage.MAX_DOCUMENT_BYTES
import com.worxbend.zephyr.storage.writeFileAtomically
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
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
            writeAtomicText(platformFile, "${platform.apiCode}\n", maxBytes = SdkmanPlatform.MAX_PLATFORM_FILE_BYTES)
        }
        val configFile = canonicalHome.resolve("etc").resolve("config")
        if (!Files.exists(configFile, LinkOption.NOFOLLOW_LINKS)) {
            writeAtomicText(configFile, SdkmanConfig.defaultConfigContent(), maxBytes = SdkmanConfigStore.MAX_CONFIG_FILE_BYTES)
        }
    }

    fun readInstalledCliVersion(sdkmanHome: Path): String? {
        val varDir = sdkmanHome.resolve("var")
        if (Files.isSymbolicLink(varDir)) return null
        val versionFile = varDir.resolve("version")
        return try {
            AtomicDocumentStore(versionFile, maxBytes = MAX_VERSION_FILE_BYTES)
                .read()
                ?.lineSequence()
                ?.firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.takeUnless(String::containsControlCharacters)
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
        maxBytes: Long = MAX_DOCUMENT_BYTES,
    ) {
        writeSdkmanAtomicText(target = target, content = content, maxBytes = maxBytes)
    }

    fun createOperationStagingDir(
        sdkmanHome: Path,
        operationId: String = UUID.randomUUID().toString(),
    ): Path {
        require(
            operationId.isNotBlank() &&
                operationId.length <= MAX_OPERATION_ID_LENGTH &&
                OPERATION_ID_REGEX.matches(operationId) &&
                operationId != "." &&
                operationId != ".." &&
                !operationId.contains(".."),
        ) {
            "Invalid SDKMAN staging operation identifier."
        }
        val canonicalHome = requireCanonicalHome(sdkmanHome)
        val tmpDir = ensureSafeSubdirectory(canonicalHome, "tmp")
        val stageRoot = ensureSafeSubdirectory(tmpDir, "stage")
        val opDir = stageRoot.resolve("$OP_STAGE_PREFIX$operationId").normalize()
        if (opDir.parent != stageRoot) {
            throw IOException("SDKMAN operation staging directory escaped tmp/stage trust boundary.")
        }
        Files.createDirectory(opDir)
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

        val varDir = canonicalHome.resolve("var")
        if (!Files.isSymbolicLink(varDir) && Files.isDirectory(varDir, LinkOption.NOFOLLOW_LINKS)) {
            removedCount += sweepStaleTempFiles(varDir, "var")
            val metadataDir = varDir.resolve("metadata")
            if (!Files.isSymbolicLink(metadataDir) && Files.isDirectory(metadataDir, LinkOption.NOFOLLOW_LINKS)) {
                removedCount += sweepStaleTempFiles(metadataDir, "var/metadata")
            }
        }

        val etcDir = canonicalHome.resolve("etc")
        if (!Files.isSymbolicLink(etcDir) && Files.isDirectory(etcDir, LinkOption.NOFOLLOW_LINKS)) {
            removedCount += sweepStaleTempFiles(etcDir, "etc")
        }

        return removedCount
    }

    private fun sweepStaleTempFiles(
        directory: Path,
        label: String,
    ): Int {
        val entries =
            try {
                Files.list(directory).use { stream -> stream.toList() }
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to list SDKMAN $label directory during recovery sweep.", exception)
                return 0
            }
        var removed = 0
        for (entry in entries) {
            val name = entry.fileName?.toString() ?: continue
            if (isStaleSdkmanTempFileName(name) &&
                !Files.isSymbolicLink(entry) &&
                Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
            ) {
                try {
                    if (Files.deleteIfExists(entry)) {
                        removed += 1
                    }
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to clean stale SDKMAN temporary file '$name' in $label.", exception)
                }
            }
        }
        return removed
    }

    fun deleteDirectoryNoFollow(
        root: Path,
        checkActive: () -> Unit = {},
    ) {
        checkActive()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) return
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root)
            return
        }
        val stack = ArrayDeque<Pair<Path, Boolean>>()
        stack.addLast(root to false)
        while (stack.isNotEmpty()) {
            checkActive()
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
                checkActive()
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
        val unresolved =
            if (rawTarget.isAbsolute) {
                rawTarget
            } else {
                candidateDir.resolve(rawTarget)
            }
        val canonicalTarget =
            try {
                unresolved.toRealPath()
            } catch (_: NoSuchFileException) {
                return false
            }
        return canonicalTarget == versionDir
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

    private fun isStaleSdkmanTempFileName(name: String): Boolean =
        name.startsWith(SDKMAN_TEMP_FILE_PREFIX) &&
            name.endsWith(SDKMAN_TEMP_FILE_SUFFIX) &&
            name.length > SDKMAN_TEMP_FILE_PREFIX.length + SDKMAN_TEMP_FILE_SUFFIX.length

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

    internal companion object {
        const val MAX_VERSION_STRING_LENGTH = 64
        const val MAX_VERSION_FILE_BYTES = 1024L
        const val MAX_OPERATION_ID_LENGTH = 128
        private val OPERATION_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")
        const val OP_STAGE_PREFIX = "op-"
        const val UNINSTALL_STAGE_PREFIX = "uninstall-"
        const val CURRENT_TEMP_LINK_PREFIX = ".current."
        const val CURRENT_TEMP_LINK_SUFFIX = ".tmp"
        const val SDKMAN_TEMP_FILE_PREFIX = ".zephyr-sdkman-"
        const val SDKMAN_TEMP_FILE_SUFFIX = ".tmp"
    }
}

internal fun writeSdkmanAtomicText(
    target: Path,
    content: String,
    maxBytes: Long = MAX_DOCUMENT_BYTES,
) {
    require(maxBytes in 1L..MAX_DOCUMENT_BYTES) {
        "SDKMAN file size limit must be between 1 and $MAX_DOCUMENT_BYTES bytes."
    }
    val bytes = content.toByteArray(StandardCharsets.UTF_8)
    if (bytes.size.toLong() > maxBytes) {
        throw IOException("SDKMAN file '${target.fileName}' exceeds maximum allowed size ($maxBytes bytes).")
    }
    val normalizedTarget = target.toAbsolutePath().normalize()
    val parentDir = normalizedTarget.parent ?: throw IOException("SDKMAN target path has no parent directory.")
    if (Files.isSymbolicLink(parentDir)) {
        throw IOException("Refusing to write '${normalizedTarget.fileName}' inside a symbolic link directory.")
    }
    if (!Files.isDirectory(parentDir, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Parent directory for '${normalizedTarget.fileName}' does not exist or is not a directory.")
    }
    val resolvedDir = parentDir.toRealPath()
    val fileName = normalizedTarget.fileName ?: throw IOException("SDKMAN target path has no file name.")
    val resolvedTarget = resolvedDir.resolve(fileName)
    validateWritableSdkmanTarget(resolvedTarget)
    writeFileAtomically(
        resolvedDirectory = resolvedDir,
        fileName = fileName,
        bytes = bytes,
        temporaryPrefix = SdkmanFilesystemManager.SDKMAN_TEMP_FILE_PREFIX,
        move = { temporary, destination ->
            Files.move(
                temporary,
                destination,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        },
        enforceOwnerOnly = false,
        beforeMove = { validateWritableSdkmanTarget(resolvedTarget) },
    )
}

private fun validateWritableSdkmanTarget(target: Path) {
    val attributes =
        try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        }
    if (attributes.isSymbolicLink || !attributes.isRegularFile) {
        throw IOException("Refusing to overwrite unsafe non-regular SDKMAN file '${target.fileName}'.")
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
