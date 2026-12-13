package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.containsTarget
import com.worxbend.zephyr.domain.toJavaVersion
import com.worxbend.zephyr.features.maintenance.trustedCleanupVersions
import com.worxbend.zephyr.features.maintenance.trustedCleanupVersionsByCandidate
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CollectionViewMode
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.launch

@Composable
internal fun InstalledJdkScreen(
    state: ZephyrUiState.Ready,
    onNavigate: (ZephyrRoute) -> Unit,
    onProtectionChange: (String, String, Boolean) -> Unit,
    onClean: (String, List<String>) -> Unit,
) {
    val jdk = remember(state.candidates) { state.candidates.firstOrNull { it.name == "java" } }
    var query by remember { mutableStateOf("") }
    var grouping by remember { mutableStateOf(JavaVersionGrouping.None) }
    var terminalResult by remember { mutableStateOf<TerminalLaunchResult?>(null) }
    var launchingVersions by remember { mutableStateOf(emptySet<String>()) }
    val coroutineScope = rememberCoroutineScope()
    val terminalLauncher = LocalAppServices.current.terminalLauncher
    val installed =
        remember(jdk?.installedVersions) {
            jdk
                ?.installedVersions
                .orEmpty()
                .asSequence()
                .filter { it.isInstalled }
                .map { it.toJavaVersion() }
                .toList()
        }
    val filtered = remember(installed, query) { installed.filterByQuery(query) }
    val groups = remember(filtered, grouping) { filtered.groupBy(grouping) }
    val cleanupVersions =
        remember(state.localOnlyScanProgress, state.protectedVersions, jdk) {
            jdk?.let { trustedCleanupVersions(state, it).toSet() }.orEmpty()
        }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
        PageTitle("Installed JDK", "${installed.size} local Java version(s) managed by SDKMAN.")
        terminalResult?.let { result ->
            Text(
                result.message,
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (result.launched) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchField(query, { query = it }, "Search JDKs", Modifier.width(280.dp))
            ZephyrSegmentedControl(
                options = JavaVersionGrouping.entries,
                selected = grouping,
                label = JavaVersionGrouping::label,
                onSelected = { grouping = it },
            )
            Text(
                "${filtered.size} shown",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (installed.isEmpty()) {
            EmptyState("No JDK Installed", "Open Browse JDKs to install a Java version.", "Browse JDKs") {
                onNavigate(ZephyrRoute.BrowseJdks)
            }
            return@Column
        }
        if (filtered.isEmpty()) {
            EmptyState("No matching JDKs", "No installed Java versions match \"$query\".", "Clear search") { query = "" }
            return@Column
        }
        ZephyrLazyScrollPane(modifier = Modifier.fillMaxSize(), spacing = 10.dp) {
            groups.forEach { (title, groupVersions) ->
                if (title.isNotBlank()) item(key = "header:$title") { ZephyrSectionHeading(title) }
                items(groupVersions, key = { it.identifier }) { version ->
                    val protected = state.protectedVersions.containsTarget("java", version.identifier)
                    val versionIdentifier = version.identifier
                    JdkVersionCard(
                        version = version,
                        default = jdk?.defaultVersion,
                        isProtected = protected,
                        onToggleProtected = { onProtectionChange("java", versionIdentifier, !protected) },
                        onClean = { onClean("java", listOf(versionIdentifier)) },
                        cleanupEligible = versionIdentifier in cleanupVersions,
                        onOpenTerminal =
                            state.sdkmanStatus.home?.takeIf(String::isNotBlank)?.let { sdkmanHome ->
                                {
                                    if (versionIdentifier !in launchingVersions) {
                                        launchingVersions = launchingVersions + versionIdentifier
                                        coroutineScope.launch {
                                            try {
                                                terminalResult =
                                                    terminalLauncher.launchSafely(
                                                        sdkmanHome = sdkmanHome,
                                                        candidate = "java",
                                                        version = versionIdentifier,
                                                    )
                                            } finally {
                                                launchingVersions = launchingVersions - versionIdentifier
                                            }
                                        }
                                    }
                                }
                            },
                    )
                }
            }
        }
    }
}

@Composable
internal fun InstalledSdksScreen(
    state: ZephyrUiState.Ready,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    onNavigate: (ZephyrRoute) -> Unit,
    onClean: (String, List<String>) -> Unit,
) {
    val sdks = remember(state.candidates) { state.candidates.filter { it.kind == CandidateKind.Sdk } }
    var query by remember { mutableStateOf("") }
    val filtered =
        remember(sdks, query) {
            sdks.filter { candidate ->
                query.isBlank() ||
                    candidate.displayName.contains(query, ignoreCase = true) ||
                    candidate.name.contains(query, ignoreCase = true) ||
                    candidate.defaultVersion.orEmpty().contains(query, ignoreCase = true)
            }
        }
    val cleanupVersionsByCandidate =
        remember(state.localOnlyScanProgress, state.protectedVersions, filtered) {
            trustedCleanupVersionsByCandidate(state, filtered)
        }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
        PageTitle("Installed SDKs", "${sdks.size} package(s) currently present in your SDKMAN candidates directory.")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchField(query, { query = it }, "Search installed SDKs", Modifier.width(300.dp))
            ZephyrSegmentedControl(
                options = CollectionViewMode.entries,
                selected = settings.installedViewMode,
                label = CollectionViewMode::label,
                onSelected = { mode ->
                    onSettingsChange { it.copy(installedViewMode = mode) }
                },
            )
            Text(
                "${filtered.size} shown",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (sdks.isEmpty()) {
            EmptyState("No SDKs Installed", "Open Browse SDKs to install a package.", "Browse SDKs") {
                onNavigate(ZephyrRoute.BrowseSdks)
            }
        } else if (filtered.isEmpty()) {
            EmptyState("No matching SDKs", "No installed packages match \"$query\".", "Clear search") { query = "" }
        } else {
            if (settings.installedViewMode == CollectionViewMode.Cards) {
                CandidateGrid(
                    candidates = filtered,
                    protectedVersions = state.protectedVersions,
                    cleanupVersionsByCandidate = cleanupVersionsByCandidate,
                    onOpen = { onNavigate(ZephyrRoute.SdkDetail(it.name)) },
                    onClean = onClean,
                )
            } else {
                CandidateTable(
                    candidates = filtered,
                    protectedVersions = state.protectedVersions,
                    cleanupVersionsByCandidate = cleanupVersionsByCandidate,
                    onOpen = { onNavigate(ZephyrRoute.SdkDetail(it.name)) },
                    onClean = onClean,
                )
            }
        }
    }
}
