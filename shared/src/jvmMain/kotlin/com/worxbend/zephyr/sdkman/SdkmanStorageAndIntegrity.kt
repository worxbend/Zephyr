package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.StorageUnknownReason
import com.worxbend.zephyr.domain.TypedSdkmanCommand
import com.worxbend.zephyr.domain.VersionStorage
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.domain.storageSizeComparator
import com.worxbend.zephyr.domain.toTypedCommand
import com.worxbend.zephyr.logging.ZephyrLogger
import okio.FileMetadata
import okio.FileSystem
import okio.Path
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException

internal class SdkmanStorageAndIntegrity(
    private val fileSystem: FileSystem,
) {
    fun integrityChecks(
        sdkmanHome: Path,
        inspectCurrentLink: (Path, Path, Path) -> DefaultVersionLookup,
    ): List<IntegrityCheck> {
        when (val homeInspection = inspectSdkmanHome(sdkmanHome)) {
            FilesystemInspection.Safe -> {}

            FilesystemInspection.Missing,
            FilesystemInspection.NotDirectory,
            FilesystemInspection.UnsafeSymlink,
            is FilesystemInspection.IoError,
            -> {
                val homeFailureDetail =
                    when (homeInspection) {
                        FilesystemInspection.Missing -> {
                            "The SDKMAN home directory does not exist."
                        }

                        FilesystemInspection.NotDirectory -> {
                            "The SDKMAN home path is not a directory."
                        }

                        FilesystemInspection.UnsafeSymlink -> {
                            "The SDKMAN home path is or traverses a symbolic link."
                        }

                        is FilesystemInspection.IoError -> {
                            ZephyrLogger.warn("Unable to inspect SDKMAN home directory during integrity check.", homeInspection.cause)
                            "Unable to inspect the SDKMAN home directory."
                        }

                        FilesystemInspection.Safe -> {
                            error("unreachable")
                        }
                    }
                return listOf(
                    IntegrityCheck(
                        id = IntegrityCheckId.RequiredScripts,
                        title = "Core layout",
                        status = IntegrityStatus.Failed,
                        detail = homeFailureDetail,
                    ),
                    IntegrityCheck(
                        id = IntegrityCheckId.CandidatesDirectory,
                        title = "Candidates directory",
                        status = IntegrityStatus.Failed,
                        detail = "The SDKMAN candidates directory is missing or unreadable.",
                    ),
                    buildCandidateEntriesCheck(false, 0, emptyList(), emptyList()),
                    buildVersionEntriesCheck(false, emptyList(), emptyList(), emptyList()),
                    buildDefaultLinksCheck(false, emptyList()),
                )
            }
        }

        val candidatesPath = sdkmanHome / "candidates"
        val unsafeLayoutDirs = mutableListOf<String>()
        for (dir in SDKMAN_OPTIONAL_CORE_DIRS) {
            val parentDir = dir.substringBeforeLast('/', missingDelimiterValue = "")
            if (parentDir.isNotEmpty() && parentDir in unsafeLayoutDirs) {
                continue
            }
            val metadata =
                try {
                    fileSystem.metadataOrNull(sdkmanHome.resolveRelativeSegments(dir))
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to inspect SDKMAN directory $dir during integrity check.", exception)
                    unsafeLayoutDirs += dir
                    continue
                }
            if (metadata != null && (!metadata.isDirectory || metadata.symlinkTarget != null)) {
                unsafeLayoutDirs += dir
            }
        }
        val binUnsafe = "bin" in unsafeLayoutDirs
        val unsafeCliInit =
            !binUnsafe &&
                try {
                    val initMeta = fileSystem.metadataOrNull(sdkmanHome / "bin" / "sdkman-init.sh")
                    initMeta != null && (initMeta.symlinkTarget != null || !initMeta.isRegularFile)
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to inspect coexisting bin/sdkman-init.sh during integrity check.", exception)
                    true
                }
        val hasCoexistingCli =
            !binUnsafe &&
                !unsafeCliInit &&
                try {
                    val initMeta = fileSystem.metadataOrNull(sdkmanHome / "bin" / "sdkman-init.sh")
                    initMeta != null && initMeta.isRegularFile && initMeta.symlinkTarget == null
                } catch (_: IOException) {
                    false
                }

        val rootInspection = SdkmanFilesystemInspector(fileSystem, sdkmanHome).safeRoot()
        val safeCandidatesRoot = rootInspection == FilesystemInspection.Safe
        var candidatesDirectoryReadable = safeCandidatesRoot
        val candidateEntries =
            if (safeCandidatesRoot) {
                try {
                    fileSystem.list(candidatesPath)
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to list SDKMAN candidates directory during integrity check.", exception)
                    candidatesDirectoryReadable = false
                    emptyList()
                }
            } else {
                if (rootInspection is FilesystemInspection.IoError) {
                    ZephyrLogger.warn("Unable to inspect SDKMAN candidates directory during integrity check.", rootInspection.cause)
                }
                emptyList()
            }

        val validCandidates = mutableListOf<Path>()
        val invalidCandidates = mutableListOf<String>()
        val unreadableCandidateEntries = mutableListOf<String>()
        candidateEntries.forEach { path ->
            val metadata =
                try {
                    fileSystem.metadataOrNull(path)
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to inspect SDKMAN candidate entry ${path.name} during integrity check.", exception)
                    unreadableCandidateEntries += path.name
                    return@forEach
                }
            if (!isValidSdkmanCandidateName(path.name) || metadata?.isDirectory != true || metadata.symlinkTarget != null) {
                invalidCandidates += path.name
            } else {
                validCandidates += path
            }
        }

        val unreadableCandidates = mutableListOf<String>()
        val unreadableVersionEntries = mutableListOf<String>()
        val invalidVersions = mutableListOf<String>()
        validCandidates.forEach { candidatePath ->
            val versionEntries =
                try {
                    fileSystem.list(candidatePath)
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to list SDKMAN candidate directory ${candidatePath.name} during integrity check.", exception)
                    unreadableCandidates += candidatePath.name
                    return@forEach
                }
            versionEntries
                .filter { it.name != "current" }
                .forEach { versionPath ->
                    val entryLabel = "${candidatePath.name}/${versionPath.name}"
                    val metadata =
                        try {
                            fileSystem.metadataOrNull(versionPath)
                        } catch (exception: IOException) {
                            ZephyrLogger.warn("Unable to inspect SDKMAN version entry $entryLabel during integrity check.", exception)
                            unreadableVersionEntries += entryLabel
                            return@forEach
                        }
                    if (!isValidSdkmanVersion(versionPath.name) || metadata?.isDirectory != true || metadata.symlinkTarget != null) {
                        invalidVersions += entryLabel
                    }
                }
        }

        val invalidDefaultLinks =
            validCandidates.mapNotNull { candidatePath ->
                val current = candidatePath / "current"
                when (inspectCurrentLink(sdkmanHome, candidatePath, current)) {
                    is DefaultVersionLookup.Resolved,
                    DefaultVersionLookup.Absent,
                    -> null

                    DefaultVersionLookup.BrokenOrEscaping,
                    DefaultVersionLookup.Unverifiable,
                    -> candidatePath.name
                }
            }

        val coreLayoutProblems =
            buildList {
                addAll(unsafeLayoutDirs)
                if (unsafeCliInit) add("bin/sdkman-init.sh")
            }

        return listOf(
            IntegrityCheck(
                id = IntegrityCheckId.RequiredScripts,
                title = "Core layout",
                status = if (coreLayoutProblems.isEmpty()) IntegrityStatus.Passed else IntegrityStatus.Failed,
                detail =
                    when {
                        coreLayoutProblems.isNotEmpty() -> {
                            "Unsafe or non-directory core entries: ${coreLayoutProblems.joinToString()}."
                        }

                        hasCoexistingCli -> {
                            "Zephyr native Kotlin core is active (coexisting SDKMAN CLI layout verified)."
                        }

                        else -> {
                            "Zephyr native Kotlin core is active (standalone SDKMAN home layout verified)."
                        }
                    },
            ),
            IntegrityCheck(
                id = IntegrityCheckId.CandidatesDirectory,
                title = "Candidates directory",
                status = if (candidatesDirectoryReadable) IntegrityStatus.Passed else IntegrityStatus.Failed,
                detail =
                    if (candidatesDirectoryReadable) {
                        "The SDKMAN candidates directory is available."
                    } else {
                        "The SDKMAN candidates directory is missing or unreadable."
                    },
            ),
            buildCandidateEntriesCheck(candidatesDirectoryReadable, validCandidates.size, invalidCandidates, unreadableCandidateEntries),
            buildVersionEntriesCheck(candidatesDirectoryReadable, invalidVersions, unreadableCandidates, unreadableVersionEntries),
            buildDefaultLinksCheck(candidatesDirectoryReadable, invalidDefaultLinks),
        )
    }

    fun estimateDiskImpact(
        sdkmanHome: Path,
        transaction: SdkmanTransaction,
        installedVersionsFor: (Path, String) -> List<String>,
        versionPathState: (Path, Path) -> PathPostcondition,
        checkActive: () -> Unit = {},
    ): DiskImpactEstimate {
        checkActive()
        val available = availableDiskBytes(sdkmanHome)
        val siblingCache = mutableMapOf<String, SiblingSizeEstimate>()
        return when (transaction) {
            is SdkmanTransaction.Install -> {
                val sibling =
                    siblingInstallEstimate(
                        sdkmanHome = sdkmanHome,
                        candidate = transaction.candidate,
                        cache = siblingCache,
                        installedVersionsFor = installedVersionsFor,
                        checkActive = checkActive,
                    )
                val estimatedBytes = sibling.medianBytes
                DiskImpactEstimate(
                    kind = if (estimatedBytes == null) DiskImpactKind.Unknown else DiskImpactKind.Required,
                    bytes = estimatedBytes,
                    availableBytes = available,
                    confidence = if (estimatedBytes == null) EstimateConfidence.Unknown else EstimateConfidence.Estimated,
                    explanation =
                        if (estimatedBytes == null) {
                            "No local sibling installation is available for a size estimate."
                        } else {
                            "Estimated from the median size of ${sibling.siblingCount} installed " +
                                "${displayNameFor(transaction.candidate)} version(s)."
                        },
                )
            }

            is SdkmanTransaction.BatchInstall -> {
                val estimates =
                    transaction.targets.map { target ->
                        checkActive()
                        siblingInstallEstimate(
                            sdkmanHome = sdkmanHome,
                            candidate = target.candidate,
                            cache = siblingCache,
                            installedVersionsFor = installedVersionsFor,
                            checkActive = checkActive,
                        ).medianBytes
                    }
                val total = exactStorageSum(estimates)
                DiskImpactEstimate(
                    kind = if (total != null) DiskImpactKind.Required else DiskImpactKind.Unknown,
                    bytes = total,
                    availableBytes = available,
                    confidence = if (total != null) EstimateConfidence.Estimated else EstimateConfidence.Unknown,
                    explanation =
                        if (total != null) {
                            "Combined estimate for ${transaction.targets.size} sequential installs."
                        } else {
                            "One or more selected candidates have no local sibling size evidence."
                        },
                )
            }

            is SdkmanTransaction.SnapshotRestore,
            is SdkmanTransaction.ToolchainActivation,
            is SdkmanTransaction.UpdateActivation,
            -> {
                val installCommands =
                    transaction.commands
                        .map(PlannedSdkmanCommand::toTypedCommand)
                        .filterIsInstance<TypedSdkmanCommand.Install>()
                val estimates =
                    installCommands.map { command ->
                        checkActive()
                        siblingInstallEstimate(
                            sdkmanHome = sdkmanHome,
                            candidate = command.candidate,
                            cache = siblingCache,
                            installedVersionsFor = installedVersionsFor,
                            checkActive = checkActive,
                        ).medianBytes
                    }
                val total = exactStorageSum(estimates)
                DiskImpactEstimate(
                    kind =
                        when {
                            estimates.isEmpty() -> DiskImpactKind.None
                            total != null -> DiskImpactKind.Required
                            else -> DiskImpactKind.Unknown
                        },
                    bytes =
                        when {
                            estimates.isEmpty() -> 0
                            total != null -> total
                            else -> null
                        },
                    availableBytes = available,
                    confidence =
                        when {
                            estimates.isEmpty() -> EstimateConfidence.Exact
                            total != null -> EstimateConfidence.Estimated
                            else -> EstimateConfidence.Unknown
                        },
                    explanation =
                        when {
                            estimates.isEmpty() -> "Changing persisted defaults does not add or remove versions."
                            total != null -> "Combined estimate for ${installCommands.size} planned install(s)."
                            else -> "One or more planned installs have no local sibling size evidence."
                        },
                )
            }

            is SdkmanTransaction.Uninstall -> {
                reclaimableEstimate(
                    sdkmanHome = sdkmanHome,
                    candidate = transaction.candidate,
                    versions = listOf(transaction.version),
                    availableBytes = available,
                    versionPathState = versionPathState,
                    checkActive = checkActive,
                )
            }

            is SdkmanTransaction.BatchUninstall -> {
                val estimates =
                    transaction.targets.map { target ->
                        checkActive()
                        reclaimableEstimate(
                            sdkmanHome = sdkmanHome,
                            candidate = target.candidate,
                            versions = listOf(target.version),
                            availableBytes = available,
                            versionPathState = versionPathState,
                            checkActive = checkActive,
                        )
                    }
                val total = exactStorageSum(estimates.map { it.bytes })
                DiskImpactEstimate(
                    kind = if (total == null) DiskImpactKind.Unknown else DiskImpactKind.Reclaimable,
                    bytes = total,
                    availableBytes = available,
                    confidence = if (total == null) EstimateConfidence.Unknown else EstimateConfidence.Exact,
                    explanation =
                        if (total == null) {
                            "One or more selected version sizes are unknown or exceed the supported total."
                        } else {
                            "Exact combined size of ${transaction.targets.size} selected local version directories."
                        },
                )
            }

            is SdkmanTransaction.CleanLocalOnly -> {
                reclaimableEstimate(
                    sdkmanHome = sdkmanHome,
                    candidate = transaction.candidate,
                    versions = transaction.versions,
                    availableBytes = available,
                    versionPathState = versionPathState,
                    checkActive = checkActive,
                )
            }

            is SdkmanTransaction.SetDefault,
            SdkmanTransaction.RefreshMetadata,
            SdkmanTransaction.SelfUpdate,
            -> {
                DiskImpactEstimate(
                    kind = DiskImpactKind.None,
                    bytes = 0,
                    availableBytes = available,
                    confidence = EstimateConfidence.Exact,
                    explanation = "This operation does not add or remove an installed candidate version.",
                )
            }
        }
    }

    fun storageInventory(
        sdkmanHome: Path,
        candidates: List<Candidate>,
        protected: Set<ProtectedVersion>,
        versionPathState: (Path, Path) -> PathPostcondition,
        checkActive: () -> Unit,
    ): StorageInventory {
        val deduplicated = linkedMapOf<Pair<String, String>, PendingVersionStorage>()
        candidates.forEach { candidate ->
            require(isValidSdkmanCandidateName(candidate.name)) { "Invalid SDKMAN candidate name." }
            candidate.installedVersions
                .asSequence()
                .filter(CandidateVersion::isInstalled)
                .forEach { version ->
                    checkActive()
                    require(isValidSdkmanVersion(version.version)) { "Invalid SDKMAN version identifier." }
                    val key = candidate.name to version.version
                    val incomingDefault = candidate.defaultVersion == version.version || version.isDefault
                    val incomingProtected = ProtectedVersion(candidate.name, version.version) in protected
                    val existing = deduplicated[key]
                    deduplicated[key] =
                        if (existing == null) {
                            PendingVersionStorage(
                                candidate = candidate.name,
                                candidateDisplayName = candidate.displayName,
                                version = version.version,
                                isDefault = incomingDefault,
                                isProtected = incomingProtected,
                                remoteAvailability = version.remoteAvailability,
                            )
                        } else {
                            existing.copy(
                                isDefault = existing.isDefault || incomingDefault,
                                isProtected = existing.isProtected || incomingProtected,
                                remoteAvailability =
                                    mergeRemoteAvailabilityFailClosed(
                                        existing.remoteAvailability,
                                        version.remoteAvailability,
                                    ),
                            )
                        }
                }
        }
        val entries =
            deduplicated.values
                .map { pending ->
                    checkActive()
                    val path = sdkmanHome / "candidates" / pending.candidate / pending.version
                    VersionStorage(
                        candidate = pending.candidate,
                        candidateDisplayName = pending.candidateDisplayName,
                        version = pending.version,
                        measurement =
                            if (versionPathState(sdkmanHome, path) == PathPostcondition.Satisfied) {
                                measureStorageDirectory(fileSystem, path, checkActive = checkActive)
                            } else {
                                StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
                            },
                        isDefault = pending.isDefault,
                        isProtected = pending.isProtected,
                        remoteAvailability = pending.remoteAvailability,
                    )
                }.sortedWith(storageSizeComparator)
        return StorageInventory(
            versions = entries,
            scannedAtEpochMillis = System.currentTimeMillis(),
            availableBytes = availableDiskBytes(sdkmanHome),
        )
    }

    fun availableDiskBytes(sdkmanHome: Path): Long? =
        try {
            val candidates = sdkmanHome / "candidates"
            val probe =
                when {
                    fileSystem.exists(candidates) -> candidates
                    fileSystem.exists(sdkmanHome) -> sdkmanHome
                    else -> sdkmanHome.parent ?: sdkmanHome
                }
            val nioPath =
                java.nio.file.Path
                    .of(probe.toString())
            if (Files.exists(nioPath)) Files.getFileStore(nioPath).usableSpace else null
        } catch (_: IOException) {
            null
        } catch (_: InvalidPathException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }

    private fun siblingInstallEstimate(
        sdkmanHome: Path,
        candidate: String,
        cache: MutableMap<String, SiblingSizeEstimate>,
        installedVersionsFor: (Path, String) -> List<String>,
        checkActive: () -> Unit = {},
    ): SiblingSizeEstimate =
        cache.getOrPut(candidate) {
            checkActive()
            if (!isValidSdkmanCandidateName(candidate)) return@getOrPut SiblingSizeEstimate(null, 0)
            val versions =
                try {
                    installedVersionsFor(sdkmanHome, candidate)
                } catch (_: IllegalStateException) {
                    emptyList()
                }
            val measured =
                versions
                    .mapNotNull { version ->
                        checkActive()
                        val measurement =
                            measureStorageDirectory(
                                fileSystem = fileSystem,
                                root = sdkmanHome / "candidates" / candidate / version,
                                checkActive = checkActive,
                            )
                        (measurement as? StorageMeasurement.Exact)?.bytes
                    }.sorted()
            if (measured.isEmpty()) {
                SiblingSizeEstimate(null, 0)
            } else {
                SiblingSizeEstimate(medianSize(measured), measured.size)
            }
        }

    internal fun reclaimableEstimate(
        sdkmanHome: Path,
        candidate: String,
        versions: List<String>,
        availableBytes: Long?,
        versionPathState: (Path, Path) -> PathPostcondition,
        checkActive: () -> Unit = {},
    ): DiskImpactEstimate {
        checkActive()
        if (!isValidSdkmanCandidateName(candidate) || versions.any { !isValidSdkmanVersion(it) }) {
            return DiskImpactEstimate(
                kind = DiskImpactKind.Unknown,
                availableBytes = availableBytes,
                confidence = EstimateConfidence.Unknown,
                explanation = "Selected version identifiers could not be validated for size measurement.",
            )
        }
        val sizes =
            versions.distinct().map { version ->
                checkActive()
                val path = sdkmanHome / "candidates" / candidate / version
                if (versionPathState(sdkmanHome, path) == PathPostcondition.Satisfied) {
                    (measureStorageDirectory(fileSystem, path, checkActive = checkActive) as? StorageMeasurement.Exact)?.bytes
                } else {
                    null
                }
            }
        val total = exactStorageSum(sizes)
        return DiskImpactEstimate(
            kind = if (total == null) DiskImpactKind.Unknown else DiskImpactKind.Reclaimable,
            bytes = total,
            availableBytes = availableBytes,
            confidence = if (total == null) EstimateConfidence.Unknown else EstimateConfidence.Exact,
            explanation =
                if (total == null) {
                    "Selected version size could not be measured reliably."
                } else if (versions.distinct().size == 1) {
                    "Exact size of the local version directory."
                } else {
                    "Exact combined size of ${versions.distinct().size} selected local version directories."
                },
        )
    }

    private fun buildCandidateEntriesCheck(
        candidatesDirectoryReadable: Boolean,
        validCount: Int,
        invalidCandidates: List<String>,
        unreadableCandidateEntries: List<String>,
    ): IntegrityCheck =
        when {
            !candidatesDirectoryReadable -> {
                unreadableCandidatesRootCheck(
                    id = IntegrityCheckId.CandidateEntries,
                    title = "Candidate entries",
                    subject = "Candidate entries",
                )
            }

            unreadableCandidateEntries.isNotEmpty() -> {
                val details =
                    buildList {
                        add(
                            "Unreadable candidate entr${if (unreadableCandidateEntries.size == 1) "y" else "ies"}: " +
                                "${unreadableCandidateEntries.take(MAX_INTEGRITY_DETAIL_ITEMS).joinToString()}.",
                        )
                        if (invalidCandidates.isNotEmpty()) {
                            add(formatMalformedIntegrityDetail(invalidCandidates))
                        }
                    }
                IntegrityCheck(
                    id = IntegrityCheckId.CandidateEntries,
                    title = "Candidate entries",
                    status = IntegrityStatus.Failed,
                    detail = details.joinToString(" "),
                )
            }

            else -> {
                integrityEntryCheck(
                    id = IntegrityCheckId.CandidateEntries,
                    title = "Candidate entries",
                    invalid = invalidCandidates,
                    successDetail =
                        "$validCount candidate director${if (validCount == 1) "y" else "ies"} passed validation.",
                )
            }
        }

    private fun buildVersionEntriesCheck(
        candidatesDirectoryReadable: Boolean,
        invalidVersions: List<String>,
        unreadableCandidates: List<String>,
        unreadableVersionEntries: List<String>,
    ): IntegrityCheck =
        when {
            !candidatesDirectoryReadable -> {
                unreadableCandidatesRootCheck(
                    id = IntegrityCheckId.VersionEntries,
                    title = "Version entries",
                    subject = "Version entries",
                )
            }

            unreadableCandidates.isNotEmpty() || unreadableVersionEntries.isNotEmpty() -> {
                val details =
                    buildList {
                        if (unreadableCandidates.isNotEmpty()) {
                            add(
                                "Unreadable candidate director${if (unreadableCandidates.size == 1) "y" else "ies"}: " +
                                    "${unreadableCandidates.take(MAX_INTEGRITY_DETAIL_ITEMS).joinToString()}.",
                            )
                        }
                        if (unreadableVersionEntries.isNotEmpty()) {
                            add(
                                "Unreadable version entr${if (unreadableVersionEntries.size == 1) "y" else "ies"}: " +
                                    "${unreadableVersionEntries.take(MAX_INTEGRITY_DETAIL_ITEMS).joinToString()}.",
                            )
                        }
                        if (invalidVersions.isNotEmpty()) {
                            add(formatMalformedIntegrityDetail(invalidVersions))
                        }
                    }
                IntegrityCheck(
                    id = IntegrityCheckId.VersionEntries,
                    title = "Version entries",
                    status = IntegrityStatus.Failed,
                    detail = details.joinToString(" "),
                )
            }

            else -> {
                integrityEntryCheck(
                    id = IntegrityCheckId.VersionEntries,
                    title = "Version entries",
                    invalid = invalidVersions,
                    successDetail = "Installed version directories use valid identifiers and do not escape through symlinks.",
                )
            }
        }

    private fun buildDefaultLinksCheck(
        candidatesDirectoryReadable: Boolean,
        invalidDefaultLinks: List<String>,
    ): IntegrityCheck =
        if (!candidatesDirectoryReadable) {
            unreadableCandidatesRootCheck(
                id = IntegrityCheckId.DefaultLinks,
                title = "Default links",
                subject = "Default links",
            )
        } else {
            IntegrityCheck(
                id = IntegrityCheckId.DefaultLinks,
                title = "Default links",
                status = if (invalidDefaultLinks.isEmpty()) IntegrityStatus.Passed else IntegrityStatus.Failed,
                detail =
                    if (invalidDefaultLinks.isEmpty()) {
                        "Every current link resolves to a local version directory."
                    } else {
                        "Broken or escaping current links: ${invalidDefaultLinks.take(MAX_INTEGRITY_DETAIL_ITEMS).joinToString()}."
                    },
            )
        }

    private fun inspectSdkmanHome(sdkmanHome: Path): FilesystemInspection {
        val metadata =
            try {
                fileSystem.metadataOrNull(sdkmanHome)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    FilesystemInspection.Missing
                } else {
                    FilesystemInspection.IoError(exception)
                }
            } ?: return FilesystemInspection.Missing
        if (metadata.symlinkTarget != null) {
            return FilesystemInspection.UnsafeSymlink
        }
        if (!metadata.isDirectory) {
            return FilesystemInspection.NotDirectory
        }
        val canonicalHome =
            try {
                fileSystem.canonicalize(sdkmanHome)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    FilesystemInspection.Missing
                } else {
                    FilesystemInspection.IoError(exception)
                }
            }
        return if (canonicalHome != sdkmanHome) {
            FilesystemInspection.UnsafeSymlink
        } else {
            FilesystemInspection.Safe
        }
    }

    private fun mergeRemoteAvailabilityFailClosed(
        existing: RemoteAvailability,
        incoming: RemoteAvailability,
    ): RemoteAvailability = if (existing == incoming) existing else RemoteAvailability.Unknown

    private data class PendingVersionStorage(
        val candidate: String,
        val candidateDisplayName: String,
        val version: String,
        val isDefault: Boolean,
        val isProtected: Boolean,
        val remoteAvailability: RemoteAvailability,
    )

    private data class SiblingSizeEstimate(
        val medianBytes: Long?,
        val siblingCount: Int,
    )

    private companion object {
        const val MAX_INTEGRITY_DETAIL_ITEMS = 5
    }
}

