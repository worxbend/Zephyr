package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.StorageUnknownReason
import com.worxbend.zephyr.domain.TypedSdkmanCommand
import com.worxbend.zephyr.domain.VersionStorage
import com.worxbend.zephyr.domain.candidateKindFor
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.domain.toTypedCommand
import com.worxbend.zephyr.logging.SensitiveTextRedactor
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.logging.defaultSensitivePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.InvalidPathException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class JvmSdkmanRepository internal constructor(
    private val fileSystem: FileSystem,
    private val sdkmanHomeResolver: () -> Path = ::defaultSdkmanHome,
    private val protectedVersionStore: ProtectedVersionStore = InMemoryProtectedVersionStore(),
    private val candidateCacheStore: CandidateMetadataCacheStore = NoOpCandidateMetadataCacheStore,
    private val ioDispatcher: CoroutineDispatcher,
    private val commandRunnerFactory: (Path) -> SdkmanCommandRunner,
) : SdkmanRepository {
    constructor(
        fileSystem: FileSystem,
        sdkmanHomeResolver: () -> Path = ::defaultSdkmanHome,
        protectedVersionStore: ProtectedVersionStore = InMemoryProtectedVersionStore(),
        candidateCacheStore: CandidateMetadataCacheStore = NoOpCandidateMetadataCacheStore,
        commandRunnerFactory: (Path) -> SdkmanCommandRunner,
    ) : this(
        fileSystem,
        sdkmanHomeResolver,
        protectedVersionStore,
        candidateCacheStore,
        Dispatchers.IO,
        commandRunnerFactory,
    )

    private val environment = AtomicReference<ResolvedSdkmanEnvironment?>(null)
    private val environmentLock = Any()
    private val catalogCacheLock = Any()
    private val catalogDiskCacheMutex = Mutex()
    private var catalogMutationGeneration = 0L
    private var catalogPublishSequence = 0L
    private var catalogCache: CatalogCacheEntry? = null
    private val protectedVersionsMutex = Mutex()

    override suspend fun detect(): SdkmanStatus =
        withContext(ioDispatcher) {
            val env = refreshEnvironment()
            val home = env.home
            val binDir = home / "bin"
            val init = binDir / "sdkman-init.sh"
            val candidates = home / "candidates"
            val reason =
                try {
                    val binMetadata = fileSystem.metadataOrNull(binDir)
                    val initMetadata = fileSystem.metadataOrNull(init)
                    when {
                        binMetadata == null || !binMetadata.isDirectory || binMetadata.symlinkTarget != null -> {
                            "Missing or unsafe SDKMAN bin directory at $binDir."
                        }

                        initMetadata == null -> {
                            "Missing SDKMAN init script at $init."
                        }

                        initMetadata.symlinkTarget != null || !initMetadata.isRegularFile -> {
                            "Unsafe SDKMAN init script at $init."
                        }

                        else -> {
                            when (val root = inspector(home).safeRoot()) {
                                FilesystemInspection.Safe -> {
                                    null
                                }

                                FilesystemInspection.Missing -> {
                                    "Missing SDKMAN candidates directory at $candidates."
                                }

                                FilesystemInspection.UnsafeSymlink,
                                FilesystemInspection.NotDirectory,
                                -> {
                                    "Unsafe SDKMAN candidates directory at $candidates."
                                }

                                is FilesystemInspection.IoError -> {
                                    ZephyrLogger.warn("Unable to inspect SDKMAN candidates directory.", root.cause)
                                    "Unable to read SDKMAN candidates directory at $candidates."
                                }
                            }
                        }
                    }
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to inspect SDKMAN installation.", exception)
                    "Unable to read SDKMAN installation at $home."
                }

            if (reason == null) {
                SdkmanStatus(isInstalled = true, home = home.toString())
            } else {
                SdkmanStatus(isInstalled = false, home = home.toString(), reason = reason)
            }
        }

    override suspend fun cliVersion(): String? {
        val result = ensureEnvironment().runner.run(SdkmanCommand.Version, 8.seconds)
        if (result.timedOut) {
            ZephyrLogger.warn("Unable to read SDKMAN CLI version (timedOut=true, exit=${result.exitCode}).")
            return null
        }
        if (!result.success) {
            ZephyrLogger.warn("Unable to read SDKMAN CLI version (exit=${result.exitCode}).")
            return null
        }
        val rawVersion =
            result.stdout
                .lineSequence()
                .firstOrNull { it.contains("SDKMAN", ignoreCase = true) }
                ?.trim()
                ?: result.stdout.trim().takeIf { it.isNotBlank() }
        return rawVersion
            ?.let(::redactErrorOutput)
            ?.trim()
            ?.takeIf(String::isNotBlank)
    }

    override suspend fun installedCandidates(): List<Candidate> =
        withContext(ioDispatcher) {
            val sdkmanHome = resolvedEnvironment().home
            val candidatesPath = sdkmanHome / "candidates"
            when (val root = inspector(sdkmanHome).safeRoot()) {
                FilesystemInspection.Safe -> {}

                FilesystemInspection.Missing,
                FilesystemInspection.UnsafeSymlink,
                FilesystemInspection.NotDirectory,
                -> {
                    return@withContext emptyList()
                }

                is FilesystemInspection.IoError -> {
                    ZephyrLogger.warn("Unable to inspect SDKMAN candidates directory.", root.cause)
                    throw IllegalStateException("Unable to inspect SDKMAN candidates directory.", root.cause)
                }
            }
            val candidatePaths =
                try {
                    fileSystem.list(candidatesPath)
                } catch (exception: IOException) {
                    ZephyrLogger.warn("Unable to read SDKMAN candidates directory.", exception)
                    throw IllegalStateException("Unable to read SDKMAN candidates directory.", exception)
                }
            candidatePaths
                .mapNotNull { candidatePath ->
                    val metadata =
                        try {
                            fileSystem.metadataOrNull(candidatePath)
                        } catch (exception: IOException) {
                            if (exception.isMissingFileError()) {
                                return@mapNotNull null
                            }
                            ZephyrLogger.warn("Unable to read SDKMAN candidates directory.", exception)
                            throw IllegalStateException("Unable to read SDKMAN candidates directory.", exception)
                        } ?: return@mapNotNull null
                    candidatePath.name.takeIf {
                        metadata.isDirectory && metadata.symlinkTarget == null && isValidCandidate(it)
                    }
                }.mapNotNull { name ->
                    val versions = installedVersionsFor(sdkmanHome, name)
                    if (versions.isEmpty()) return@mapNotNull null
                    val default = defaultVersionFor(sdkmanHome, name)
                    val kind = candidateKindFor(name)
                    Candidate(
                        name = name,
                        displayName = displayNameFor(name),
                        description = null,
                        websiteUrl = null,
                        kind = kind,
                        installedVersions =
                            versions.map {
                                CandidateVersion(
                                    version = it,
                                    isInstalled = true,
                                    isDefault = it == default,
                                    remoteAvailability = RemoteAvailability.Unknown,
                                )
                            },
                        defaultVersion = default,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    )
                }.sortedWith(compareBy<Candidate> { it.kind != com.worxbend.zephyr.domain.CandidateKind.Jdk }.thenBy { it.displayName })
        }

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
        val initialEnv = ensureEnvironment()
        if (!refreshMetadata) {
            cachedCatalogItems(initialEnv.home)?.let { return it }
        }
        if (refreshMetadata) {
            val updateOutcome = refreshCandidateMetadata()
            if (!updateOutcome.success) {
                ZephyrLogger.warn("Continuing catalog load after metadata refresh failure (status=${updateOutcome.status}).")
            }
        }
        val activeEnv = ensureEnvironment()
        val loadGeneration = currentCatalogGeneration()
        val installed = installedCandidates().map { it.name }.toSet()
        val result = activeEnv.runner.run(SdkmanCommand.ListCandidates, 20.seconds)
        if (result.timedOut) {
            ZephyrLogger.warn("SDKMAN sdk list timed out (exit=${result.exitCode}).")
            throw IllegalStateException("sdk list timed out.")
        }
        if (!result.success) {
            ZephyrLogger.warn("SDKMAN sdk list failed (exit=${result.exitCode}).")
            val detail = redactErrorOutput(result.output).trim().ifBlank { "exit ${result.exitCode}" }
            throw IllegalStateException("sdk list failed: $detail")
        }
        if (result.outputIncomplete || COMMAND_OUTPUT_TRUNCATED_MARKER in result.stderr) {
            ZephyrLogger.warn("SDKMAN sdk list returned incomplete output (stdoutLength=${result.stdout.length}).")
            throw IllegalStateException("sdk list returned incomplete output.")
        }
        val parsed = SdkmanListParser.parseCatalog(result.stdout, installed)
        if (parsed.isEmpty()) {
            ZephyrLogger.warn("SDKMAN sdk list returned no parseable packages (stdoutLength=${result.stdout.length}).")
            val preview = redactErrorOutput(result.stdout).take(300)
            throw IllegalStateException("sdk list returned no parseable packages. Output started with: $preview")
        }
        val publishSequence = publishCatalogCache(activeEnv.home, loadGeneration, parsed)
        if (publishSequence != null) {
            catalogDiskCacheMutex.withLock {
                if (isLatestCatalogPublication(activeEnv.home, loadGeneration, publishSequence)) {
                    withContext(ioDispatcher) { candidateCacheStore.save(parsed) }
                }
            }
        }
        return parsed
    }

    override suspend fun cachedCatalog(): com.worxbend.zephyr.data.CandidateMetadataCache? =
        withContext(ioDispatcher) { candidateCacheStore.load() }

    override suspend fun versions(candidate: String): List<CandidateVersion> {
        val report = versionReport(candidate)
        if (report.versions.isEmpty()) throw IllegalStateException("No versions could be read for $candidate.")
        return report.versions
    }

    override suspend fun mergedCandidate(candidate: String): Candidate? {
        validateCandidate(candidate)
        val env = ensureEnvironment()
        val sdkmanHome = env.home
        val (localVersions, default) =
            withContext(ioDispatcher) {
                requireSafeCandidateDirectory(sdkmanHome, candidate)
                installedVersionsFor(sdkmanHome, candidate).toSet() to defaultVersionFor(sdkmanHome, candidate)
            }
        val report = versionReport(candidate, env, validateDirectory = false)
        val remote =
            report.versions.map { version ->
                if (report.isTrusted) {
                    version
                } else {
                    version.copy(
                        remoteAvailability =
                            if (version.remoteAvailability == RemoteAvailability.Available) {
                                RemoteAvailability.Available
                            } else {
                                RemoteAvailability.Unknown
                            },
                    )
                }
            }
        val remoteByVersion = remote.associateBy { it.version }
        val merged =
            (
                remote.map { version ->
                    version.copy(
                        isInstalled = version.isInstalled || version.version in localVersions,
                        isDefault = version.version == default,
                    )
                } +
                    localVersions.filterNot { it in remoteByVersion }.map { version ->
                        CandidateVersion(
                            version = version,
                            isInstalled = true,
                            isDefault = version == default,
                            remoteAvailability = RemoteAvailability.Unknown,
                        )
                    }
            ).distinctBy { it.version }.sortedWith(versionComparator())

        val kind = candidateKindFor(candidate)
        val metadata = cachedCatalogItems(sdkmanHome)?.firstOrNull { it.name == candidate }
        val localOnly =
            merged
                .filter { report.isTrusted && it.isInstalled && it.isConfirmedLocalOnly }
                .map { it.version }
        if (merged.isEmpty() && metadata == null) return null
        return Candidate(
            name = candidate,
            displayName = metadata?.displayName ?: displayNameFor(candidate),
            description = metadata?.description,
            websiteUrl = metadata?.websiteUrl,
            kind = kind,
            installedVersions = merged,
            defaultVersion = default,
            hasLocalOnlyVersions = localOnly.isNotEmpty(),
            localOnlyVersionCount = localOnly.size,
            localOnlyVersions = localOnly,
            remoteEvidence = if (report.isTrusted) RemoteEvidenceState.LiveComplete else RemoteEvidenceState.LivePartial,
        )
    }

    override suspend fun checkConnectivity(): ConnectivityStatus =
        try {
            ConnectivityStatus.from(ensureEnvironment().runner.diagnoseConnectivity(SDKMAN_READ_TIMEOUT))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("SDKMAN connectivity diagnostic failed.", exception)
            ConnectivityStatus.from(
                com.worxbend.zephyr.domain.ConnectivityDiagnostic(
                    route = com.worxbend.zephyr.domain.ConnectivityRouteKind.Direct,
                    checkedAtEpochMillis = System.currentTimeMillis(),
                    latencyMillis = 0,
                    outcome = com.worxbend.zephyr.domain.ConnectivityOutcome.Indeterminate,
                ),
            )
        }

    override suspend fun integrityChecks(): List<IntegrityCheck> =
        withContext(ioDispatcher) {
            val sdkmanHome = resolvedEnvironment().home
            val candidatesPath = sdkmanHome / "candidates"
            val unsafeScriptParents =
                REQUIRED_SDKMAN_SCRIPT_DIRS
                    .filter { dir ->
                        val metadata =
                            try {
                                fileSystem.metadataOrNull(sdkmanHome / dir)
                            } catch (exception: IOException) {
                                ZephyrLogger.warn("Unable to inspect SDKMAN script directory $dir during integrity check.", exception)
                                null
                            }
                        metadata == null || !metadata.isDirectory || metadata.symlinkTarget != null
                    }.toSet()
            val missingScripts =
                REQUIRED_SDKMAN_SCRIPTS.filter { relative ->
                    val parentDir = relative.substringBefore('/')
                    if (parentDir in unsafeScriptParents) return@filter true
                    val metadata =
                        try {
                            fileSystem.metadataOrNull(sdkmanHome / relative)
                        } catch (exception: IOException) {
                            ZephyrLogger.warn("Unable to inspect SDKMAN script $relative during integrity check.", exception)
                            null
                        }
                    metadata == null || !metadata.isRegularFile || metadata.symlinkTarget != null
                }
            val rootInspection = inspector(sdkmanHome).safeRoot()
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
                        ZephyrLogger.warn(
                            "Unable to inspect SDKMAN candidate entry ${path.name} during integrity check.",
                            exception,
                        )
                        unreadableCandidateEntries += path.name
                        return@forEach
                    }
                if (!isValidCandidate(path.name) || metadata?.isDirectory != true || metadata.symlinkTarget != null) {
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
                        ZephyrLogger.warn(
                            "Unable to list SDKMAN candidate directory ${candidatePath.name} during integrity check.",
                            exception,
                        )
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
                                ZephyrLogger.warn(
                                    "Unable to inspect SDKMAN version entry $entryLabel during integrity check.",
                                    exception,
                                )
                                unreadableVersionEntries += entryLabel
                                return@forEach
                            }
                        if (!isValidVersion(versionPath.name) || metadata?.isDirectory != true || metadata.symlinkTarget != null) {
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

            val candidateEntriesCheck =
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
                                "${validCandidates.size} candidate director${if (validCandidates.size == 1) "y" else "ies"} passed validation.",
                        )
                    }
                }

            val versionEntriesCheck =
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

            val defaultLinksCheck =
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

            listOf(
                IntegrityCheck(
                    id = IntegrityCheckId.RequiredScripts,
                    title = "Required scripts",
                    status = if (missingScripts.isEmpty()) IntegrityStatus.Passed else IntegrityStatus.Failed,
                    detail =
                        if (missingScripts.isEmpty()) {
                            "${REQUIRED_SDKMAN_SCRIPTS.size} required SDKMAN scripts are present."
                        } else {
                            "Missing or unsafe: ${missingScripts.joinToString()}."
                        },
                ),
                IntegrityCheck(
                    id = IntegrityCheckId.CandidatesDirectory,
                    title = "Candidates directory",
                    status =
                        if (candidatesDirectoryReadable) {
                            IntegrityStatus.Passed
                        } else {
                            IntegrityStatus.Failed
                        },
                    detail =
                        if (candidatesDirectoryReadable) {
                            "The SDKMAN candidates directory is available."
                        } else {
                            "The SDKMAN candidates directory is missing or unreadable."
                        },
                ),
                candidateEntriesCheck,
                versionEntriesCheck,
                defaultLinksCheck,
            )
        }

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
        withContext(ioDispatcher) {
            val sdkmanHome = resolvedEnvironment().home
            val available = availableDiskBytes(sdkmanHome)
            val siblingCache = mutableMapOf<String, SiblingSizeEstimate>()
            when (transaction) {
                is SdkmanTransaction.Install -> {
                    val sibling = siblingInstallEstimate(sdkmanHome, transaction.candidate, siblingCache)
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
                                "Estimated from the median size of ${sibling.siblingCount} installed ${displayNameFor(
                                    transaction.candidate,
                                )} version(s)."
                            },
                    )
                }

                is SdkmanTransaction.BatchInstall -> {
                    val estimates =
                        transaction.targets.map { target ->
                            siblingInstallEstimate(sdkmanHome, target.candidate, siblingCache).medianBytes
                        }
                    val total = exactStorageSum(estimates)
                    DiskImpactEstimate(
                        kind = if (total != null) DiskImpactKind.Required else DiskImpactKind.Unknown,
                        bytes = total,
                        availableBytes = available,
                        confidence =
                            if (total != null) {
                                EstimateConfidence.Estimated
                            } else {
                                EstimateConfidence.Unknown
                            },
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
                            siblingInstallEstimate(sdkmanHome, command.candidate, siblingCache).medianBytes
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
                        versions = listOf(transaction.version),
                        candidate = transaction.candidate,
                        availableBytes = available,
                    )
                }

                is SdkmanTransaction.BatchUninstall -> {
                    val estimates =
                        transaction.targets.map { target ->
                            reclaimableEstimate(
                                sdkmanHome = sdkmanHome,
                                versions = listOf(target.version),
                                candidate = target.candidate,
                                availableBytes = available,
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
                        versions = transaction.versions,
                        candidate = transaction.candidate,
                        availableBytes = available,
                    )
                }

                is SdkmanTransaction.SetDefault,
                SdkmanTransaction.RefreshMetadata,
                -> {
                    DiskImpactEstimate(
                        kind = DiskImpactKind.None,
                        bytes = 0,
                        availableBytes = available,
                        confidence = EstimateConfidence.Exact,
                        explanation = "This operation does not add or remove an installed candidate version.",
                    )
                }

                SdkmanTransaction.SelfUpdate -> {
                    DiskImpactEstimate(
                        kind = DiskImpactKind.Unknown,
                        availableBytes = available,
                        confidence = EstimateConfidence.Unknown,
                        explanation = "SDKMAN does not publish the size of its own update before execution.",
                    )
                }
            }
        }

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
        val protected = protectedVersions()
        return withContext(ioDispatcher) {
            val context = currentCoroutineContext()
            val sdkmanHome = resolvedEnvironment().home
            val entries =
                candidates
                    .flatMap { candidate ->
                        validateCandidate(candidate.name)
                        candidate.installedVersions
                            .asSequence()
                            .filter(CandidateVersion::isInstalled)
                            .map { version ->
                                context.ensureActive()
                                require(isValidVersion(version.version)) { "Invalid SDKMAN version identifier." }
                                val path = versionPath(sdkmanHome, candidate.name, version.version)
                                VersionStorage(
                                    candidate = candidate.name,
                                    candidateDisplayName = candidate.displayName,
                                    version = version.version,
                                    measurement =
                                        if (versionPathState(sdkmanHome, path) == PathPostcondition.Satisfied) {
                                            measureStorageDirectory(fileSystem, path, checkActive = context::ensureActive)
                                        } else {
                                            StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
                                        },
                                    isDefault = candidate.defaultVersion == version.version,
                                    isProtected = ProtectedVersion(candidate.name, version.version) in protected,
                                    remoteAvailability = version.remoteAvailability,
                                )
                            }.toList()
                    }.sortedWith(com.worxbend.zephyr.domain.storageSizeComparator)
            StorageInventory(
                versions = entries,
                scannedAtEpochMillis = System.currentTimeMillis(),
                availableBytes = availableDiskBytes(sdkmanHome),
            )
        }
    }

    override suspend fun protectedVersions(): Set<ProtectedVersion> =
        protectedVersionsMutex.withLock {
            withContext(ioDispatcher) {
                protectedVersionStore.load()
            }
        }

    override suspend fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        val target = ProtectedVersion(candidate, version)
        return protectedVersionsMutex.withLock {
            withContext(ioDispatcher) {
                try {
                    val current = protectedVersionStore.load()
                    val updated = if (protected) current + target else current - target
                    protectedVersionStore.save(updated)
                    CommandOutcome(
                        success = true,
                        message = if (protected) "Protected $version from cleanup." else "Removed cleanup protection from $version.",
                    )
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    ZephyrLogger.warn("Unable to persist protected SDKMAN versions.", exception)
                    val detail =
                        exception.message
                            ?.let(::redactErrorOutput)
                            ?.trim()
                            ?.takeIf(String::isNotBlank)
                    CommandOutcome(
                        success = false,
                        message =
                            if (detail != null) {
                                "Unable to save protected versions: $detail"
                            } else {
                                "Unable to save protected versions."
                            },
                    )
                }
            }
        }
    }

    override suspend fun refreshCandidateMetadata(): CommandOutcome {
        invalidateCatalogCache()
        return try {
            ensureEnvironment().runner.run(SdkmanCommand.UpdateCandidateMetadata, 30.seconds).toOutcome("Candidate metadata refreshed.")
        } finally {
            invalidateCatalogCache()
        }
    }

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
        val result = ensureEnvironment().runner.run(SdkmanCommand.SelfUpdate, 2.minutes)
        val output = result.output.lowercase()
        return when {
            result.timedOut -> {
                ZephyrLogger.warn("SDKMAN self-update timed out (exit=${result.exitCode}).")
                SdkmanSelfUpdateStatus.Failed("SDKMAN self-update timed out.")
            }

            !result.success -> {
                ZephyrLogger.warn("SDKMAN self-update failed (exit=${result.exitCode}).")
                val detail = redactErrorOutput(result.output).trim()
                SdkmanSelfUpdateStatus.Failed(detail.ifBlank { "SDKMAN self-update failed." })
            }

            result.outputIncomplete || COMMAND_OUTPUT_TRUNCATED_MARKER in result.stderr -> {
                ZephyrLogger.warn("SDKMAN self-update returned incomplete output (stdoutLength=${result.stdout.length}).")
                SdkmanSelfUpdateStatus.Failed("SDKMAN self-update returned incomplete output.")
            }

            "no update" in output || "up-to-date" in output || "up to date" in output -> {
                SdkmanSelfUpdateStatus.UpToDate
            }

            else -> {
                SdkmanSelfUpdateStatus.Updated
            }
        }
    }

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        invalidateCatalogCache()
        return try {
            val env = ensureEnvironment()
            val target = versionPath(env.home, candidate, version)
            when (withContext(ioDispatcher) { versionPathState(env.home, target) }) {
                PathPostcondition.Satisfied -> return alreadySatisfied("$version is already installed.")
                PathPostcondition.Indeterminate -> return indeterminate("The existing $version installation could not be verified safely.")
                PathPostcondition.Unsatisfied -> Unit
            }
            val result = env.runner.run(SdkmanCommand.Install(candidate, version), 10.minutes)
            val postcondition = withContext(ioDispatcher) { versionPathState(env.home, target) }
            result.verifiedOutcome(
                postcondition = postcondition,
                successMessage = "Installed $version.",
                missingMessage = "SDKMAN finished, but $version is not installed.",
            )
        } finally {
            invalidateCatalogCache()
        }
    }

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        val env = ensureEnvironment()
        when (val currentDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }) {
            is DefaultVersionLookup.Resolved -> {
                if (currentDefault.version == version) {
                    return CommandOutcome(false, "Choose another default before uninstalling $version.")
                }
            }

            DefaultVersionLookup.Unverifiable -> {
                return indeterminate("The current default for $candidate could not be verified safely.")
            }

            DefaultVersionLookup.Absent,
            DefaultVersionLookup.BrokenOrEscaping,
            -> {}
        }
        val protected =
            try {
                protectedVersions()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                ZephyrLogger.warn("Unable to read protected SDKMAN versions before uninstalling $candidate $version.", exception)
                return failedPreDispatchOutcome("Unable to verify protected versions before uninstalling $version", exception)
            }
        if (ProtectedVersion(candidate, version) in protected) {
            return CommandOutcome(false, "Unpin $version before uninstalling it.")
        }
        invalidateCatalogCache()
        return try {
            val target = versionPath(env.home, candidate, version)
            when (withContext(ioDispatcher) { versionPathState(env.home, target) }) {
                PathPostcondition.Unsatisfied -> return alreadySatisfied("$version is already absent.")
                PathPostcondition.Indeterminate -> return indeterminate("The $version installation could not be verified safely.")
                PathPostcondition.Satisfied -> Unit
            }
            val result = env.runner.run(SdkmanCommand.Uninstall(candidate, version), 2.minutes)
            val postcondition = withContext(ioDispatcher) { versionPathState(env.home, target).inverted() }
            result.verifiedOutcome(
                postcondition = postcondition,
                successMessage = "Uninstalled $version.",
                missingMessage = "SDKMAN finished, but $version is still installed.",
            )
        } finally {
            invalidateCatalogCache()
        }
    }

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        val env = ensureEnvironment()
        when (withContext(ioDispatcher) { versionPathState(env.home, versionPath(env.home, candidate, version)) }) {
            PathPostcondition.Unsatisfied -> return CommandOutcome(false, "Install $version before making it the default.")
            PathPostcondition.Indeterminate -> return indeterminate("The $version installation could not be verified safely.")
            PathPostcondition.Satisfied -> Unit
        }
        when (val currentDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }) {
            is DefaultVersionLookup.Resolved -> {
                if (currentDefault.version == version) {
                    return alreadySatisfied("$version is already the default.")
                }
            }

            DefaultVersionLookup.Unverifiable -> {
                return indeterminate("The current default for $candidate could not be verified safely.")
            }

            DefaultVersionLookup.Absent,
            DefaultVersionLookup.BrokenOrEscaping,
            -> {}
        }
        val result = env.runner.run(SdkmanCommand.SetDefault(candidate, version), 30.seconds)
        val postcondition = withContext(ioDispatcher) { defaultPostcondition(env.home, candidate, version) }
        return result.verifiedOutcome(
            postcondition = postcondition,
            successMessage = "Default set to $version.",
            missingMessage = "SDKMAN finished, but the default is not $version.",
        )
    }

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome {
        if (!isValidCandidate(candidate)) return invalidCandidateOutcome()
        if (versions.isEmpty()) return CommandOutcome(false, "Select at least one version to clean.")
        if (versions.any { !isValidVersion(it) }) return invalidVersionOutcome()
        val env = ensureEnvironment()
        val default =
            when (val currentDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }) {
                is DefaultVersionLookup.Resolved -> {
                    currentDefault.version
                }

                DefaultVersionLookup.Unverifiable -> {
                    return indeterminate("The current default for $candidate could not be verified safely.")
                }

                DefaultVersionLookup.Absent,
                DefaultVersionLookup.BrokenOrEscaping,
                -> {
                    null
                }
            }
        val requestedVersions = versions.distinct()
        val eligible = requestedVersions.filterNot { it == default }
        if (eligible.size != requestedVersions.size) {
            return CommandOutcome(false, "Choose another default version before cleaning this one.")
        }
        val protected =
            try {
                protectedVersions()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                ZephyrLogger.warn("Unable to read protected SDKMAN versions before cleaning $candidate.", exception)
                return failedPreDispatchOutcome("Unable to verify protected versions before cleaning", exception)
            }
        if (eligible.any { ProtectedVersion(candidate, it) in protected }) {
            return CommandOutcome(false, "Unpin protected versions before cleaning them.")
        }
        val evidence =
            try {
                versionReport(candidate, env, validateDirectory = false)
            } catch (exception: IllegalStateException) {
                ZephyrLogger.warn("Unable to verify local-only versions before cleanup for $candidate.", exception)
                return CommandOutcome(false, "Unable to verify local-only versions. Try scanning again.")
            }
        if (!evidence.isTrusted) {
            ZephyrLogger.warn(
                "Cleanup blocked because SDKMAN version evidence was incomplete for $candidate (issues=${evidence.issues.size}).",
            )
            return CommandOutcome(false, "Cleanup is blocked because live SDKMAN version evidence is incomplete.")
        }
        val installed =
            try {
                withContext(ioDispatcher) { installedVersionsFor(env.home, candidate).toSet() }
            } catch (exception: IllegalStateException) {
                ZephyrLogger.warn("Unable to read installed versions for $candidate before cleanup.", exception)
                return failedPreDispatchOutcome("Unable to verify installed versions for $candidate before cleaning", exception)
            }
        val localOnlyVersions =
            evidence.versions
                .filter { it.isConfirmedLocalOnly && it.version in installed }
                .map { it.version }
                .toSet()
        if (eligible.any { it !in localOnlyVersions }) {
            return CommandOutcome(false, "Only versions confirmed as local-only can be cleaned.")
        }
        invalidateCatalogCache()
        val outcomes = mutableListOf<CommandOutcome>()
        try {
            eligible.forEach { version ->
                val target = versionPath(env.home, candidate, version)
                when (withContext(ioDispatcher) { versionPathState(env.home, target) }) {
                    PathPostcondition.Unsatisfied -> {
                        outcomes += alreadySatisfied("$version is already absent.")
                        return@forEach
                    }

                    PathPostcondition.Indeterminate -> {
                        outcomes += indeterminate("The $version installation could not be verified safely.")
                        return@forEach
                    }

                    PathPostcondition.Satisfied -> {}
                }
                val result = env.runner.run(SdkmanCommand.Uninstall(candidate, version), 2.minutes)
                val postcondition = withContext(ioDispatcher) { versionPathState(env.home, target).inverted() }
                outcomes +=
                    result.verifiedOutcome(
                        postcondition = postcondition,
                        successMessage = "Cleaned $version.",
                        missingMessage = "$version is still installed after cleanup.",
                    )
            }
        } finally {
            invalidateCatalogCache()
        }
        if (eligible.size == 1) {
            return outcomes.single()
        }
        val unsuccessful = outcomes.filterNot { it.success }
        return when {
            unsuccessful.isNotEmpty() -> {
                val hasIndeterminate = unsuccessful.any { it.status == CommandOutcomeStatus.Indeterminate }
                CommandOutcome(
                    success = false,
                    message =
                        if (hasIndeterminate) {
                            "Cleanup could not verify ${unsuccessful.size} of ${eligible.size} version(s)."
                        } else {
                            "Cleanup failed for ${unsuccessful.size} of ${eligible.size} version(s)."
                        },
                    status =
                        if (hasIndeterminate) {
                            CommandOutcomeStatus.Indeterminate
                        } else {
                            CommandOutcomeStatus.Failed
                        },
                )
            }

            outcomes.all { it.status == CommandOutcomeStatus.AlreadySatisfied } -> {
                alreadySatisfied("Selected local-only versions are already absent.")
            }

            outcomes.any { it.status == CommandOutcomeStatus.AppliedWithWarning } -> {
                CommandOutcome(
                    success = true,
                    message = "Cleaned ${eligible.size} local-only version(s), with SDKMAN warnings.",
                    status = CommandOutcomeStatus.AppliedWithWarning,
                )
            }

            else -> {
                CommandOutcome(true, "Cleaned ${eligible.size} local-only version(s).")
            }
        }
    }

    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction =
        withContext(ioDispatcher) {
            val condition =
                when (val typed = command.toTypedCommand()) {
                    is TypedSdkmanCommand.Install -> {
                        if (invalidCommandInput(typed.candidate, typed.version) != null) {
                            PathPostcondition.Indeterminate
                        } else {
                            val sdkmanHome = resolvedEnvironment().home
                            versionPathState(sdkmanHome, versionPath(sdkmanHome, typed.candidate, typed.version))
                        }
                    }

                    is TypedSdkmanCommand.Uninstall -> {
                        if (invalidCommandInput(typed.candidate, typed.version) != null) {
                            PathPostcondition.Indeterminate
                        } else {
                            val sdkmanHome = resolvedEnvironment().home
                            versionPathState(sdkmanHome, versionPath(sdkmanHome, typed.candidate, typed.version)).inverted()
                        }
                    }

                    is TypedSdkmanCommand.SetDefault -> {
                        if (invalidCommandInput(typed.candidate, typed.version) != null) {
                            PathPostcondition.Indeterminate
                        } else {
                            defaultPostcondition(resolvedEnvironment().home, typed.candidate, typed.version)
                        }
                    }

                    TypedSdkmanCommand.UpdateMetadata,
                    TypedSdkmanCommand.SelfUpdate,
                    -> {
                        PathPostcondition.Indeterminate
                    }
                }
            when (condition) {
                PathPostcondition.Satisfied -> CommandSatisfaction.Satisfied
                PathPostcondition.Unsatisfied -> CommandSatisfaction.Unsatisfied
                PathPostcondition.Indeterminate -> CommandSatisfaction.Indeterminate
            }
        }

    private suspend fun versionReport(
        candidate: String,
        env: ResolvedSdkmanEnvironment? = null,
        validateDirectory: Boolean = true,
    ): VersionParseReport {
        validateCandidate(candidate)
        val resolvedEnv = env ?: ensureEnvironment()
        if (validateDirectory) {
            withContext(ioDispatcher) {
                requireSafeCandidateDirectory(resolvedEnv.home, candidate)
            }
        }
        val result = resolvedEnv.runner.run(SdkmanCommand.ListVersions(candidate), 20.seconds)
        if (result.timedOut) {
            val message = "Unable to list versions for $candidate (SDKMAN timed out, exit ${result.exitCode})."
            ZephyrLogger.warn(message)
            throw IllegalStateException(message)
        }
        if (!result.success) {
            val message = "Unable to list versions for $candidate (SDKMAN exit ${result.exitCode})."
            ZephyrLogger.warn(message)
            throw IllegalStateException(message)
        }
        return SdkmanListParser.parseVersionsReport(
            output = result.stdout,
            outputTruncated = result.outputIncomplete || COMMAND_OUTPUT_TRUNCATED_MARKER in result.stderr,
        )
    }

    private fun versionPath(
        sdkmanHome: Path,
        candidate: String,
        version: String,
    ): Path = sdkmanHome / "candidates" / candidate / version

    private fun inspector(sdkmanHome: Path): SdkmanFilesystemInspector = SdkmanFilesystemInspector(fileSystem, sdkmanHome)

    private fun versionPathState(
        sdkmanHome: Path,
        path: Path,
    ): PathPostcondition = inspector(sdkmanHome).versionState(path)

    private fun requireSafeCandidateDirectory(
        sdkmanHome: Path,
        candidate: String,
    ) {
        val inspector = inspector(sdkmanHome)
        when (val root = inspector.safeRoot()) {
            FilesystemInspection.Safe -> {}

            FilesystemInspection.Missing,
            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            -> {
                throw IllegalStateException("Unsafe SDKMAN candidate directory.")
            }

            is FilesystemInspection.IoError -> {
                throw IllegalStateException("Unable to inspect SDKMAN candidates directory.", root.cause)
            }
        }
        when (val candidateInspection = inspector.inspectCandidateDirectory(candidate)) {
            FilesystemInspection.Safe,
            FilesystemInspection.Missing,
            -> {}

            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            -> {
                throw IllegalStateException("Unsafe SDKMAN candidate directory.")
            }

            is FilesystemInspection.IoError -> {
                throw IllegalStateException(
                    "Unable to inspect SDKMAN candidate directory for $candidate.",
                    candidateInspection.cause,
                )
            }
        }
    }

    private fun defaultPostcondition(
        sdkmanHome: Path,
        candidate: String,
        version: String,
    ): PathPostcondition =
        when (val lookup = defaultVersionLookup(sdkmanHome, candidate)) {
            is DefaultVersionLookup.Resolved -> {
                if (lookup.version == version) PathPostcondition.Satisfied else PathPostcondition.Unsatisfied
            }

            DefaultVersionLookup.Absent,
            DefaultVersionLookup.BrokenOrEscaping,
            -> {
                PathPostcondition.Unsatisfied
            }

            DefaultVersionLookup.Unverifiable -> {
                PathPostcondition.Indeterminate
            }
        }

    private fun installedVersionsFor(
        sdkmanHome: Path,
        candidate: String,
    ): List<String> {
        validateCandidate(candidate)
        when (val inspection = inspector(sdkmanHome).safeCandidate(candidate)) {
            FilesystemInspection.Safe -> {}

            FilesystemInspection.Missing,
            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            -> {
                return emptyList()
            }

            is FilesystemInspection.IoError -> {
                ZephyrLogger.warn("Unable to inspect SDKMAN candidate directory for $candidate.", inspection.cause)
                throw IllegalStateException("Unable to inspect SDKMAN candidate directory for $candidate.", inspection.cause)
            }
        }
        val candidatePath = sdkmanHome / "candidates" / candidate
        val versionPaths =
            try {
                fileSystem.list(candidatePath)
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to read installed versions for $candidate.", exception)
                throw IllegalStateException("Unable to read installed versions for $candidate.", exception)
            }
        return versionPaths
            .mapNotNull { versionPath ->
                val metadata =
                    try {
                        fileSystem.metadataOrNull(versionPath)
                    } catch (exception: IOException) {
                        if (exception.isMissingFileError()) {
                            return@mapNotNull null
                        }
                        ZephyrLogger.warn("Unable to read installed versions for $candidate.", exception)
                        throw IllegalStateException("Unable to read installed versions for $candidate.", exception)
                    } ?: return@mapNotNull null
                versionPath.name.takeIf {
                    it != "current" && metadata.isDirectory && metadata.symlinkTarget == null && isValidVersion(it)
                }
            }.sorted()
    }

    private suspend fun siblingInstallEstimate(
        sdkmanHome: Path,
        candidate: String,
        cache: MutableMap<String, SiblingSizeEstimate>,
    ): SiblingSizeEstimate {
        validateCandidate(candidate)
        cache[candidate]?.let { return it }
        val siblingSizes =
            installedVersionsFor(sdkmanHome, candidate)
                .mapNotNull { version -> directorySize(sdkmanHome, sdkmanHome / "candidates" / candidate / version) }
                .filter { it > 0 }
                .sorted()
        val estimate =
            SiblingSizeEstimate(
                siblingCount = siblingSizes.size,
                medianBytes = siblingSizes.takeIf { it.isNotEmpty() }?.let(::medianSize),
            )
        cache[candidate] = estimate
        return estimate
    }

    private suspend fun reclaimableEstimate(
        sdkmanHome: Path,
        versions: List<String>,
        candidate: String,
        availableBytes: Long?,
    ): DiskImpactEstimate {
        validateCandidate(candidate)
        require(versions.all(::isValidVersion)) { "Invalid SDKMAN version identifier." }
        val sizes =
            versions.map { version ->
                directorySize(sdkmanHome, sdkmanHome / "candidates" / candidate / version)
            }
        val total = exactStorageSum(sizes)
        val exact = total != null
        return DiskImpactEstimate(
            kind = if (exact) DiskImpactKind.Reclaimable else DiskImpactKind.Unknown,
            bytes = total.takeIf { exact },
            availableBytes = availableBytes,
            confidence = if (exact) EstimateConfidence.Exact else EstimateConfidence.Unknown,
            explanation =
                if (exact) {
                    "Calculated from ${versions.size} installed version director${if (versions.size == 1) "y" else "ies"}."
                } else {
                    "One or more installed version directories could not be measured."
                },
        )
    }

    private suspend fun directorySize(
        sdkmanHome: Path,
        root: Path,
    ): Long? {
        if (versionPathState(sdkmanHome, root) != PathPostcondition.Satisfied) return null
        val context = currentCoroutineContext()
        return (measureStorageDirectory(fileSystem, root, checkActive = context::ensureActive) as? StorageMeasurement.Exact)?.bytes
    }

    private fun availableDiskBytes(sdkmanHome: Path): Long? =
        try {
            java.nio.file.Files
                .getFileStore(
                    java.nio.file.Path
                        .of(sdkmanHome.toString()),
                ).usableSpace
        } catch (_: IOException) {
            null
        } catch (_: InvalidPathException) {
            null
        } catch (_: SecurityException) {
            null
        }

    private fun defaultVersionFor(
        sdkmanHome: Path,
        candidate: String,
    ): String? {
        validateCandidate(candidate)
        return (defaultVersionLookup(sdkmanHome, candidate) as? DefaultVersionLookup.Resolved)?.version
    }

    private fun defaultVersionLookup(
        sdkmanHome: Path,
        candidate: String,
    ): DefaultVersionLookup {
        validateCandidate(candidate)
        val candidatePath = sdkmanHome / "candidates" / candidate
        return inspectCurrentLink(sdkmanHome, candidatePath, candidatePath / "current")
    }

    private fun inspectCurrentLink(
        sdkmanHome: Path,
        candidatePath: Path,
        currentPath: Path,
    ): DefaultVersionLookup {
        val inspector = inspector(sdkmanHome)
        if (inspector.safeRoot() != FilesystemInspection.Safe) {
            return DefaultVersionLookup.Unverifiable
        }
        when (inspector.inspectCandidateDirectory(candidatePath.name)) {
            FilesystemInspection.Safe -> {}

            FilesystemInspection.Missing -> {
                return DefaultVersionLookup.Absent
            }

            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            is FilesystemInspection.IoError,
            -> {
                return DefaultVersionLookup.Unverifiable
            }
        }
        val currentMetadata =
            try {
                fileSystem.metadataOrNull(currentPath)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    DefaultVersionLookup.Absent
                } else {
                    DefaultVersionLookup.Unverifiable
                }
            } ?: return DefaultVersionLookup.Absent
        val symlinkTarget = currentMetadata.symlinkTarget ?: return DefaultVersionLookup.Unverifiable
        val candidateNio =
            parseNioPathOrNull(candidatePath.toString())?.toAbsolutePath()?.normalize()
                ?: return DefaultVersionLookup.Unverifiable
        val rawTarget = parseNioPathOrNull(symlinkTarget.toString()) ?: return DefaultVersionLookup.BrokenOrEscaping
        if (rawTarget.any { it.toString() == ".." }) return DefaultVersionLookup.BrokenOrEscaping
        val resolvedTarget =
            if (rawTarget.isAbsolute) {
                rawTarget.normalize()
            } else {
                candidateNio.resolve(rawTarget).normalize()
            }
        val resolvedParent = resolvedTarget.parent ?: return DefaultVersionLookup.BrokenOrEscaping
        val version = resolvedTarget.fileName?.toString()?.takeIf(::isValidVersion) ?: return DefaultVersionLookup.BrokenOrEscaping
        val canonicalParent =
            try {
                fileSystem.canonicalize(resolvedParent.toString().toPath())
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    DefaultVersionLookup.BrokenOrEscaping
                } else {
                    DefaultVersionLookup.Unverifiable
                }
            }
        if (canonicalParent != candidatePath) return DefaultVersionLookup.BrokenOrEscaping
        val resolvedTargetPath = resolvedTarget.toString().toPath()
        val targetMetadata =
            try {
                fileSystem.metadataOrNull(resolvedTargetPath)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    DefaultVersionLookup.BrokenOrEscaping
                } else {
                    DefaultVersionLookup.Unverifiable
                }
            } ?: return DefaultVersionLookup.BrokenOrEscaping
        if (targetMetadata.symlinkTarget != null || !targetMetadata.isDirectory) {
            return DefaultVersionLookup.BrokenOrEscaping
        }
        val canonicalTarget =
            try {
                fileSystem.canonicalize(resolvedTargetPath)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    DefaultVersionLookup.BrokenOrEscaping
                } else {
                    DefaultVersionLookup.Unverifiable
                }
            }
        val expectedVersionPath = candidatePath / version
        if (canonicalTarget != expectedVersionPath) {
            return DefaultVersionLookup.BrokenOrEscaping
        }
        val canonicalCurrent =
            try {
                fileSystem.canonicalize(currentPath)
            } catch (exception: IOException) {
                return if (exception.isMissingFileError()) {
                    DefaultVersionLookup.BrokenOrEscaping
                } else {
                    DefaultVersionLookup.Unverifiable
                }
            }
        return if (canonicalCurrent == expectedVersionPath) {
            DefaultVersionLookup.Resolved(version)
        } else {
            DefaultVersionLookup.BrokenOrEscaping
        }
    }

    private fun locateHome(): ResolvedSdkmanEnvironment {
        val configuredHome = sdkmanHomeResolver()
        val home =
            try {
                fileSystem.canonicalize(configuredHome)
            } catch (_: IOException) {
                configuredHome
            }
        return ResolvedSdkmanEnvironment(
            configuredHome = configuredHome,
            home = home,
            runner = commandRunnerFactory(home),
        )
    }

    private fun refreshEnvironment(): ResolvedSdkmanEnvironment =
        synchronized(environmentLock) {
            val previousHome = environment.get()?.home
            val resolved = locateHome()
            environment.set(resolved)
            if (previousHome != null && previousHome != resolved.home) {
                invalidateCatalogCache()
            }
            resolved
        }

    private fun currentCatalogGeneration(): Long = synchronized(catalogCacheLock) { catalogMutationGeneration }

    private fun cachedCatalogItems(home: Path): List<CandidateCatalogItem>? =
        synchronized(catalogCacheLock) {
            catalogCache
                ?.takeIf { it.home == home && it.generation == catalogMutationGeneration }
                ?.items
        }

    private fun publishCatalogCache(
        home: Path,
        expectedGeneration: Long,
        items: List<CandidateCatalogItem>,
    ): Long? =
        synchronized(catalogCacheLock) {
            if (catalogMutationGeneration != expectedGeneration || environment.get()?.home != home) {
                return null
            }
            val publishSequence = ++catalogPublishSequence
            catalogCache = CatalogCacheEntry(home = home, generation = expectedGeneration, items = items)
            publishSequence
        }

    private fun isLatestCatalogPublication(
        home: Path,
        expectedGeneration: Long,
        expectedPublishSequence: Long,
    ): Boolean =
        synchronized(catalogCacheLock) {
            catalogMutationGeneration == expectedGeneration &&
                catalogPublishSequence == expectedPublishSequence &&
                environment.get()?.home == home
        }

    private fun invalidateCatalogCache() {
        synchronized(catalogCacheLock) {
            catalogMutationGeneration += 1L
            catalogCache = null
        }
    }

    private fun resolvedEnvironment(): ResolvedSdkmanEnvironment {
        environment.get()?.let { return it }
        return synchronized(environmentLock) {
            environment.get() ?: locateHome().also(environment::set)
        }
    }

    private suspend fun ensureEnvironment(): ResolvedSdkmanEnvironment =
        environment.get() ?: withContext(ioDispatcher) { resolvedEnvironment() }

    private fun redactErrorOutput(text: String): String {
        val resolvedEnv = environment.get()
        val sensitivePaths =
            defaultSensitivePaths(
                extraPaths = listOf(resolvedEnv?.configuredHome?.toString(), resolvedEnv?.home?.toString()),
            )
        return SensitiveTextRedactor(sensitivePaths).redact(text)
    }

    private fun failedPreDispatchOutcome(
        prefix: String,
        exception: Exception,
    ): CommandOutcome {
        val detail =
            exception.message
                ?.let(::redactErrorOutput)
                ?.trim()
                ?.takeIf(String::isNotBlank)
        val message = if (detail != null) "$prefix: $detail" else "$prefix."
        return CommandOutcome(false, message, CommandOutcomeStatus.Failed)
    }

    private fun invalidCommandInput(
        candidate: String,
        version: String,
    ): CommandOutcome? =
        when {
            !isValidCandidate(candidate) -> invalidCandidateOutcome()
            !isValidVersion(version) -> invalidVersionOutcome()
            else -> null
        }

    private fun validateCandidate(candidate: String) {
        require(isValidCandidate(candidate)) { "Invalid SDKMAN candidate name." }
    }

    private fun isValidCandidate(candidate: String): Boolean = isValidSdkmanCandidateName(candidate)

    private fun isValidVersion(version: String): Boolean = isValidSdkmanVersion(version)

    private fun invalidCandidateOutcome(): CommandOutcome = CommandOutcome(false, "Invalid SDKMAN candidate name.")

    private fun invalidVersionOutcome(): CommandOutcome = CommandOutcome(false, "Invalid SDKMAN version identifier.")

    private fun SdkmanCommandResult.toOutcome(successMessage: String): CommandOutcome =
        when {
            timedOut -> {
                indeterminate("SDKMAN timed out before finishing.")
            }

            success -> {
                CommandOutcome(
                    success = true,
                    message =
                        stdout
                            .lineSequence()
                            .lastOrNull { it.isNotBlank() }
                            ?.trim()
                            ?.let(::redactErrorOutput)
                            ?: successMessage,
                )
            }

            else -> {
                val detail = redactErrorOutput(output).trim()
                CommandOutcome(false, detail.ifBlank { "SDKMAN command failed." }, CommandOutcomeStatus.Failed)
            }
        }

    private fun SdkmanCommandResult.verifiedOutcome(
        postcondition: PathPostcondition,
        successMessage: String,
        missingMessage: String,
    ): CommandOutcome {
        if (timedOut) {
            return indeterminate(
                "SDKMAN timed out before finishing; the resulting filesystem state must be verified before retrying.",
            )
        }
        return when (postcondition) {
            PathPostcondition.Satisfied -> {
                if (success) {
                    CommandOutcome(true, successMessage, CommandOutcomeStatus.Applied)
                } else {
                    CommandOutcome(
                        success = true,
                        message = "$successMessage SDKMAN exited with code $exitCode.",
                        status = CommandOutcomeStatus.AppliedWithWarning,
                    )
                }
            }

            PathPostcondition.Unsatisfied -> {
                CommandOutcome(
                    success = false,
                    message =
                        if (success) {
                            missingMessage
                        } else {
                            "SDKMAN exited with code $exitCode and the requested change was not applied."
                        },
                    status = CommandOutcomeStatus.Failed,
                )
            }

            PathPostcondition.Indeterminate -> {
                indeterminate(
                    "SDKMAN finished, but the resulting filesystem state could not be verified safely.",
                )
            }
        }
    }

    private fun alreadySatisfied(message: String): CommandOutcome = CommandOutcome(true, message, CommandOutcomeStatus.AlreadySatisfied)

    private fun indeterminate(message: String): CommandOutcome = CommandOutcome(false, message, CommandOutcomeStatus.Indeterminate)

    private data class ResolvedSdkmanEnvironment(
        val configuredHome: Path,
        val home: Path,
        val runner: SdkmanCommandRunner,
    )

    private data class CatalogCacheEntry(
        val home: Path,
        val generation: Long,
        val items: List<CandidateCatalogItem>,
    )

    private data class SiblingSizeEstimate(
        val siblingCount: Int,
        val medianBytes: Long?,
    )

    private sealed interface DefaultVersionLookup {
        data class Resolved(
            val version: String,
        ) : DefaultVersionLookup

        data object Absent : DefaultVersionLookup

        data object BrokenOrEscaping : DefaultVersionLookup

        data object Unverifiable : DefaultVersionLookup
    }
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
                    // JDKs ship relative links (e.g. legal/). Never follow or list one: it adds no payload
                    // bytes, and its recorded fingerprint still detects a change during the scan.
                }

                metadata.isDirectory -> {
                    pending.add(child)
                }

                metadata.isRegularFile -> {
                    val size =
                        metadata.size
                            ?: return StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)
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

