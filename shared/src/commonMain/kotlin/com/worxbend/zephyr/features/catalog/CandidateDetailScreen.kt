package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.JavaVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.containsTarget
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.toJavaVersion
import com.worxbend.zephyr.features.catalog.CatalogActions
import com.worxbend.zephyr.features.maintenance.trustedCleanupVersions
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CandidateDetailScreen(
    state: ZephyrUiState.Ready,
    candidateName: String,
    jdk: Boolean,
    actions: CatalogActions,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
) {
    val candidate =
        state.selectedCandidate?.takeIf { it.name == candidateName } ?: state.candidates.firstOrNull { it.name == candidateName }
    val cleanupVersions =
        remember(state.localOnlyScanProgress, state.protectedVersions, candidate) {
            candidate?.let { trustedCleanupVersions(state, it).toSet() }.orEmpty()
        }
    val terminalLaunchController = rememberVersionTerminalLaunchController()
    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
        PageTitle(
            candidate?.displayName ?: displayNameFor(candidateName),
            "Inspect versions and manage the SDKMAN candidate \"$candidateName\".",
        )
        ZephyrPanel(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(LocalZephyrMetrics.current.panelPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                candidate?.description?.let { LinkText(it) }
                candidate?.websiteUrl?.let { LinkText(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Badge("SDKMAN key: $candidateName")
                    CopyTextButton(candidateName, "Copy key")
                    candidate?.defaultVersion?.let { Badge("Default: $it", BadgeTone.Primary) }
                    candidate?.installedVersions?.count { it.isInstalled }?.let { Badge("$it installed", BadgeTone.Success) }
                    candidate?.let {
                        Badge(
                            it.remoteEvidence.label,
                            if (it.remoteEvidence == RemoteEvidenceState.LiveComplete) {
                                BadgeTone.Success
                            } else {
                                BadgeTone.Warning
                            },
                        )
                    }
                    if (candidate?.hasLocalOnlyVersions == true) {
                        Badge("${candidate.localOnlyVersionCount} local-only", BadgeTone.Warning)
                    }
                }
            }
        }
        val isLoadingCandidate =
            state.detailLoadingCandidate == candidateName && state.selectedCandidate?.name != candidateName
        when {
            isLoadingCandidate -> {
                ZephyrProgressIndicator()
            }

            candidate == null -> {
                EmptyState(
                    title = "Versions unavailable",
                    text = "Refresh SDKMAN metadata to load versions for \"$candidateName\".",
                    action = "Refresh metadata",
                    onAction = { actions.review(SdkmanTransaction.RefreshMetadata) },
                )
            }

            jdk -> {
                JdkDetailVersions(
                    candidate = candidate,
                    protectedVersions = state.protectedVersions,
                    sdkmanHome = state.sdkmanStatus.home,
                    actions = actions,
                    onClean = onClean,
                    onUninstall = onUninstall,
                    cleanupVersions = cleanupVersions,
                    terminalLaunchController = terminalLaunchController,
                )
            }

            else -> {
                VersionList(
                    candidate = candidate,
                    protectedVersions = state.protectedVersions,
                    sdkmanHome = state.sdkmanStatus.home,
                    actions = actions,
                    onClean = onClean,
                    onUninstall = onUninstall,
                    cleanupVersions = cleanupVersions,
                    terminalLaunchController = terminalLaunchController,
                )
            }
        }
    }
}