internal fun Path.resolveRelativeSegments(relativePath: String): Path = relativePath.split('/').fold(this) { acc, segment -> acc / segment }

internal sealed interface DefaultVersionLookup {
    data class Resolved(
        val version: String,
    ) : DefaultVersionLookup

    data object Absent : DefaultVersionLookup

    data object BrokenOrEscaping : DefaultVersionLookup

    data object Unverifiable : DefaultVersionLookup
}

internal fun measureStorageDirectory(
    fileSystem: FileSystem,
    root: Path,
    maxEntries: Int = MAX_DISK_ESTIMATE_ENTRIES,
    checkActive: () -> Unit = {},
): StorageMeasurement {
    require(maxEntries > 0) { "Storage scan entry limit must be positive." }
    checkActive()
    val rootMetadata =
        try {
            fileSystem.metadataOrNull(root)
        } catch (_: IOException) {
            return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
        } ?: return StorageMeasurement.Unknown(StorageUnknownReason.Missing)
    if (rootMetadata.symlinkTarget != null) {
        return StorageMeasurement.Unknown(StorageUnknownReason.SymbolicLink)
    }
    if (!rootMetadata.isDirectory) {
        return StorageMeasurement.Unknown(StorageUnknownReason.NotDirectory)
    }

    val pending = ArrayDeque<Path>()
    val observed = mutableListOf(root to rootMetadata.storageFingerprint())
    pending.add(root)
    var total = 0L
    var visited = 0
    while (pending.isNotEmpty()) {
        checkActive()
        val directory = pending.removeLast()
        val children =
            try {
                fileSystem.list(directory)
            } catch (_: IOException) {
                return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
            }
        for (child in children) {
            visited += 1
            if (visited % STORAGE_SCAN_CANCELLATION_CHECK_INTERVAL == 0) checkActive()
            if (visited > maxEntries) {
                return StorageMeasurement.Unknown(StorageUnknownReason.EntryLimit)
            }
            val metadata =
                try {
                    fileSystem.metadataOrNull(child)
                } catch (_: IOException) {
                    return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
                } ?: return StorageMeasurement.Unknown(StorageUnknownReason.ChangedDuringScan)
            observed += child to metadata.storageFingerprint()
            when {
                metadata.symlinkTarget != null -> {
                    // Never follow or list symlinks during measurement.
                }

                metadata.isDirectory -> {
                    pending.add(child)
                }

                metadata.isRegularFile -> {
                    val size = metadata.size ?: return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
                    if (size < 0) return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
                    if (Long.MAX_VALUE - total < size) {
                        return StorageMeasurement.Unknown(StorageUnknownReason.Overflow)
                    }
                    total += size
                }

                else -> {
                    return StorageMeasurement.Unknown(StorageUnknownReason.UnsupportedEntry)
                }
            }
        }
    }
    observed.forEachIndexed { index, (path, fingerprint) ->
        if (index % STORAGE_SCAN_CANCELLATION_CHECK_INTERVAL == 0) checkActive()
        val currentMetadata =
            try {
                fileSystem.metadataOrNull(path)
            } catch (_: IOException) {
                return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
            }
        if (currentMetadata?.storageFingerprint() != fingerprint) {
            return StorageMeasurement.Unknown(StorageUnknownReason.ChangedDuringScan)
        }
    }
    return StorageMeasurement.Exact(total)
}