private fun parseNioPathOrNull(raw: String): java.nio.file.Path? =
    try {
        java.nio.file.Path
            .of(raw)
    } catch (_: InvalidPathException) {
        null
    }

private data class StorageFingerprint(
    val isRegularFile: Boolean,
    val isDirectory: Boolean,
    val symlinkTarget: Path?,
    val size: Long?,
    val createdAtMillis: Long?,
    val lastModifiedAtMillis: Long?,
)

private fun okio.FileMetadata.storageFingerprint(): StorageFingerprint =
    StorageFingerprint(
        isRegularFile = isRegularFile,
        isDirectory = isDirectory,
        symlinkTarget = symlinkTarget,
        size = size,
        createdAtMillis = createdAtMillis,
        lastModifiedAtMillis = lastModifiedAtMillis,
    )

private fun PathPostcondition.inverted(): PathPostcondition =
    when (this) {
        PathPostcondition.Satisfied -> PathPostcondition.Unsatisfied
        PathPostcondition.Unsatisfied -> PathPostcondition.Satisfied
        PathPostcondition.Indeterminate -> PathPostcondition.Indeterminate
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
        "${invalid.take(MAX_INTEGRITY_DETAIL_ITEMS).joinToString()}."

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
        detail =
            if (invalid.isEmpty()) {
                successDetail
            } else {
                formatMalformedIntegrityDetail(invalid)
            },
    )