@Composable
private fun JdkDetailVersions(
    candidate: Candidate,
    protectedVersions: Set<ProtectedVersion>,
    sdkmanHome: String?,
    actions: CatalogActions,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
    cleanupVersions: Set<String>,
    terminalLaunchController: VersionTerminalLaunchController,
) {
    // Keyed so that navigating directly to another candidate starts from a clean search and grouping.
    var grouping by remember(candidate.name) { mutableStateOf(JavaVersionGrouping.FeatureVersion) }
    var query by remember(candidate.name) { mutableStateOf("") }
    val listState = remember(candidate.name) { LazyListState() }
    val allJavaVersions =
        remember(candidate.installedVersions) {
            candidate.installedVersions.map { it.toJavaVersion() }
        }
    val groups =
        remember(allJavaVersions, query, grouping) {
            allJavaVersions.filterByQuery(query).groupBy(grouping)
        }
    val updateTargets = remember(candidate.installedVersions) { candidate.installedVersions.updateTargets() }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (candidate.installedVersions.size > 3) {
            SearchField(query, { query = it }, "Search versions", Modifier.width(280.dp))
        }
        ZephyrSegmentedControl(
            options = JDK_DETAIL_GROUPING_OPTIONS,
            selected = grouping,
            label = JavaVersionGrouping::label,
            onSelected = { grouping = it },
        )
    }
    if (groups.isEmpty()) {
        VersionsEmptyState(
            query = query,
            matchLabel = "JDK versions",
            refreshLabel = "JDK versions",
            onClearSearch = { query = "" },
            actions = actions,
        )
        return
    }
    ZephyrLazyScrollPane(modifier = Modifier.fillMaxSize(), spacing = 10.dp, state = listState) {
        groups.forEach { (title, group) ->
            if (title.isNotBlank()) {
                item(key = "header:$title") { ZephyrSectionHeading(title) }
            }
            items(group, key = { java -> "${candidate.name}:${java.identifier}" }) { java ->
                VersionRow(
                    candidateName = candidate.name,
                    version = java.toCandidateVersion(),
                    updateTargets = updateTargets,
                    actions = actions,
                    sdkmanHome = sdkmanHome,
                    isProtected = protectedVersions.containsTarget(candidate.name, java.identifier),
                    cleanupEligible = java.identifier in cleanupVersions,
                    onClean = onClean,
                    onUninstall = onUninstall,
                    terminalLaunching = terminalLaunchController.isLaunching(candidate.name, java.identifier),
                    terminalResult = terminalLaunchController.resultFor(candidate.name, java.identifier),
                    onOpenTerminal = { terminalLaunchController.launch(sdkmanHome, candidate.name, java.identifier) },
                )
            }
        }
    }
}

@Composable
private fun VersionList(
    candidate: Candidate,
    protectedVersions: Set<ProtectedVersion>,
    sdkmanHome: String?,
    actions: CatalogActions,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
    cleanupVersions: Set<String>,
    terminalLaunchController: VersionTerminalLaunchController,
) {
    var query by remember(candidate.name) { mutableStateOf("") }
    val listState = remember(candidate.name) { LazyListState() }
    val versions =
        remember(candidate.installedVersions, query) {
            candidate.installedVersions.filter { version ->
                query.isBlank() ||
                    version.version.contains(query, ignoreCase = true) ||
                    statusText(version).contains(query, ignoreCase = true)
            }
        }
    val updateTargets = remember(candidate.installedVersions) { candidate.installedVersions.updateTargets() }
    if (candidate.installedVersions.size > 3) {
        SearchField(query, { query = it }, "Search versions", Modifier.width(280.dp))
    }
    if (versions.isEmpty()) {
        VersionsEmptyState(
            query = query,
            matchLabel = "versions",
            refreshLabel = "candidate versions",
            onClearSearch = { query = "" },
            actions = actions,
        )
        return
    }
    ZephyrLazyScrollPane(modifier = Modifier.fillMaxSize(), spacing = 10.dp, state = listState) {
        // Candidate-scoped keys: rows of another candidate with the same version never inherit row state.
        items(versions, key = { version -> "${candidate.name}:${version.version}" }) { version ->
            VersionRow(
                candidateName = candidate.name,
                version = version,
                updateTargets = updateTargets,
                actions = actions,
                sdkmanHome = sdkmanHome,
                isProtected = protectedVersions.containsTarget(candidate.name, version.version),
                onClean = onClean,
                onUninstall = onUninstall,
                cleanupEligible = version.version in cleanupVersions,
                terminalLaunching = terminalLaunchController.isLaunching(candidate.name, version.version),
                terminalResult = terminalLaunchController.resultFor(candidate.name, version.version),
                onOpenTerminal = { terminalLaunchController.launch(sdkmanHome, candidate.name, version.version) },
            )
        }
    }
}

