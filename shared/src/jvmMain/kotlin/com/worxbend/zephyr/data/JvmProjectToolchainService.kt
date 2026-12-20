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
            readWorkspace(referenceFor(path)).sdkmanRc
        }

    override suspend fun chooseWorkspace(): ProjectWorkspaceDocument? =
        withContext(Dispatchers.IO) {
            val path = chooseSdkmanRcPath() ?: return@withContext null
            readWorkspace(referenceFor(path))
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
            val content = files.readInterruptible(path)
            ProjectWorkspaceDocument(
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

private fun referenceFor(path: Path): ProjectWorkspaceReference = referenceForValidatedPath(validateWorkspacePath(path))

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
    var current = requireNotNull(normalized.root)
    normalized.forEach { segment ->
        current = current.resolve(segment)
        require(!Files.isSymbolicLink(current)) {
            "Project workspace paths cannot contain symbolic links."
        }
    }
    require(Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
        "The selected .sdkmanrc is not a regular file."
    }
    return normalized.toRealPath(LinkOption.NOFOLLOW_LINKS)
}
