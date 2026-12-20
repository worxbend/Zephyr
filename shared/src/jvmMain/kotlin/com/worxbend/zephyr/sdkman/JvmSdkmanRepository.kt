package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.TypedSdkmanCommand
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import java.nio.file.Path as NioPath

class JvmSdkmanRepository internal constructor(
    private val fileSystem: FileSystem,
    private val sdkmanHomeResolver: () -> Path = ::defaultSdkmanHome,
    private val protectedVersionStore: ProtectedVersionStore = InMemoryProtectedVersionStore(),
    private val candidateCacheStore: CandidateMetadataCacheStore = NoOpCandidateMetadataCacheStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val apiClient: SdkmanApiClient = JdkHttpSdkmanApiClient(),
    private val filesystemManager: SdkmanFilesystemManager = SdkmanFilesystemManager(),
    private val configStore: SdkmanConfigStore = SdkmanConfigStore(),
    private val archiveExtractor: SdkmanArchiveExtractor = SdkmanArchiveExtractor(),
    private val platformResolver: (NioPath, SdkmanConfig) -> SdkmanPlatform = { home, config ->
        SdkmanPlatform.resolveForHome(home, config)
    },
    private val checksumVerifier: suspend (NioPath, Map<String, String>, Boolean) -> ChecksumVerificationResult =
        SdkmanChecksumVerifier::verify,
    private val hookNormalizer: suspend (String, String, SdkmanPlatform, NioPath) -> NioPath = SdkmanHookNormalizer::normalize,
) : SdkmanRepository {
    constructor(
        fileSystem: FileSystem,
        sdkmanHomeResolver: () -> Path = ::defaultSdkmanHome,
        protectedVersionStore: ProtectedVersionStore = InMemoryProtectedVersionStore(),
        candidateCacheStore: CandidateMetadataCacheStore = NoOpCandidateMetadataCacheStore,
        apiClient: SdkmanApiClient = JdkHttpSdkmanApiClient(),
    ) : this(
        fileSystem = fileSystem,
        sdkmanHomeResolver = sdkmanHomeResolver,
        protectedVersionStore = protectedVersionStore,
        candidateCacheStore = candidateCacheStore,
        ioDispatcher = Dispatchers.IO,
        apiClient = apiClient,
    )

    private val storageAndIntegrity = SdkmanStorageAndIntegrity(fileSystem)
    private val environment = AtomicReference<ResolvedSdkmanEnvironment?>(null)
    private val environmentLock = Any()
    private val catalogCacheLock = Any()
    private val catalogDiskCacheMutex = Mutex()
    private var catalogMutationGeneration = 0L
    private var catalogPublishSequence = 0L
    private var catalogCache: CatalogCacheEntry? = null
    private val protectedVersionsMutex = Mutex()
    private val operationMutex = Mutex()

    override suspend fun detect(): SdkmanStatus =
        withContext(ioDispatcher) {
            val env = refreshEnvironment()
            val home = env.home
            val candidates = home / "candidates"
            val reason =
                try {
                    inspectHomeDirectoryReason(home)
                        ?: when (val root = inspector(home).safeRoot()) {
                            FilesystemInspection.Safe -> {
                                val unsafeOptional =
                                    SDKMAN_OPTIONAL_CORE_DIRS.firstOrNull { child ->
                                        val meta = fileSystem.metadataOrNull(home.resolveRelativeSegments(child))
                                        meta != null && (meta.symlinkTarget != null || !meta.isDirectory)
                                    }
                                if (unsafeOptional != null) {
                                    "Unsafe SDKMAN $unsafeOptional directory at ${home.resolveRelativeSegments(unsafeOptional)}."
                                } else {
                                    val initMeta = fileSystem.metadataOrNull(home / "bin" / "sdkman-init.sh")
                                    if (initMeta != null && (initMeta.symlinkTarget != null || !initMeta.isRegularFile)) {
                                        "Unsafe SDKMAN init script at ${home / "bin" / "sdkman-init.sh"}."
                                    } else {
                                        null
                                    }
                                }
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

    override suspend fun cliVersion(): String =
        withContext(ioDispatcher) {
            val homeNio = parseNioPathOrNull(ensureEnvironment().home.toString())
            val cliVersion = homeNio?.let(filesystemManager::readInstalledCliVersion)
            if (cliVersion != null) {
                "Zephyr Native Core (SDKMAN API v2; CLI $cliVersion)"
            } else {
                "Zephyr Native Core (SDKMAN API v2)"
            }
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
                            ZephyrLogger.warn("Unable to inspect SDKMAN candidate entry ${candidatePath.name}.", exception)
                            throw IllegalStateException(
                                "Unable to inspect SDKMAN candidate entry ${candidatePath.name}.",
                                exception,
                            )
                        }
                    val name = candidatePath.name
                    if (metadata?.isDirectory != true || metadata.symlinkTarget != null || !isValidCandidate(name)) {
                        return@mapNotNull null
                    }
                    val versions = installedVersionsFor(sdkmanHome, name)
                    if (versions.isEmpty()) return@mapNotNull null
                    val default = defaultVersionFor(sdkmanHome, name)
                    val catalogMetadata = cachedCatalogItems(sdkmanHome)?.firstOrNull { it.name == name }
                    Candidate(
                        name = name,
                        displayName = catalogMetadata?.displayName ?: displayNameFor(name),
                        description = catalogMetadata?.description,
                        websiteUrl = catalogMetadata?.websiteUrl,
                        kind = candidateKindFor(name),
                        installedVersions =
                            versions
                                .map { version ->
                                    CandidateVersion(
                                        version = version,
                                        isInstalled = true,
                                        isDefault = version == default,
                                        remoteAvailability = RemoteAvailability.Unknown,
                                    )
                                }.sortedWith(SdkmanApiResponseParser.versionComparator()),
                        defaultVersion = default,
                        hasLocalOnlyVersions = false,
                        localOnlyVersionCount = 0,
                        localOnlyVersions = emptyList(),
                    )
                }.sortedWith(compareBy<Candidate> { it.kind != CandidateKind.Jdk }.thenBy { it.displayName })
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
        val config = loadConfig(activeEnv.home)
        val rawCatalog =
            try {
                apiClient.fetchCandidatesCatalogRaw(config, CATALOG_READ_TIMEOUT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: SdkmanApiException) {
                ZephyrLogger.warn("SDKMAN catalog fetch failed (timedOut=${exception.timedOut}, status=${exception.statusCode}).")
                val detail = redactErrorOutput(exception.message.orEmpty()).ifBlank { "network error" }
                throw IllegalStateException("SDKMAN catalog fetch failed: $detail", exception)
            }
        val parsed = SdkmanApiResponseParser.parseCatalog(rawCatalog, installed)
        if (parsed.isEmpty()) {
            ZephyrLogger.warn("SDKMAN catalog endpoint returned no parseable packages (length=${rawCatalog.length}).")
            val preview = redactErrorOutput(rawCatalog).take(300)
            throw IllegalStateException("SDKMAN catalog returned no parseable packages. Output started with: $preview")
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
        val report = versionReport(candidate, env, localVersions, default, validateDirectory = false)
        val merged = report.versions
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
            val env = ensureEnvironment()
            val config = loadConfig(env.home)
            ConnectivityStatus.from(apiClient.probeHealth(config, SDKMAN_READ_TIMEOUT))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ZephyrLogger.warn("SDKMAN connectivity diagnostic failed.", exception)
            ConnectivityStatus.from(
                ConnectivityDiagnostic(
                    route = ConnectivityRouteKind.Direct,
                    checkedAtEpochMillis = System.currentTimeMillis(),
                    latencyMillis = 0,
                    outcome = ConnectivityOutcome.Indeterminate,
                ),
            )
        }

    override suspend fun integrityChecks(): List<IntegrityCheck> =
        withContext(ioDispatcher) {
            storageAndIntegrity.integrityChecks(
                sdkmanHome = resolvedEnvironment().home,
                inspectCurrentLink = ::inspectCurrentLink,
            )
        }

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
        withContext(ioDispatcher) {
            val context = currentCoroutineContext()
            storageAndIntegrity.estimateDiskImpact(
                sdkmanHome = resolvedEnvironment().home,
                transaction = transaction,
                installedVersionsFor = ::installedVersionsFor,
                versionPathState = ::versionPathState,
                checkActive = context::ensureActive,
            )
        }

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
        val protected = protectedVersions()
        return withContext(ioDispatcher) {
            val context = currentCoroutineContext()
            storageAndIntegrity.storageInventory(
                sdkmanHome = resolvedEnvironment().home,
                candidates = candidates,
                protected = protected,
                versionPathState = ::versionPathState,
                checkActive = context::ensureActive,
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
        return protectedVersionsMutex.withLock {
            try {
                withContext(ioDispatcher) {
                    val current = protectedVersionStore.load()
                    val target = ProtectedVersion(candidate, version)
                    val updated = if (protected) current + target else current - target
                    if (updated != current) {
                        protectedVersionStore.save(updated)
                    }
                }
                CommandOutcome(
                    success = true,
                    message = if (protected) "Pinned $version as protected." else "Removed protection from $version.",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                ZephyrLogger.warn("Unable to update protected version state for $candidate $version.", exception)
                CommandOutcome(
                    success = false,
                    message =
                        redactErrorOutput(
                            exception.message?.takeIf(String::isNotBlank)
                                ?: "Unable to update protected version state for $version.",
                        ),
                )
            }
        }
    }

    override suspend fun refreshCandidateMetadata(): CommandOutcome =
        operationMutex.withLock {
            invalidateCatalogCache()
            try {
                val env = ensureEnvironment()
                val home = env.home
                val homeNio = requireHomeNio(home)
                withContext(ioDispatcher) { preflightRefreshHome(home) }?.let { return@withLock it }
                val config = loadConfig(home)
                val ids = apiClient.fetchCandidateIds(config, METADATA_REFRESH_TIMEOUT)
                val platform = resolvePlatform(homeNio, config)
                withContext(ioDispatcher) {
                    if (!Files.exists(homeNio, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(homeNio)) {
                        filesystemManager.bootstrapStandaloneHome(homeNio, platform)
                    } else {
                        filesystemManager.ensureRuntimeLayout(homeNio, platform)
                    }
                    val refreshedEnv = refreshEnvironment()
                    val canonicalHomeNio = requireHomeNio(refreshedEnv.home)
                    sweepAbandonedArtifactsBestEffort(canonicalHomeNio)
                    filesystemManager.writeCandidatesCache(canonicalHomeNio, ids)
                }
                CommandOutcome(true, "Candidate metadata refreshed (${ids.size} candidates).")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: SdkmanApiException) {
                ZephyrLogger.warn("SDKMAN metadata refresh failed (timedOut=${exception.timedOut}, status=${exception.statusCode}).")
                CommandOutcome(
                    success = false,
                    message = redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to refresh candidate metadata." },
                    status = if (exception.timedOut) CommandOutcomeStatus.Indeterminate else CommandOutcomeStatus.Failed,
                )
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to persist SDKMAN candidate metadata.", exception)
                CommandOutcome(
                    success = false,
                    message = redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to persist candidate metadata." },
                )
            } finally {
                invalidateCatalogCache()
            }
        }

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
        val status = detect()
        if (!status.isInstalled) {
            return SdkmanSelfUpdateStatus.Failed(
                status.reason ?: "SDKMAN home is unavailable or unsafe.",
            )
        }
        val outcome = refreshCandidateMetadata()
        return if (outcome.success) {
            SdkmanSelfUpdateStatus.UpToDate
        } else {
            SdkmanSelfUpdateStatus.Failed(
                message = outcome.message.ifBlank { "Unable to verify SDKMAN API connectivity and refresh metadata." },
                indeterminate = outcome.status == CommandOutcomeStatus.Indeterminate,
            )
        }
    }

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        return operationMutex.withLock {
            invalidateCatalogCache()
            var env = ensureEnvironment()
            var home = env.home
            try {
                var homeNio = requireHomeNio(home)
                var bootstrapped = false
                var config: SdkmanConfig? = null
                var platform: SdkmanPlatform? = null

                when (val root = withContext(ioDispatcher) { inspector(home).safeRoot() }) {
                    FilesystemInspection.Safe -> {}

                    FilesystemInspection.Missing -> {
                        val initialConfig = loadConfig(home)
                        val initialPlatform = resolvePlatform(homeNio, initialConfig)
                        withContext(ioDispatcher) {
                            if (!Files.exists(homeNio, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(homeNio)) {
                                filesystemManager.bootstrapStandaloneHome(homeNio, initialPlatform)
                            } else {
                                filesystemManager.ensureRuntimeLayout(homeNio, initialPlatform)
                            }
                            env = refreshEnvironment()
                        }
                        home = env.home
                        homeNio = requireHomeNio(home)
                        config = loadConfig(home)
                        platform = resolvePlatform(homeNio, config)
                        bootstrapped = true
                    }

                    FilesystemInspection.UnsafeSymlink,
                    FilesystemInspection.NotDirectory,
                    -> {
                        return@withLock indeterminate("The SDKMAN home directory could not be verified safely.")
                    }

                    is FilesystemInspection.IoError -> {
                        ZephyrLogger.warn("Unable to inspect SDKMAN home directory before installing $candidate $version.", root.cause)
                        return@withLock indeterminate("The SDKMAN home directory could not be verified safely.")
                    }
                }

                val target = versionPath(home, candidate, version)
                when (withContext(ioDispatcher) { versionPathState(home, target) }) {
                    PathPostcondition.Satisfied -> {
                        return@withLock alreadySatisfied("$version is already installed.")
                    }

                    PathPostcondition.Indeterminate -> {
                        return@withLock indeterminate("The existing $version installation could not be verified safely.")
                    }

                    PathPostcondition.Unsatisfied -> {}
                }

                val activeConfig = config ?: loadConfig(home)
                val activePlatform = platform ?: resolvePlatform(homeNio, activeConfig)
                withContext(ioDispatcher) {
                    if (!bootstrapped) {
                        filesystemManager.ensureRuntimeLayout(homeNio, activePlatform)
                    }
                    sweepAbandonedArtifactsBestEffort(homeNio)
                }

                val valid = apiClient.validateVersion(candidate, version, activePlatform, activeConfig, SDKMAN_READ_TIMEOUT)
                if (!valid) {
                    return@withLock CommandOutcome(false, "$candidate $version is not available for ${activePlatform.apiCode}.")
                }

                val spec = apiClient.resolveBrokerDownload(candidate, version, activePlatform, activeConfig, SDKMAN_READ_TIMEOUT)
                if (spec.archiveType != SdkmanArchiveType.Unknown && !spec.archiveType.isNativelySupported) {
                    return@withLock CommandOutcome(
                        false,
                        "Archive format '${spec.archiveType.headerValue}' for $candidate $version is not supported natively.",
                    )
                }

                val stagingDir = withContext(ioDispatcher) { filesystemManager.createOperationStagingDir(homeNio) }
                try {
                    val archivePath = stagingDir.resolve("$candidate-$version.bin")
                    val downloaded = apiClient.downloadArtifact(spec, archivePath, activeConfig, INSTALL_TIMEOUT)
                    if (!downloaded.resolvedArchiveType.isNativelySupported) {
                        return@withLock CommandOutcome(
                            false,
                            "Unsupported archive format '${downloaded.resolvedArchiveType.headerValue}' for $candidate $version.",
                        )
                    }

                    when (
                        val checksum =
                            withContext(ioDispatcher) {
                                checksumVerifier(archivePath, spec.checksums, activeConfig.checksumEnable)
                            }
                    ) {
                        is ChecksumVerificationResult.Failed -> {
                            return@withLock CommandOutcome(false, checksum.reason)
                        }

                        ChecksumVerificationResult.SkippedDisabled,
                        ChecksumVerificationResult.SkippedNoneAdvertised,
                        is ChecksumVerificationResult.Verified,
                        -> {}
                    }

                    val extractDir = stagingDir.resolve("extract")
                    withContext(ioDispatcher) {
                        archiveExtractor.extract(archivePath, downloaded.resolvedArchiveType, extractDir)
                        val normalizedRoot = hookNormalizer(candidate, version, activePlatform, extractDir)
                        currentCoroutineContext().ensureActive()
                        filesystemManager.promoteStagedVersion(homeNio, candidate, version, normalizedRoot)
                        runCatching {
                            filesystemManager.writeMetadataHeaders(homeNio, candidate, version, spec.rawSdkmanHeaders)
                        }.onFailure { failure ->
                            ZephyrLogger.warn("Unable to write SDKMAN metadata headers for $candidate $version.", failure)
                        }
                    }
                } finally {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { filesystemManager.deleteDirectoryNoFollow(stagingDir) }
                            .onFailure { failure ->
                                ZephyrLogger.warn("Unable to clean SDKMAN staging directory.", failure)
                            }
                    }
                }

                val postcondition = withContext(ioDispatcher) { versionPathState(home, target) }
                when (postcondition) {
                    PathPostcondition.Satisfied -> CommandOutcome(true, "Installed $version.")
                    PathPostcondition.Unsatisfied -> CommandOutcome(false, "Install finished, but $version is not present.")
                    PathPostcondition.Indeterminate -> indeterminate("Install finished, but $version could not be verified safely.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: SdkmanApiException) {
                ZephyrLogger.warn("SDKMAN install network failure for $candidate $version (timedOut=${exception.timedOut}).")
                CommandOutcome(
                    success = false,
                    message = redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to download $candidate $version." },
                )
            } catch (exception: SdkmanArchiveException) {
                ZephyrLogger.warn("SDKMAN archive extraction failure for $candidate $version.", exception)
                CommandOutcome(
                    success = false,
                    message =
                        redactErrorOutput(
                            exception.message.orEmpty(),
                        ).ifBlank { "Archive verification or extraction failed for $version." },
                )
            } catch (exception: IOException) {
                ZephyrLogger.warn("SDKMAN filesystem failure while installing $candidate $version.", exception)
                val postcondition =
                    withContext(ioDispatcher) { versionPathState(home, versionPath(home, candidate, version)) }
                if (postcondition == PathPostcondition.Unsatisfied) {
                    CommandOutcome(
                        success = false,
                        message = redactErrorOutput(exception.message.orEmpty()).ifBlank { "Filesystem error while installing $version." },
                    )
                } else {
                    indeterminate(
                        "Install encountered an I/O error and the resulting state of $version could not be confirmed.",
                    )
                }
            } finally {
                invalidateCatalogCache()
            }
        }
    }

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        return operationMutex.withLock {
            val env = ensureEnvironment()
            when (val currentDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }) {
                is DefaultVersionLookup.Resolved -> {
                    if (currentDefault.version == version) {
                        return@withLock CommandOutcome(false, "Choose another default before uninstalling $version.")
                    }
                }

                DefaultVersionLookup.Unverifiable -> {
                    return@withLock indeterminate("The current default for $candidate could not be verified safely.")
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
                    return@withLock failedPreDispatchOutcome(
                        "Unable to verify protected versions before uninstalling $version",
                        exception,
                    )
                }
            if (ProtectedVersion(candidate, version) in protected) {
                return@withLock CommandOutcome(false, "Unpin $version before uninstalling it.")
            }
            invalidateCatalogCache()
            try {
                val target = versionPath(env.home, candidate, version)
                when (withContext(ioDispatcher) { versionPathState(env.home, target) }) {
                    PathPostcondition.Unsatisfied -> {
                        return@withLock alreadySatisfied("$version is already absent.")
                    }

                    PathPostcondition.Indeterminate -> {
                        return@withLock indeterminate("The $version installation could not be verified safely.")
                    }

                    PathPostcondition.Satisfied -> {}
                }
                val homeNio = requireHomeNio(env.home)
                withContext(ioDispatcher) {
                    sweepAbandonedArtifactsBestEffort(homeNio)
                }
                when (
                    val attempt =
                        stageUninstallIfUnprotected(
                            homeNio = homeNio,
                            candidate = candidate,
                            version = version,
                            actionGerund = "uninstalling",
                        )
                ) {
                    is StagedUninstallAttempt.Blocked -> {
                        return@withLock attempt.outcome
                    }

                    is StagedUninstallAttempt.Staged -> {
                        attempt.stagedDir?.let { stagedDir ->
                            withContext(ioDispatcher) {
                                val context = currentCoroutineContext()
                                filesystemManager.deleteDirectoryNoFollow(stagedDir, checkActive = context::ensureActive)
                            }
                        }
                    }
                }
                when (withContext(ioDispatcher) { versionPathState(env.home, target).inverted() }) {
                    PathPostcondition.Satisfied -> CommandOutcome(true, "Uninstalled $version.")
                    PathPostcondition.Unsatisfied -> CommandOutcome(false, "Uninstall finished, but $version is still installed.")
                    PathPostcondition.Indeterminate -> indeterminate("Uninstall finished, but $version removal could not be verified.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to uninstall $candidate $version.", exception)
                val postcondition =
                    withContext(ioDispatcher) { versionPathState(env.home, versionPath(env.home, candidate, version)).inverted() }
                if (postcondition == PathPostcondition.Unsatisfied) {
                    CommandOutcome(false, redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to uninstall $version." })
                } else {
                    indeterminate("Uninstall encountered an I/O error and the resulting state of $version could not be confirmed.")
                }
            } finally {
                invalidateCatalogCache()
            }
        }
    }

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome {
        invalidCommandInput(candidate, version)?.let { return it }
        return operationMutex.withLock {
            val env = ensureEnvironment()
            when (withContext(ioDispatcher) { versionPathState(env.home, versionPath(env.home, candidate, version)) }) {
                PathPostcondition.Unsatisfied -> {
                    return@withLock CommandOutcome(false, "Install $version before making it the default.")
                }

                PathPostcondition.Indeterminate -> {
                    return@withLock indeterminate("The $version installation could not be verified safely.")
                }

                PathPostcondition.Satisfied -> {}
            }
            val priorDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }
            when (priorDefault) {
                is DefaultVersionLookup.Resolved -> {
                    if (priorDefault.version == version) {
                        return@withLock alreadySatisfied("$version is already the default.")
                    }
                }

                DefaultVersionLookup.Unverifiable -> {
                    return@withLock indeterminate("The current default for $candidate could not be verified safely.")
                }

                DefaultVersionLookup.Absent,
                DefaultVersionLookup.BrokenOrEscaping,
                -> {}
            }
            try {
                val homeNio = requireHomeNio(env.home)
                withContext(ioDispatcher) {
                    sweepAbandonedArtifactsBestEffort(homeNio)
                    filesystemManager.setDefaultLink(homeNio, candidate, version)
                }
                when (withContext(ioDispatcher) { defaultPostcondition(env.home, candidate, version) }) {
                    PathPostcondition.Satisfied -> CommandOutcome(true, "Default set to $version.")
                    PathPostcondition.Unsatisfied -> CommandOutcome(false, "Default update finished, but the default is not $version.")
                    PathPostcondition.Indeterminate -> indeterminate("Default update finished, but the active link could not be verified.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: IOException) {
                ZephyrLogger.warn("Unable to set default $candidate $version.", exception)
                val (postcondition, afterDefault) =
                    withContext(ioDispatcher) {
                        defaultPostcondition(env.home, candidate, version) to defaultVersionLookup(env.home, candidate)
                    }
                if (postcondition == PathPostcondition.Unsatisfied && afterDefault == priorDefault) {
                    CommandOutcome(false, redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to set default to $version." })
                } else {
                    indeterminate(
                        "Default update encountered an I/O error and the resulting default state for $candidate could not be confirmed.",
                    )
                }
            }
        }
    }

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome {
        if (!isValidCandidate(candidate)) return invalidCandidateOutcome()
        if (versions.isEmpty()) return CommandOutcome(false, "Select at least one version to clean.")
        if (versions.any { !isValidVersion(it) }) return invalidVersionOutcome()
        return operationMutex.withLock {
            val env = ensureEnvironment()
            val default =
                when (val currentDefault = withContext(ioDispatcher) { defaultVersionLookup(env.home, candidate) }) {
                    is DefaultVersionLookup.Resolved -> {
                        currentDefault.version
                    }

                    DefaultVersionLookup.Unverifiable -> {
                        return@withLock indeterminate("The current default for $candidate could not be verified safely.")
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
                return@withLock CommandOutcome(false, "Choose another default version before cleaning this one.")
            }
            val protected =
                try {
                    protectedVersions()
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    ZephyrLogger.warn("Unable to read protected SDKMAN versions before cleaning $candidate.", exception)
                    return@withLock failedPreDispatchOutcome("Unable to verify protected versions before cleaning", exception)
                }
            if (eligible.any { ProtectedVersion(candidate, it) in protected }) {
                return@withLock CommandOutcome(false, "Unpin protected versions before cleaning them.")
            }
            val installed =
                try {
                    withContext(ioDispatcher) { installedVersionsFor(env.home, candidate).toSet() }
                } catch (exception: IllegalStateException) {
                    ZephyrLogger.warn("Unable to read installed versions for $candidate before cleanup.", exception)
                    return@withLock failedPreDispatchOutcome(
                        "Unable to verify installed versions for $candidate before cleaning",
                        exception,
                    )
                }
            val evidence =
                try {
                    versionReport(candidate, env, installed, default, validateDirectory = false)
                } catch (exception: IllegalStateException) {
                    ZephyrLogger.warn("Unable to verify local-only versions before cleanup for $candidate.", exception)
                    return@withLock CommandOutcome(false, "Unable to verify local-only versions. Try scanning again.")
                }
            if (!evidence.isTrusted) {
                ZephyrLogger.warn(
                    "Cleanup blocked because SDKMAN version evidence was incomplete for $candidate (issues=${evidence.issues.size}).",
                )
                return@withLock CommandOutcome(false, "Cleanup is blocked because live SDKMAN version evidence is incomplete.")
            }
            val localOnlyVersions =
                evidence.versions
                    .filter { it.isConfirmedLocalOnly && it.version in installed }
                    .map { it.version }
                    .toSet()
            if (eligible.any { it !in localOnlyVersions }) {
                return@withLock CommandOutcome(false, "Only versions confirmed as local-only can be cleaned.")
            }
            invalidateCatalogCache()
            val homeNio = requireHomeNio(env.home)
            val outcomes = mutableListOf<CommandOutcome>()
            try {
                withContext(ioDispatcher) {
                    sweepAbandonedArtifactsBestEffort(homeNio)
                }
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
                    outcomes +=
                        try {
                            when (
                                val attempt =
                                    stageUninstallIfUnprotected(
                                        homeNio = homeNio,
                                        candidate = candidate,
                                        version = version,
                                        actionGerund = "cleaning",
                                    )
                            ) {
                                is StagedUninstallAttempt.Blocked -> {
                                    attempt.outcome
                                }

                                is StagedUninstallAttempt.Staged -> {
                                    attempt.stagedDir?.let { stagedDir ->
                                        withContext(ioDispatcher) {
                                            val context = currentCoroutineContext()
                                            filesystemManager.deleteDirectoryNoFollow(stagedDir, checkActive = context::ensureActive)
                                        }
                                    }
                                    when (withContext(ioDispatcher) { versionPathState(env.home, target).inverted() }) {
                                        PathPostcondition.Satisfied -> CommandOutcome(true, "Cleaned $version.")
                                        PathPostcondition.Unsatisfied -> CommandOutcome(false, "$version is still installed after cleanup.")
                                        PathPostcondition.Indeterminate -> indeterminate("Could not verify whether $version was removed.")
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (exception: IOException) {
                            ZephyrLogger.warn("Cleanup failed for $candidate $version.", exception)
                            val postcondition = withContext(ioDispatcher) { versionPathState(env.home, target).inverted() }
                            if (postcondition == PathPostcondition.Unsatisfied) {
                                CommandOutcome(
                                    false,
                                    redactErrorOutput(exception.message.orEmpty()).ifBlank { "Unable to clean $version." },
                                )
                            } else {
                                indeterminate(
                                    "Cleanup encountered an I/O error and the resulting state of $version could not be confirmed.",
                                )
                            }
                        }
                }
            } finally {
                invalidateCatalogCache()
            }
            if (eligible.size == 1) {
                return@withLock outcomes.single()
            }
            val unsuccessful = outcomes.filterNot { it.success }
            when {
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
                        status = if (hasIndeterminate) CommandOutcomeStatus.Indeterminate else CommandOutcomeStatus.Failed,
                    )
                }

                outcomes.all { it.status == CommandOutcomeStatus.AlreadySatisfied } -> {
                    alreadySatisfied("Selected local-only versions are already absent.")
                }

                else -> {
                    CommandOutcome(true, "Cleaned ${eligible.size} local-only version(s).")
                }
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
        knownLocalVersions: Set<String>? = null,
        knownDefault: String? = null,
        validateDirectory: Boolean = true,
    ): VersionParseReport {
        validateCandidate(candidate)
        val resolvedEnv = env ?: ensureEnvironment()
        val (localVersions, defaultVersion) =
            if (knownLocalVersions != null) {
                knownLocalVersions to knownDefault
            } else {
                withContext(ioDispatcher) {
                    if (validateDirectory) {
                        requireSafeCandidateDirectory(resolvedEnv.home, candidate)
                    }
                    installedVersionsFor(resolvedEnv.home, candidate).toSet() to defaultVersionFor(resolvedEnv.home, candidate)
                }
            }
        val config = loadConfig(resolvedEnv.home)
        val homeNio = requireHomeNio(resolvedEnv.home)
        val platform = resolvePlatform(homeNio, config)
        val remoteVersions =
            try {
                apiClient.fetchAllVersions(candidate, platform, config, CATALOG_READ_TIMEOUT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: SdkmanApiException) {
                val detail = redactErrorOutput(exception.message.orEmpty()).ifBlank { "network error" }
                val message = "Unable to list versions for $candidate ($detail)."
                ZephyrLogger.warn(message)
                throw IllegalStateException(message, exception)
            }
        return SdkmanApiResponseParser.buildStructuredVersionReport(
            remoteVersions = remoteVersions,
            localInstalledVersions = localVersions,
            defaultVersion = defaultVersion,
            remoteComplete = remoteVersions.isNotEmpty(),
        )
    }

    private suspend fun loadConfig(home: Path): SdkmanConfig =
        withContext(ioDispatcher) {
            val nio = parseNioPathOrNull(home.toString()) ?: return@withContext SdkmanConfig.Default
            configStore.load(nio)
        }

    private suspend fun resolvePlatform(
        homeNio: NioPath,
        config: SdkmanConfig,
    ): SdkmanPlatform = withContext(ioDispatcher) { platformResolver(homeNio, config) }

    private fun requireHomeNio(home: Path): NioPath =
        parseNioPathOrNull(home.toString())
            ?: throw IOException("Invalid SDKMAN home path.")

    private suspend fun stageUninstallIfUnprotected(
        homeNio: NioPath,
        candidate: String,
        version: String,
        actionGerund: String,
    ): StagedUninstallAttempt =
        protectedVersionsMutex.withLock {
            val currentProtected =
                try {
                    withContext(ioDispatcher) { protectedVersionStore.load() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    ZephyrLogger.warn(
                        "Unable to re-verify protected SDKMAN versions before $actionGerund $candidate $version.",
                        exception,
                    )
                    return@withLock StagedUninstallAttempt.Blocked(
                        failedPreDispatchOutcome(
                            "Unable to verify protected versions before $actionGerund $version",
                            exception,
                        ),
                    )
                }
            if (ProtectedVersion(candidate, version) in currentProtected) {
                return@withLock StagedUninstallAttempt.Blocked(
                    CommandOutcome(false, "Unpin $version before $actionGerund it."),
                )
            }
            val stagedDir =
                withContext(ioDispatcher) {
                    filesystemManager.stageUninstallVersion(
                        sdkmanHome = homeNio,
                        candidate = candidate,
                        version = version,
                        removeCurrentIfPointingToVersion = false,
                    )
                }
            StagedUninstallAttempt.Staged(stagedDir)
        }

    private fun sweepAbandonedArtifactsBestEffort(homeNio: NioPath) {
        try {
            filesystemManager.recoverAbandonedArtifacts(homeNio)
        } catch (exception: IOException) {
            ZephyrLogger.warn("Unable to sweep abandoned SDKMAN operation artifacts.", exception)
        }
    }

    private fun versionPath(
        sdkmanHome: Path,
        candidate: String,
        version: String,
    ): Path = sdkmanHome / "candidates" / candidate / version

    private fun inspectHomeDirectoryReason(home: Path): String? {
        val homeMetadata = fileSystem.metadataOrNull(home)
        return when {
            homeMetadata == null -> {
                "Missing SDKMAN home directory at $home."
            }

            homeMetadata.symlinkTarget != null -> {
                "Unsafe SDKMAN home directory at $home."
            }

            !homeMetadata.isDirectory -> {
                "SDKMAN home at $home is not a directory."
            }

            else -> {
                val canonicalHome =
                    try {
                        fileSystem.canonicalize(home)
                    } catch (exception: IOException) {
                        return if (exception.isMissingFileError()) {
                            "Missing SDKMAN home directory at $home."
                        } else {
                            throw exception
                        }
                    }
                if (canonicalHome != home) {
                    "Unsafe SDKMAN home directory at $home."
                } else {
                    null
                }
            }
        }
    }

    private fun preflightRefreshHome(home: Path): CommandOutcome? {
        when (val root = inspector(home).safeRoot()) {
            FilesystemInspection.Safe,
            FilesystemInspection.Missing,
            -> {}

            FilesystemInspection.UnsafeSymlink,
            FilesystemInspection.NotDirectory,
            -> {
                return indeterminate("The SDKMAN home directory could not be verified safely.")
            }

            is FilesystemInspection.IoError -> {
                ZephyrLogger.warn("Unable to inspect SDKMAN home directory before refreshing candidate metadata.", root.cause)
                return indeterminate("The SDKMAN home directory could not be verified safely.")
            }
        }
        val homeMeta =
            try {
                fileSystem.metadataOrNull(home)
            } catch (exception: IOException) {
                if (exception.isMissingFileError()) {
                    null
                } else {
                    ZephyrLogger.warn("Unable to inspect SDKMAN home directory before refreshing candidate metadata.", exception)
                    return indeterminate("The SDKMAN home directory could not be verified safely.")
                }
            } ?: return null
        if (homeMeta.symlinkTarget != null || !homeMeta.isDirectory) {
            return indeterminate("The SDKMAN home directory could not be verified safely.")
        }
        val varPath = home / "var"
        val varMeta =
            try {
                fileSystem.metadataOrNull(varPath)
            } catch (exception: IOException) {
                if (exception.isMissingFileError()) {
                    null
                } else {
                    ZephyrLogger.warn("Unable to inspect SDKMAN var directory before refreshing candidate metadata.", exception)
                    return indeterminate("The SDKMAN var directory could not be verified safely.")
                }
            } ?: return null
        if (varMeta.symlinkTarget != null || !varMeta.isDirectory) {
            return indeterminate("The SDKMAN var directory could not be verified safely.")
        }
        val metadataMeta =
            try {
                fileSystem.metadataOrNull(varPath / "metadata")
            } catch (exception: IOException) {
                if (exception.isMissingFileError()) {
                    null
                } else {
                    ZephyrLogger.warn(
                        "Unable to inspect SDKMAN var/metadata directory before refreshing candidate metadata.",
                        exception,
                    )
                    return indeterminate("The SDKMAN var/metadata directory could not be verified safely.")
                }
            }
        if (metadataMeta != null && (metadataMeta.symlinkTarget != null || !metadataMeta.isDirectory)) {
            return indeterminate("The SDKMAN var/metadata directory could not be verified safely.")
        }
        val candidatesCacheMeta =
            try {
                fileSystem.metadataOrNull(varPath / "candidates")
            } catch (exception: IOException) {
                if (exception.isMissingFileError()) {
                    null
                } else {
                    ZephyrLogger.warn(
                        "Unable to inspect SDKMAN var/candidates file before refreshing candidate metadata.",
                        exception,
                    )
                    return indeterminate("The SDKMAN var/candidates file could not be verified safely.")
                }
            }
        if (candidatesCacheMeta != null && (candidatesCacheMeta.symlinkTarget != null || !candidatesCacheMeta.isRegularFile)) {
            return indeterminate("The SDKMAN var/candidates file could not be verified safely.")
        }
        return null
    }

    private fun inspector(sdkmanHome: Path): SdkmanFilesystemInspector = SdkmanFilesystemInspector(fileSystem, sdkmanHome)

    private fun versionPathState(
        sdkmanHome: Path,
        path: Path,
    ): PathPostcondition = inspector(sdkmanHome).versionState(path)

    private fun requireSafeCandidateDirectory(
        sdkmanHome: Path,
        candidate: String,
    ) {
        when (val inspection = inspector(sdkmanHome).safeCandidate(candidate)) {
            FilesystemInspection.Safe,
            FilesystemInspection.Missing,
            -> {}

            FilesystemInspection.UnsafeSymlink -> {
                throw IllegalStateException("Unsafe SDKMAN candidate directory for $candidate.")
            }

            FilesystemInspection.NotDirectory -> {
                throw IllegalStateException("SDKMAN candidate entry for $candidate is not a directory.")
            }

            is FilesystemInspection.IoError -> {
                ZephyrLogger.warn("Unable to inspect SDKMAN candidate directory for $candidate.", inspection.cause)
                throw IllegalStateException("Unable to inspect SDKMAN candidate directory for $candidate.", inspection.cause)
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
        return try {
            ResolvedSdkmanEnvironment(
                configuredHome = configuredHome,
                home = fileSystem.canonicalize(configuredHome),
                isCanonical = true,
            )
        } catch (_: IOException) {
            ResolvedSdkmanEnvironment(
                configuredHome = configuredHome,
                home = configuredHome,
                isCanonical = false,
            )
        }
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
        environment.get()?.takeIf { it.isCanonical }?.let { return it }
        return synchronized(environmentLock) {
            val cached = environment.get()
            if (cached != null && cached.isCanonical) {
                return@synchronized cached
            }
            val resolved = locateHome()
            environment.set(resolved)
            if (cached != null && cached.home != resolved.home) {
                invalidateCatalogCache()
            }
            resolved
        }
    }

    private suspend fun ensureEnvironment(): ResolvedSdkmanEnvironment =
        environment.get()?.takeIf { it.isCanonical } ?: withContext(ioDispatcher) { resolvedEnvironment() }

    private fun redactErrorOutput(text: String): String {
        val env = environment.get()
        val paths =
            defaultSensitivePaths(
                extraPaths = listOfNotNull(env?.home?.toString(), env?.configuredHome?.toString()),
            )
        return SensitiveTextRedactor(paths).redact(text)
    }

    private fun failedPreDispatchOutcome(
        prefix: String,
        exception: Exception,
    ): CommandOutcome {
        val detail =
            exception.message
                ?.let(::redactErrorOutput)
                ?.trim()
                .orEmpty()
        val message = if (detail.isBlank()) "$prefix." else "$prefix: $detail"
        return CommandOutcome(false, message)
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

    private fun alreadySatisfied(message: String): CommandOutcome = CommandOutcome(true, message, CommandOutcomeStatus.AlreadySatisfied)

    private fun indeterminate(message: String): CommandOutcome = CommandOutcome(false, message, CommandOutcomeStatus.Indeterminate)

    private sealed interface StagedUninstallAttempt {
        data class Staged(
            val stagedDir: NioPath?,
        ) : StagedUninstallAttempt

        data class Blocked(
            val outcome: CommandOutcome,
        ) : StagedUninstallAttempt
    }

    private data class ResolvedSdkmanEnvironment(
        val configuredHome: Path,
        val home: Path,
        val isCanonical: Boolean,
    )

    private data class CatalogCacheEntry(
        val home: Path,
        val generation: Long,
        val items: List<CandidateCatalogItem>,
    )

    private companion object {
        val SDKMAN_READ_TIMEOUT = 8.seconds
        val CATALOG_READ_TIMEOUT = 20.seconds
        val METADATA_REFRESH_TIMEOUT = 30.seconds
        val INSTALL_TIMEOUT = 10.minutes
    }
}

private fun PathPostcondition.inverted(): PathPostcondition =
    when (this) {
        PathPostcondition.Satisfied -> PathPostcondition.Unsatisfied
        PathPostcondition.Unsatisfied -> PathPostcondition.Satisfied
        PathPostcondition.Indeterminate -> PathPostcondition.Indeterminate
    }

private fun parseNioPathOrNull(raw: String): NioPath? =
    try {
        NioPath.of(raw)
    } catch (_: InvalidPathException) {
        null
    }

internal fun resolveDefaultSdkmanHome(
    sdkmanDir: String? = System.getenv("SDKMAN_DIR"),
    userHome: String? = System.getProperty("user.home"),
): Path {
    val configured =
        sdkmanDir
            ?.takeIf(String::isNotBlank)
            ?.let(::parseNioPathOrNull)
            ?.takeIf(NioPath::isAbsolute)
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