@Composable
private fun VersionsEmptyState(
    query: String,
    matchLabel: String,
    refreshLabel: String,
    onClearSearch: () -> Unit,
    actions: CatalogActions,
) {
    if (query.isNotBlank()) {
        EmptyState(
            title = "No matching versions",
            text = "No $matchLabel match \"$query\".",
            action = "Clear search",
            onAction = onClearSearch,
        )
    } else {
        EmptyState(
            title = "No versions available",
            text = "Refresh SDKMAN metadata to load $refreshLabel.",
            action = "Refresh metadata",
            onAction = { actions.review(SdkmanTransaction.RefreshMetadata) },
        )
    }
}

@Composable
internal fun VersionRow(
    candidateName: String,
    version: CandidateVersion,
    updateTargets: List<CandidateVersion>,
    actions: CatalogActions,
    sdkmanHome: String?,
    isProtected: Boolean,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
    cleanupEligible: Boolean,
    terminalLaunching: Boolean = false,
    terminalResult: TerminalLaunchResult? = null,
    onOpenTerminal: (() -> Unit)? = null,
) {
    var updateMenuOpen by remember { mutableStateOf(false) }
    val clipboard = LocalAppServices.current.clipboardService
    val fallbackController = if (onOpenTerminal == null) rememberVersionTerminalLaunchController() else null
    val effectiveLaunching =
        terminalLaunching || fallbackController?.isLaunching(candidateName, version.version) == true
    val effectiveResult =
        terminalResult ?: fallbackController?.resultFor(candidateName, version.version)
    val openTerminal: () -> Unit =
        remember(onOpenTerminal, fallbackController, sdkmanHome, candidateName, version.version) {
            onOpenTerminal
                ?: fallbackController?.let { controller ->
                    { controller.launch(sdkmanHome, candidateName, version.version) }
                }
                ?: {}
        }
    val policy =
        remember(version, updateTargets, sdkmanHome, isProtected, cleanupEligible) {
            versionActionPolicy(version, updateTargets, sdkmanHome, isProtected, cleanupEligible)
        }
    val contextActions =
        remember(
            candidateName,
            version.version,
            policy,
            effectiveLaunching,
            isProtected,
            clipboard,
            actions,
            onClean,
            onUninstall,
            openTerminal,
        ) {
            buildList {
                add(ContextAction("Copy version") { clipboard.copy(version.version) })
                if (policy.canInstall) {
                    add(
                        ContextAction("Install") {
                            actions.review(SdkmanTransaction.Install(candidateName, version.version))
                        },
                    )
                }
                if (policy.canMakeDefault) {
                    add(
                        ContextAction("Make default") {
                            actions.review(SdkmanTransaction.SetDefault(candidateName, version.version))
                        },
                    )
                }
                if (policy.canUninstall) {
                    add(ContextAction("Uninstall") { onUninstall(candidateName, version.version) })
                }
                if (policy.canOpenTerminal) {
                    add(
                        ContextAction(
                            label = "Open activated terminal",
                            enabled = policy.terminalEnabled && !effectiveLaunching,
                            onClick = openTerminal,
                        ),
                    )
                }
                if (policy.canToggleProtection) {
                    add(
                        ContextAction(policy.protectLabel) {
                            actions.protect(candidateName, version.version, !isProtected)
                        },
                    )
                }
                policy.availableUpdates.forEach { target ->
                    add(
                        ContextAction("Install update ${target.version}") {
                            actions.review(SdkmanTransaction.Install(candidateName, target.version))
                        },
                    )
                }
                if (policy.canClean) {
                    add(ContextAction("Clean") { onClean(candidateName, listOf(version.version)) })
                }
            }
        }
    ContextActionArea(
        actions = contextActions,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ZephyrPanel(Modifier.fillMaxWidth()) {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
                content = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(version.version, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (version.isDefault) Badge("Default", BadgeTone.Primary)
                            if (version.isInstalled) Badge("Installed", BadgeTone.Neutral)
                            when {
                                version.isRemoteAvailable -> Badge("Available", BadgeTone.Success)
                                version.isConfirmedLocalOnly -> Badge("Local only", BadgeTone.Warning)
                                else -> Badge("Availability unknown", BadgeTone.Neutral)
                            }
                            if (isProtected) Badge("Protected", BadgeTone.Primary)
                        }
                        effectiveResult?.let { result ->
                            InlineFeedbackText(
                                message = result.message,
                                isError = !result.launched,
                            )
                        }
                    }
                },
            ) {
                CopyTextButton(version.version, "Copy version")
                if (policy.canOpenTerminal) {
                    TerminalLaunchButton(
                        launching = effectiveLaunching,
                        enabled = policy.terminalEnabled && !effectiveLaunching,
                        onClick = openTerminal,
                    )
                }
                if (policy.canInstall) {
                    FilledTonalButton(
                        onClick = { actions.review(SdkmanTransaction.Install(candidateName, version.version)) },
                        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
                    ) {
                        Text("Install")
                    }
                }
                if (policy.canMakeDefault) {
                    FilledTonalButton(
                        onClick = { actions.review(SdkmanTransaction.SetDefault(candidateName, version.version)) },
                        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
                    ) {
                        Text("Make default")
                    }
                }
                if (policy.canToggleProtection) {
                    TextButton(
                        onClick = { actions.protect(candidateName, version.version, !isProtected) },
                        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
                    ) {
                        Text(policy.protectLabel)
                    }
                }
                if (policy.availableUpdates.isNotEmpty()) {
                    Box {
                        OutlinedButton(onClick = {
                            updateMenuOpen = true
                        }, modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight)) { Text("Update") }
                        DropdownMenu(expanded = updateMenuOpen, onDismissRequest = { updateMenuOpen = false }) {
                            policy.availableUpdates.forEach { target ->
                                DropdownMenuItem(
                                    text = { Text(target.version) },
                                    onClick = {
                                        updateMenuOpen = false
                                        actions.review(SdkmanTransaction.Install(candidateName, target.version))
                                    },
                                )
                            }
                        }
                    }
                }
                if (policy.canUninstall) {
                    OutlinedButton(onClick = {
                        onUninstall(candidateName, version.version)
                    }, modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight)) {
                        Text("Uninstall")
                    }
                }
                if (policy.canClean) {
                    ZephyrDestructiveButton(
                        label = "Clean",
                        onClick = { onClean(candidateName, listOf(version.version)) },
                        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
                    )
                }
            }
        }
    }
}