internal fun exactStorageSum(sizes: List<Long?>): Long? {
    var total = 0L
    for (component in sizes) {
        val size = component ?: return null
        if (size < 0 || Long.MAX_VALUE - total < size) return null
        total += size
    }
    return total
}

private data class StorageFingerprint(
    val isRegularFile: Boolean,
    val isDirectory: Boolean,
    val symlinkTarget: Path?,
    val size: Long?,
    val createdAtMillis: Long?,
    val lastModifiedAtMillis: Long?,
)

private fun FileMetadata.storageFingerprint(): StorageFingerprint =
    StorageFingerprint(
        isRegularFile = isRegularFile,
        isDirectory = isDirectory,
        symlinkTarget = symlinkTarget,
        size = size,
        createdAtMillis = createdAtMillis,
        lastModifiedAtMillis = lastModifiedAtMillis,
    )

private fun medianSize(sortedSizes: List<Long>): Long {
    val middle = sortedSizes.size / 2
    return if (sortedSizes.size % 2 == 1) {
        sortedSizes[middle]
    } else {
        val lower = sortedSizes[middle - 1]
        val upper = sortedSizes[middle]
        lower + (upper - lower) / 2
    }
}

private fun formatMalformedIntegrityDetail(invalid: List<String>): String =
    "Ignored ${invalid.size} malformed or symlinked entr${if (invalid.size == 1) "y" else "ies"}: " +
        "${invalid.take(5).joinToString()}."

private fun unreadableCandidatesRootCheck(
    id: IntegrityCheckId,
    title: String,
    subject: String,
): IntegrityCheck =
    IntegrityCheck(
        id = id,
        title = title,
        status = IntegrityStatus.Failed,
        detail = "$subject could not be checked because the SDKMAN candidates directory is missing or unreadable.",
    )

private fun integrityEntryCheck(
    id: IntegrityCheckId,
    title: String,
    invalid: List<String>,
    successDetail: String,
): IntegrityCheck =
    IntegrityCheck(
        id = id,
        title = title,
        status = if (invalid.isEmpty()) IntegrityStatus.Passed else IntegrityStatus.Warning,
        detail = if (invalid.isEmpty()) successDetail else formatMalformedIntegrityDetail(invalid),
    )

private const val MAX_DISK_ESTIMATE_ENTRIES = 1_000_000
private const val STORAGE_SCAN_CANCELLATION_CHECK_INTERVAL = 256
