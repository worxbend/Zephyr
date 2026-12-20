package com.worxbend.zephyr.sdkman

import okio.FileSystem
import okio.Path
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.NoSuchFileException

/** The configured home (including home aliases) is canonicalized once by the
 * repository. No symlink below that trust boundary is an installation ancestor.
 * Revalidate at each read/admission/postcondition; SDKMAN's external shell is not
 * a descriptor-relative API, so adversarial concurrent renames remain out of scope.
 */
internal class SdkmanFilesystemInspector(
    private val fileSystem: FileSystem,
    private val home: Path,
) {
    fun safeRoot(): FilesystemInspection {
        val homeInspection = inspectOrdinaryDirectory(home)
        if (homeInspection != FilesystemInspection.Safe) {
            return homeInspection
        }
        val canonicalHome =
            try {
                fileSystem.canonicalize(home)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    FilesystemInspection.Missing
                } else {
                    FilesystemInspection.IoError(exception)
                }
            }
        if (canonicalHome != home) {
            return FilesystemInspection.UnsafeSymlink
        }
        return inspectOrdinaryDirectory(home / "candidates")
    }

    fun safeCandidate(candidate: String): FilesystemInspection =
        when (val root = safeRoot()) {
            FilesystemInspection.Safe -> {
                inspectCandidateDirectory(candidate)
            }

            FilesystemInspection.Missing,
            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            is FilesystemInspection.IoError,
            -> {
                root
            }
        }

    fun inspectCandidateDirectory(candidate: String): FilesystemInspection = inspectOrdinaryDirectory(home / "candidates" / candidate)

    fun versionState(path: Path): PathPostcondition {
        val candidatePath = path.parent ?: return PathPostcondition.Indeterminate
        if (candidatePath.parent != home / "candidates") {
            return PathPostcondition.Indeterminate
        }
        if (safeRoot() != FilesystemInspection.Safe) {
            return PathPostcondition.Indeterminate
        }
        when (inspectCandidateDirectory(candidatePath.name)) {
            FilesystemInspection.Safe -> {}

            FilesystemInspection.Missing -> {
                return PathPostcondition.Unsatisfied
            }

            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            is FilesystemInspection.IoError,
            -> {
                return PathPostcondition.Indeterminate
            }
        }
        val metadata =
            try {
                fileSystem.metadataOrNull(path)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    PathPostcondition.Unsatisfied
                } else {
                    PathPostcondition.Indeterminate
                }
            } ?: return PathPostcondition.Unsatisfied
        return if (metadata.isDirectory && metadata.symlinkTarget == null) {
            PathPostcondition.Satisfied
        } else {
            PathPostcondition.Indeterminate
        }
    }

    private fun inspectOrdinaryDirectory(path: Path): FilesystemInspection {
        val metadata =
            try {
                fileSystem.metadataOrNull(path)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    FilesystemInspection.Missing
                } else {
                    FilesystemInspection.IoError(exception)
                }
            } ?: return FilesystemInspection.Missing
        return when {
            metadata.symlinkTarget != null -> FilesystemInspection.UnsafeSymlink
            !metadata.isDirectory -> FilesystemInspection.NotDirectory
            else -> FilesystemInspection.Safe
        }
    }
}

internal sealed interface FilesystemInspection {
    data object Safe : FilesystemInspection

    data object Missing : FilesystemInspection

    data object UnsafeSymlink : FilesystemInspection

    data object NotDirectory : FilesystemInspection

    data class IoError(
        val cause: IOException,
    ) : FilesystemInspection
}

internal fun IOException.isMissingFileError(): Boolean = this is NoSuchFileException || this is FileNotFoundException

internal enum class PathPostcondition { Satisfied, Unsatisfied, Indeterminate }