private data class VersionActionPolicy(
    val canInstall: Boolean,
    val canMakeDefault: Boolean,
    val canOpenTerminal: Boolean,
    val terminalEnabled: Boolean,
    val canToggleProtection: Boolean,
    val protectLabel: String,
    val availableUpdates: List<CandidateVersion>,
    val canUninstall: Boolean,
    val canClean: Boolean,
)

private fun versionActionPolicy(
    version: CandidateVersion,
    updateTargets: List<CandidateVersion>,
    sdkmanHome: String?,
    isProtected: Boolean,
    cleanupEligible: Boolean,
): VersionActionPolicy =
    VersionActionPolicy(
        canInstall = !version.isInstalled && version.isRemoteAvailable,
        canMakeDefault = version.isInstalled && !version.isDefault,
        canOpenTerminal = version.isInstalled,
        terminalEnabled = !sdkmanHome.isNullOrBlank(),
        canToggleProtection = version.isInstalled,
        protectLabel = if (isProtected) "Unpin" else "Protect",
        availableUpdates = if (version.isInstalled && version.isConfirmedLocalOnly) updateTargets else emptyList(),
        canUninstall = version.isInstalled && !version.isDefault && !version.isConfirmedLocalOnly && !isProtected,
        canClean = cleanupEligible,
    )

