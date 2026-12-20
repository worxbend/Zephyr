package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import com.worxbend.zephyr.storage.UserDocumentFiles
import com.worxbend.zephyr.storage.runInterruptibleStorageIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

internal class JvmProjectToolchainService(
    private val dialogs: DocumentDialogs = SwingDocumentDialogs,
    private val files: UserDocumentFiles = UserDocumentFiles(),
    private val parsePath: (String) -> Path = Path::of,
) : ProjectToolchainService {
    override suspend fun chooseAndRead(): SdkmanRcDocument? =
        withContext(Dispatchers.IO) {
            val path = chooseSdkmanRcPath() ?: return@withContext null
            readValidatedWorkspace(path).sdkmanRc
        }

    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument? =
        withContext(Dispatchers.IO) {
            val path = chooseSdkmanRcPath() ?: return@withContext null
            readValidatedWorkspace(path)
        }

    override suspend fun readWorkspace(reference: ProjectWorkspaceReference): ProjectWorkspaceDocument =
        withContext(Dispatchers.IO) {
            val rawPath =
                try {
                    parsePath(reference.sdkmanRcPath)
                } catch (failure: InvalidPathException) {
                    throw IllegalArgumentException("Project workspace path is not a valid filesystem path.", failure)
                }
            val path = runInterruptibleStorageIo { validateWorkspacePath(rawPath) }
            readValidatedWorkspace(path)
        }

    private suspend fun readValidatedWorkspace(path: Path): ProjectWorkspaceDocument {
        val content = files.readInterruptible(path)
        return ProjectWorkspaceDocument(
            reference = referenceForValidatedPath(path),
            projectDirectory = requireNotNull(path.parent).toString(),
            sdkmanRc = parseSdkmanRc(path.fileName.toString(), content),
        )
    }

    override suspend fun chooseAndWrite(targets: List<InstallTarget>): SdkmanRcExportResult? =
        withContext(Dispatchers.IO) {
            require(targets.isNotEmpty()) { "Select at least one default to export." }
            val payload = renderSdkmanRc(targets)
            val exportedTargets = targets.distinctBy(InstallTarget::candidate).size
            val path = dialogs.chooseSave("Export SDKMAN project file", ".sdkmanrc", "sdkmanrc")
            currentCoroutineContext().ensureActive()
            if (path == null) return@withContext null
            if (!files.write(path, payload) { dialogs.confirmOverwrite(path) }) return@withContext null
            SdkmanRcExportResult(path.fileName.toString(), exportedTargets)
        }

    private suspend fun chooseSdkmanRcPath(): Path? {
        val selected = dialogs.chooseOpen("Choose a project .sdkmanrc", "sdkmanrc")
        currentCoroutineContext().ensureActive()
        return selected?.let { path -> runInterruptibleStorageIo { validateWorkspacePath(path) } }
    }
}

actual fun createProjectToolchainService(): ProjectToolchainService = JvmProjectToolchainService()

private fun referenceForValidatedPath(validated: Path): ProjectWorkspaceReference {
    val projectName =
        validated.parent
            ?.fileName
            ?.toString()
            ?.takeIf(String::isNotBlank)
            ?: "SDKMAN project"
    return ProjectWorkspaceReference(
        sdkmanRcPath = validated.toString(),
        displayName = projectName,
    )
}

internal fun validateWorkspacePath(input: Path): Path {
    require(input.isAbsolute) {
        "Project workspace path must be an absolute path."
    }
    val normalized = input.normalize()
    require(normalized.fileName?.toString() == ".sdkmanrc") {
        "Choose a file named .sdkmanrc."
    }
    val projectDirectory =
        requireNotNull(normalized.parent) {
            "Project workspace path must have a parent directory."
        }
    require(!Files.isSymbolicLink(projectDirectory)) {
        "Project directory cannot be a symbolic link."
    }
    require(Files.isDirectory(projectDirectory, LinkOption.NOFOLLOW_LINKS)) {
        "The selected project directory does not exist."
    }
    require(!Files.isSymbolicLink(normalized)) {
        "The selected .sdkmanrc cannot be a symbolic link."
    }
    require(Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
        "The selected .sdkmanrc is not a regular file."
    }
    val canonicalDirectory = projectDirectory.toRealPath()
    require(!Files.isSymbolicLink(canonicalDirectory) && Files.isDirectory(canonicalDirectory, LinkOption.NOFOLLOW_LINKS)) {
        "The selected project directory is not a valid directory."
    }
    val canonicalSdkmanRc = canonicalDirectory.resolve(normalized.fileName)
    require(!Files.isSymbolicLink(canonicalSdkmanRc)) {
        "The selected .sdkmanrc cannot be a symbolic link."
    }
    require(Files.isRegularFile(canonicalSdkmanRc, LinkOption.NOFOLLOW_LINKS)) {
        "The selected .sdkmanrc is not a regular file."
    }
    return canonicalSdkmanRc
}