private const val MAX_DISK_ESTIMATE_ENTRIES = 1_000_000
private const val STORAGE_SCAN_CANCELLATION_CHECK_INTERVAL = 256
private const val COMMAND_OUTPUT_TRUNCATED_MARKER = "Command output was truncated."
private const val MAX_INTEGRITY_DETAIL_ITEMS = 5
private val SDKMAN_READ_TIMEOUT = 8.seconds
private val REQUIRED_SDKMAN_SCRIPT_DIRS = listOf("bin", "src")
private val REQUIRED_SDKMAN_SCRIPTS =
    listOf(
        "bin/sdkman-init.sh",
        "src/sdkman-main.sh",
        "src/sdkman-list.sh",
        "src/sdkman-install.sh",
        "src/sdkman-uninstall.sh",
        "src/sdkman-default.sh",
        "src/sdkman-update.sh",
        "src/sdkman-selfupdate.sh",
    )

internal fun resolveDefaultSdkmanHome(
    sdkmanDir: String? = System.getenv("SDKMAN_DIR"),
    userHome: String? = System.getProperty("user.home"),
): Path {
    val configured =
        sdkmanDir
            ?.takeIf(String::isNotBlank)
            ?.let(::parseNioPathOrNull)
            ?.takeIf(java.nio.file.Path::isAbsolute)
            ?.normalize()
    if (configured != null) return configured.toString().toPath()
    if (!sdkmanDir.isNullOrBlank()) {
        ZephyrLogger.warn("Ignoring relative or invalid SDKMAN_DIR environment value; falling back to user.home.")
    }
    val resolvedUserHome =
        requireNotNull(userHome?.takeIf(String::isNotBlank)) {
            "Unable to determine SDKMAN home directory because user.home is unavailable."
        }
    return "$resolvedUserHome/.sdkman".toPath()
}

private fun defaultSdkmanHome(): Path = resolveDefaultSdkmanHome()