internal fun JavaVersion.toCandidateVersion(): CandidateVersion =
    CandidateVersion(
        version = identifier,
        isInstalled = isInstalled,
        isDefault = isDefault,
        remoteAvailability = remoteAvailability,
    )

internal suspend fun TerminalLauncher.launchSafely(
    sdkmanHome: String,
    candidate: String,
    version: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): TerminalLaunchResult =
    try {
        withContext(dispatcher) {
            launchAsync(sdkmanHome, candidate, version)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ZephyrLogger.warn("Unable to launch activated terminal for $candidate $version.", failure)
        TerminalLaunchResult(
            launched = false,
            message = failure.message?.takeIf(String::isNotBlank) ?: "Unable to launch activated terminal.",
        )
    }

/** Snapshot-state backed, so Compose observes every launch and result change. */
@Stable
internal class VersionTerminalLaunchController(
    private val terminalLauncher: TerminalLauncher,
    private val coroutineScope: CoroutineScope,
) {
    private var launchingKeys by mutableStateOf(emptySet<TerminalLaunchKey>())
    private var results by mutableStateOf<Map<TerminalLaunchKey, TerminalLaunchResult>>(emptyMap())

    var lastResult by mutableStateOf<TerminalLaunchResult?>(null)
        private set

    fun isLaunching(
        candidateName: String,
        version: String,
    ): Boolean = TerminalLaunchKey(candidateName, version) in launchingKeys

    fun resultFor(
        candidateName: String,
        version: String,
    ): TerminalLaunchResult? = results[TerminalLaunchKey(candidateName, version)]

    fun launch(
        sdkmanHome: String?,
        candidateName: String,
        version: String,
    ) {
        val key = TerminalLaunchKey(candidateName, version)
        if (key in launchingKeys || !coroutineScope.isActive) return
        if (sdkmanHome.isNullOrBlank()) {
            recordResult(key, TerminalLaunchResult(launched = false, message = "SDKMAN home is unavailable."))
            return
        }
        launchingKeys = launchingKeys + key
        val job =
            try {
                coroutineScope.launch {
                    try {
                        val result = terminalLauncher.launchSafely(sdkmanHome, candidateName, version)
                        currentCoroutineContext().ensureActive()
                        recordResult(key, result)
                    } finally {
                        launchingKeys = launchingKeys - key
                    }
                }
            } catch (failure: Throwable) {
                launchingKeys = launchingKeys - key
                throw failure
            }
        if (job.isCancelled) {
            launchingKeys = launchingKeys - key
        }
    }

    private fun recordResult(
        key: TerminalLaunchKey,
        result: TerminalLaunchResult,
    ) {
        results = results + (key to result)
        lastResult = result
    }
}

private val JDK_DETAIL_GROUPING_OPTIONS =
    listOf(JavaVersionGrouping.FeatureVersion, JavaVersionGrouping.Provider)

private data class TerminalLaunchKey(
    val candidateName: String,
    val version: String,
)

@Composable
internal fun rememberVersionTerminalLaunchController(): VersionTerminalLaunchController {
    val terminalLauncher = LocalAppServices.current.terminalLauncher
    val coroutineScope = rememberCoroutineScope()
    return remember(terminalLauncher, coroutineScope) {
        VersionTerminalLaunchController(terminalLauncher, coroutineScope)
    }
}

@Composable
internal fun TerminalLaunchButton(
    launching: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
    ) {
        if (launching) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ZephyrProgressIndicator(compact = true)
                Text("Terminal")
            }
        } else {
            Text("Terminal")
        }
    }
}
