package com.worxbend.zephyr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.formatLocalTimestamp
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateMetadataStatus
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.domain.calculateDesiredStateDrift
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.javaProviderName
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun OverviewScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val candidatesByName = remember(state.candidates) { state.candidates.associateBy { it.name } }
    val catalogByName = remember(state.catalog) { state.catalog.associateBy { it.name } }
    val jdk = remember(state.candidates) { state.candidates.firstOrNull { it.kind == CandidateKind.Jdk } }
    val sdks = remember(state.candidates) { state.candidates.count { it.kind == CandidateKind.Sdk } }
    val installedVersions =
        remember(state.candidates) {
            state.candidates.sumOf { candidate -> candidate.installedVersions.count { it.isInstalled } }
        }
    val localOnly = remember(state.candidates) { state.candidates.sumOf { it.localOnlyVersionCount } }
    val desiredState = settings.desiredToolchainState
    val desiredDrift = remember(desiredState, state.candidates) { desiredState?.let { calculateDesiredStateDrift(it, state.candidates) } }
    val sortedFavoriteCandidates = remember(settings.favoriteCandidates) { settings.favoriteCandidates.sorted() }
    val sortedFavoriteJdkVendors = remember(settings.favoriteJdkVendors) { settings.favoriteJdkVendors.sorted() }

    ZephyrScrollPane(
        modifier = Modifier.fillMaxSize(),
    ) {
        PageTitle("Overview", "Your SDKMAN toolchain at a glance.")
        OverviewMetricRow(spacing = metrics.spacing, modifier = Modifier.fillMaxWidth()) {
            ZephyrMetricTile(
                label = "Default JDK",
                value = jdk?.defaultVersion ?: "Not set",
                detail =
                    if (jdk == null) {
                        "Install a JDK to get started"
                    } else {
                        "${jdk.installedVersions.count { it.isInstalled }} installed"
                    },
                tone = if (jdk?.defaultVersion != null) StatusTone.Success else StatusTone.Warning,
            )
            ZephyrMetricTile(
                label = "Installed SDKs",
                value = sdks.toString(),
                detail = "$installedVersions total versions",
                tone = StatusTone.Accent,
            )
            ZephyrMetricTile(
                label = "Local-only",
                value = localOnly.toString(),
                detail = if (localOnly == 0) "No cleanup needed" else "Review before cleaning",
                tone = if (localOnly == 0) StatusTone.Success else StatusTone.Warning,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PanelHeading("Quick actions", "Common SDKMAN workflows")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ZephyrToolbarButton("Browse JDKs", onClick = { viewModel.navigate(ZephyrRoute.BrowseJdks) }, suggested = true)
                ZephyrToolbarButton("Browse SDKs", onClick = { viewModel.navigate(ZephyrRoute.BrowseSdks) })
                ZephyrToolbarButton("Profiles", onClick = { viewModel.navigate(ZephyrRoute.Profiles) })
                ZephyrToolbarButton("Update Center", onClick = { viewModel.navigate(ZephyrRoute.UpdateCenter) })
            }
        }
        OverviewColumns(
            primary = {
                OverviewSection("Desired state", "Continuous drift visibility; extra versions are report-only") {
                    if (desiredState == null || desiredDrift == null) {
                        Text(
                            "Choose a toolchain profile or environment snapshot as the desired baseline.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ZephyrToolbarButton(
                            "Choose in Profiles",
                            onClick = { viewModel.navigate(ZephyrRoute.Profiles) },
                        )
                    } else {
                        Text(
                            "${desiredState.sourceKind.label}: ${desiredState.sourceLabel}",
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Badge(
                                if (desiredDrift.isAligned) "Aligned" else "Drift detected",
                                if (desiredDrift.isAligned) BadgeTone.Success else BadgeTone.Warning,
                            )
                            if (desiredDrift.missingVersions.isNotEmpty()) {
                                Badge("${desiredDrift.missingVersions.size} missing", BadgeTone.Warning)
                            }
                            if (desiredDrift.defaultChanges.isNotEmpty()) {
                                Badge("${desiredDrift.defaultChanges.size} defaults differ", BadgeTone.Primary)
                            }
                            if (desiredDrift.extraInstalledVersions.isNotEmpty()) {
                                Badge("${desiredDrift.extraInstalledVersions.size} extra (report only)")
                            }
                            if (desiredDrift.localOnlyDesiredVersions.isNotEmpty()) {
                                Badge("${desiredDrift.localOnlyDesiredVersions.size} desired local-only", BadgeTone.Warning)
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (desiredDrift.remediationCommands.isNotEmpty()) {
                                ZephyrToolbarButton(
                                    "Review repair (${desiredDrift.remediationCommands.size})",
                                    onClick = {
                                        viewModel.requestTransaction(
                                            SdkmanTransaction.ToolchainActivation(
                                                profileName = "Desired state · ${desiredState.sourceLabel}",
                                                commands = desiredDrift.remediationCommands,
                                            ),
                                        )
                                    },
                                )
                            }
                            ZephyrToolbarButton(
                                "Clear desired state",
                                onClick = {
                                    onSettingsChange { it.copy(desiredToolchainState = null) }
                                },
                            )
                        }
                    }
                }
                OverviewSection("Toolchain summary", "Persisted SDKMAN defaults") {
                    KeyValueRow("SDKMAN", sdkmanVersionLabel(state))
                    KeyValueRow("Default JDK", jdk?.defaultVersion ?: "Not configured")
                    KeyValueRow("Candidates", state.candidates.size.toString())
                    KeyValueRow("Catalog", if (state.catalog.isEmpty()) "Not loaded" else "${state.catalog.size} packages")
                }
                OverviewSection("Recent items", "Last-viewed candidate details") {
                    if (settings.recentCandidates.isEmpty()) {
                        Text(
                            "Candidate details you open will appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            settings.recentCandidates.forEach { candidate ->
                                val installed = candidatesByName[candidate]
                                val remote = catalogByName[candidate]
                                val label = installed?.displayName ?: remote?.displayName ?: displayNameFor(candidate)
                                val kind = installed?.kind ?: remote?.kind
                                ZephyrToolbarButton(
                                    label = label,
                                    onClick = {
                                        viewModel.navigate(
                                            if (candidate == "java" || kind == CandidateKind.Jdk) {
                                                ZephyrRoute.JdkDetail(candidate)
                                            } else {
                                                ZephyrRoute.SdkDetail(candidate)
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            },
            secondary = {
                OverviewSection("Environment health", "Read-only diagnostics") {
                    HealthRow("SDKMAN detected", true)
                    HealthRow("SDKMAN service online", state.connectivityStatus.state == ConnectivityState.Online)
                    HealthRow("CLI version available", state.sdkmanStatus.cliVersion != null)
                    HealthRow("Default JDK configured", jdk?.defaultVersion != null)
                    HealthRow("No local-only versions", localOnly == 0)
                    HealthRow(
                        "SDKMAN integrity",
                        state.integrityChecks.none { it.status == IntegrityStatus.Failed },
                    )
                    ZephyrToolbarButton(
                        label = "Open diagnostics",
                        onClick = { viewModel.navigate(ZephyrRoute.Diagnostics) },
                    )
                }
                OverviewSection("Favorites", "Pinned SDKs and JDK vendors") {
                    if (settings.favoriteCandidates.isEmpty() && settings.favoriteJdkVendors.isEmpty()) {
                        Text(
                            "Pin SDKs or JDK vendors from Browse to keep them close.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            sortedFavoriteCandidates.forEach { candidate ->
                                val label =
                                    catalogByName[candidate]?.displayName
                                        ?: candidatesByName[candidate]?.displayName
                                        ?: displayNameFor(candidate)
                                OverviewFavoriteButton(
                                    label = label,
                                    onClick = { viewModel.navigate(ZephyrRoute.SdkDetail(candidate)) },
                                )
                            }
                            sortedFavoriteJdkVendors.forEach { vendor ->
                                OverviewFavoriteButton(
                                    label = javaProviderName(vendor) ?: vendor,
                                    onClick = { viewModel.navigate(ZephyrRoute.BrowseJdks) },
                                )
                            }
                        }
                    }
                }
            },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ZephyrToolbarButton("Refresh local state", onClick = viewModel::refreshInstalled)
            ZephyrToolbarButton("Scan local-only", onClick = viewModel::scanLocalOnly)
            TextButton(onClick = { viewModel.navigate(ZephyrRoute.BatchUninstall) }) { Text("Batch Uninstall") }
        }
    }
}

@Composable
private fun OverviewMetricRow(
    spacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val contentScale = zephyrContentScale()
    Layout(
        modifier = modifier,
        content = content,
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.constrainWidth(0), constraints.constrainHeight(0)) {}
        }
        val maxWidth = constraints.maxWidth
        val breakpointPx = (840.dp * contentScale).roundToPx()
        val gapPx = spacing.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val itemConstraints =
                if (constraints.hasBoundedWidth) loose.copy(minWidth = maxWidth, maxWidth = maxWidth) else loose
            val placeables = measurables.map { it.measure(itemConstraints) }
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(placeables.maxOf { it.width })
                }
            val height = constraints.constrainHeight(placeables.sumOf { it.height } + gapPx * (placeables.size - 1))
            layout(width, height) {
                var y = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height + gapPx
                }
            }
        } else {
            val totalGap = gapPx * (measurables.size - 1)
            val availableWidth = (maxWidth - totalGap).coerceAtLeast(0)
            val baseWidth = availableWidth / measurables.size
            val remainder = availableWidth % measurables.size
            // Divide the exact pixel budget across equal tiles so rounding never overflows the row.
            val placeables =
                measurables.mapIndexed { index, measurable ->
                    val itemWidth = baseWidth + if (index < remainder) 1 else 0
                    measurable.measure(loose.copy(minWidth = itemWidth, maxWidth = itemWidth))
                }
            val height = constraints.constrainHeight(placeables.maxOf { it.height })
            layout(maxWidth, height) {
                var x = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(x, 0)
                    x += placeable.width + gapPx
                }
            }
        }
    }
}

@Composable
private fun OverviewColumns(
    primary: @Composable () -> Unit,
    secondary: @Composable () -> Unit,
) {
    val contentScale = zephyrContentScale()
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) { primary() }
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) { secondary() }
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val breakpointPx = (960.dp * contentScale).roundToPx()
        val gapPx = 24.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val itemConstraints =
                if (constraints.hasBoundedWidth) loose.copy(minWidth = maxWidth, maxWidth = maxWidth) else loose
            val primaryPlaceable = measurables[0].measure(itemConstraints)
            val secondaryPlaceable = measurables[1].measure(itemConstraints)
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(maxOf(primaryPlaceable.width, secondaryPlaceable.width))
                }
            val height = constraints.constrainHeight(primaryPlaceable.height + gapPx + secondaryPlaceable.height)
            layout(width, height) {
                primaryPlaceable.placeRelative(0, 0)
                secondaryPlaceable.placeRelative(0, primaryPlaceable.height + gapPx)
            }
        } else {
            val available = (maxWidth - gapPx).coerceAtLeast(0)
            val primaryWidth = (available * 3f / 5f).roundToInt()
            val secondaryWidth = (available - primaryWidth).coerceAtLeast(0)
            val primaryPlaceable = measurables[0].measure(loose.copy(minWidth = primaryWidth, maxWidth = primaryWidth))
            val secondaryPlaceable = measurables[1].measure(loose.copy(minWidth = secondaryWidth, maxWidth = secondaryWidth))
            val height = constraints.constrainHeight(maxOf(primaryPlaceable.height, secondaryPlaceable.height))
            layout(maxWidth, height) {
                primaryPlaceable.placeRelative(0, 0)
                secondaryPlaceable.placeRelative(primaryWidth + gapPx, 0)
            }
        }
    }
}

@Composable
private fun OverviewFavoriteButton(
    label: String,
    onClick: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val fill =
        zephyrAnimatedColor(
            when {
                pressed -> MaterialTheme.colorScheme.primaryContainer
                hovered -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
        )
    val foregroundColor = if (pressed) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        modifier =
            Modifier
                .heightIn(min = metrics.controlHeight)
                .clip(MaterialTheme.shapes.small)
                .hoverable(interactionSource)
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ),
        color = fill,
        shape = MaterialTheme.shapes.small,
        border =
            BorderStroke(
                2.dp,
                if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = "★",
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                color = foregroundColor,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                color = foregroundColor,
            )
        }
    }
}

@Composable
private fun OverviewSection(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    ZephyrPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PanelHeading(title, subtitle)
            content()
        }
    }
}

@Composable
internal fun UpdateCenterScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
) {
    val metrics = LocalZephyrMetrics.current
    val browserLauncher = LocalAppServices.current.browserLauncher
    val coroutineScope = rememberCoroutineScope()
    val updates = remember(state.candidates, state.catalog) { availableCandidateUpdates(state.candidates, state.catalog) }
    val updateIdSet =
        remember(updates) {
            updates.mapTo(linkedSetOf()) { "${it.candidate}:${it.targetVersion}" }
        }
    val groupedUpdates = remember(updates) { updates.groupBy { it.kind } }
    val missingCount = remember(updates) { updates.count { it.state == StableTargetState.Missing } }
    val activationCount = remember(updates) { updates.count { it.state == StableTargetState.InstalledInactive } }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val effectiveSelected = remember(selected, updateIdSet) { selected.intersect(updateIdSet) }
    var releaseNotesMessage by remember { mutableStateOf<String?>(null) }
    var openingReleaseNotesIds by remember { mutableStateOf(emptySet<String>()) }
    val openReleaseNotes: (CandidateUpdate, String) -> Unit =
        remember(browserLauncher, coroutineScope) {
            { update, url ->
                val id = "${update.candidate}:${update.targetVersion}"
                if (id !in openingReleaseNotesIds && coroutineScope.isActive) {
                    openingReleaseNotesIds = openingReleaseNotesIds + id
                    val job =
                        coroutineScope.launch(start = CoroutineStart.LAZY) {
                            try {
                                val opened =
                                    try {
                                        withContext(Dispatchers.Default) {
                                            browserLauncher.openHttpsAsync(url)
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        ZephyrLogger.warn(
                                            "Unable to open release notes for ${update.candidate} ${update.targetVersion}.",
                                            failure,
                                        )
                                        false
                                    }
                                releaseNotesMessage =
                                    if (opened) {
                                        "Opened upstream release notes for ${update.displayName}."
                                    } else {
                                        "A browser could not be opened for the validated release-notes URL."
                                    }
                            } finally {
                                openingReleaseNotesIds = openingReleaseNotesIds - id
                            }
                        }
                    job.invokeOnCompletion {
                        if (id in openingReleaseNotesIds) {
                            openingReleaseNotesIds = openingReleaseNotesIds - id
                        }
                    }
                    job.start()
                }
            }
        }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
    ) {
        ZephyrRecordLayout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                PageTitle(
                    "Update Center",
                    "Stable SDKMAN targets that still need installation or default activation.",
                )
            },
        ) {
            ZephyrToolbarButton(
                label = "Refresh metadata",
                onClick = { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) },
                enabled = !state.isRefreshing && !state.isCatalogLoading,
            )
        }
        releaseNotesMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        when {
            state.isCatalogLoading -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ZephyrProgressIndicator()
                    Text("Loading SDKMAN update metadata…")
                }
            }

            state.catalog.isEmpty() -> {
                EmptyState(
                    "Update metadata unavailable",
                    "Load the SDKMAN catalog to check installed candidates for stable updates.",
                    "Refresh metadata",
                ) {
                    viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata)
                }
            }

            updates.isEmpty() -> {
                EmptyState(
                    "Toolchain is current",
                    "Every installed candidate with a stable catalog target has that version installed and active as the SDKMAN default.",
                    "Browse SDKs",
                ) {
                    viewModel.navigate(ZephyrRoute.BrowseSdks)
                }
            }

            else -> {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ZephyrToolbarButton(
                        label = if (effectiveSelected.size == updateIdSet.size) "Clear selection" else "Select all",
                        onClick = {
                            selected = if (effectiveSelected.size == updateIdSet.size) emptySet() else updateIdSet
                        },
                    )
                    Text(
                        "${effectiveSelected.size} selected • " +
                            "$missingCount install(s) • " +
                            "$activationCount activation(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ZephyrToolbarButton(
                        label = "Review selected (${effectiveSelected.size})",
                        onClick = {
                            val targets =
                                updates
                                    .filter { "${it.candidate}:${it.targetVersion}" in effectiveSelected }
                                    .map {
                                        UpdateActivationTarget(
                                            it.candidate,
                                            it.targetVersion,
                                            requiresInstall = it.state == StableTargetState.Missing,
                                        )
                                    }
                            if (targets.isNotEmpty()) {
                                viewModel.requestTransaction(SdkmanTransaction.UpdateActivation(targets))
                            }
                        },
                        enabled = effectiveSelected.isNotEmpty(),
                    )
                }
                ZephyrLazyScrollPane(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    spacing = metrics.spacing,
                ) {
                    if (state.updateActivationProgress.isNotEmpty()) {
                        item(key = "update-progress", contentType = "update-progress") {
                            ZephyrPanel(Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                                    verticalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    PanelHeading("Update progress", "Sequential install and activation results")
                                    state.updateActivationProgress.forEach { item ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Badge(
                                                item.status.label,
                                                when (item.status) {
                                                    BatchItemStatus.Succeeded -> BadgeTone.Success
                                                    BatchItemStatus.Failed -> BadgeTone.Error
                                                    BatchItemStatus.Skipped -> BadgeTone.Warning
                                                    BatchItemStatus.Running -> BadgeTone.Primary
                                                    BatchItemStatus.Pending -> BadgeTone.Neutral
                                                },
                                            )
                                            Text(
                                                "${item.command.action.label}: ${item.command.candidate} ${item.command.version}",
                                                modifier = Modifier.weight(1f),
                                            )
                                            item.outcome?.let {
                                                Text(
                                                    it,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    groupedUpdates.forEach { (kind, group) ->
                        item(key = "header:${kind.name}", contentType = "update-section-header") {
                            ZephyrSectionHeading(if (kind == CandidateKind.Jdk) "JDK updates" else "SDK updates")
                        }
                        items(
                            items = group,
                            key = { "${it.candidate}:${it.targetVersion}" },
                            contentType = { "update-row" },
                        ) { update ->
                            val id = "${update.candidate}:${update.targetVersion}"
                            ZephyrPanel(Modifier.fillMaxWidth()) {
                                ZephyrRecordLayout(
                                    modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                                    content = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Checkbox(
                                                checked = id in effectiveSelected,
                                                onCheckedChange = { checked ->
                                                    selected = if (checked) effectiveSelected + id else effectiveSelected - id
                                                },
                                                modifier =
                                                    Modifier.semantics {
                                                        contentDescription = "Select ${update.displayName} ${update.targetVersion}"
                                                    },
                                            )
                                            CandidateIcon(update.kind)
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Text(update.displayName, fontWeight = FontWeight.SemiBold)
                                                Text(
                                                    "${update.currentVersion ?: "No default"} → ${update.targetVersion}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                                    verticalArrangement = Arrangement.spacedBy(7.dp),
                                                ) {
                                                    Badge("SDKMAN key: ${update.candidate}")
                                                    Badge("Stable target", BadgeTone.Success)
                                                    Badge(
                                                        update.state.label,
                                                        if (update.state == StableTargetState.Missing) {
                                                            BadgeTone.Warning
                                                        } else {
                                                            BadgeTone.Primary
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    ZephyrToolbarButton(
                                        label = "Inspect",
                                        onClick = {
                                            viewModel.navigate(
                                                if (update.kind == CandidateKind.Jdk) {
                                                    ZephyrRoute.JdkDetail(update.candidate)
                                                } else {
                                                    ZephyrRoute.SdkDetail(update.candidate)
                                                },
                                            )
                                        },
                                    )
                                    releaseNotesUrl(update.candidate, update.targetVersion)?.let { url ->
                                        ZephyrToolbarButton(
                                            label = "Release notes",
                                            enabled = id !in openingReleaseNotesIds,
                                            onClick = { openReleaseNotes(update, url) },
                                        )
                                    }
                                    ZephyrToolbarButton(
                                        label = "Review update",
                                        onClick = {
                                            viewModel.requestTransaction(
                                                SdkmanTransaction.UpdateActivation(
                                                    listOf(
                                                        UpdateActivationTarget(
                                                            update.candidate,
                                                            update.targetVersion,
                                                            requiresInstall =
                                                                update.state == StableTargetState.Missing,
                                                        ),
                                                    ),
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiagnosticsScreen(
    state: ZephyrUiState.Ready,
    onRunConnectionDiagnostics: () -> Unit,
    onRefreshIntegrity: () -> Unit,
    onExportDiagnostics: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    ZephyrLazyScrollPane(
        modifier = Modifier.fillMaxSize(),
        spacing = metrics.spacing * 2,
    ) {
        item {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth(),
                content = { PageTitle("Diagnostics", "Inspect the SDKMAN integration without changing your environment.") },
            ) {
                ZephyrToolbarButton(
                    label = if (state.connectivityStatus.state == ConnectivityState.Checking) "Checking…" else "Run connection diagnostic",
                    onClick = onRunConnectionDiagnostics,
                    enabled = state.connectivityStatus.state != ConnectivityState.Checking,
                )
                ZephyrToolbarButton(
                    label = if (state.diagnosticsExportInProgress) "Exporting…" else "Export support bundle",
                    onClick = onExportDiagnostics,
                    enabled = !state.diagnosticsExportInProgress,
                )
            }
        }
        item {
            ZephyrPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PanelHeading("Installation", "Local SDKMAN environment")
                    DiagnosticRow("SDKMAN home", state.sdkmanStatus.home ?: "Unavailable", state.sdkmanStatus.home != null)
                    DiagnosticRow("CLI version", sdkmanVersionLabel(state), state.sdkmanStatus.cliVersion != null)
                    DiagnosticRow(
                        "SDKMAN service",
                        state.connectivityStatus.state.label,
                        state.connectivityStatus.state == ConnectivityState.Online,
                    )
                    state.connectivityStatus.diagnostic?.let { diagnostic ->
                        DiagnosticRow("Connection route", diagnostic.route.label, true)
                        DiagnosticRow(
                            "Last result",
                            diagnostic.outcome.label,
                            diagnostic.outcome == com.worxbend.zephyr.domain.ConnectivityOutcome.Online,
                        )
                        DiagnosticRow("Latency", "${diagnostic.latencyMillis} ms", true)
                        DiagnosticRow(
                            "Checked",
                            formatLocalTimestamp(diagnostic.checkedAtEpochMillis),
                            true,
                        )
                    }
                    DiagnosticRow("Installed candidates", state.candidates.size.toString(), true)
                    DiagnosticRow(
                        "Persisted default JDK",
                        state.candidates.firstOrNull { it.name == "java" }?.defaultVersion ?: "Not configured",
                        state.candidates.firstOrNull { it.name == "java" }?.defaultVersion != null,
                    )
                }
            }
        }
        item {
            ZephyrPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PanelHeading("Remote metadata", "Catalog and updater state")
                    DiagnosticRow("Catalog packages", state.catalog.size.toString(), state.catalog.isNotEmpty())
                    DiagnosticRow(
                        "Metadata",
                        metadataShortLabel(state.sdkmanStatus.metadataStatus),
                        state.sdkmanStatus.metadataStatus !is CandidateMetadataStatus.Failed,
                    )
                    DiagnosticRow(
                        "SDKMAN update",
                        selfUpdateShortLabel(state.sdkmanStatus.selfUpdateStatus),
                        state.sdkmanStatus.selfUpdateStatus !is SdkmanSelfUpdateStatus.Failed,
                    )
                    DiagnosticRow(
                        "Local-only findings",
                        state.candidates.sumOf { it.localOnlyVersionCount }.toString(),
                        state.candidates.none { it.hasLocalOnlyVersions },
                    )
                }
            }
        }
        item {
            ZephyrPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    ZephyrRecordLayout(
                        modifier = Modifier.fillMaxWidth(),
                        content = { PanelHeading("Integrity checks", "Filesystem and SDKMAN runtime boundaries") },
                    ) {
                        ZephyrToolbarButton("Run again", onClick = onRefreshIntegrity, enabled = !state.isRefreshing)
                    }
                    if (state.integrityChecks.isEmpty()) {
                        Text("Integrity checks are not available.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        state.integrityChecks.forEach { check -> IntegrityCheckRow(check) }
                    }
                }
            }
        }
        item {
            Text(
                "Diagnostics are read-only. Refresh, update, cleanup, and repair actions remain explicit elsewhere.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun IntegrityCheckRow(check: IntegrityCheck) {
    val tone =
        when (check.status) {
            IntegrityStatus.Passed -> StatusTone.Success
            IntegrityStatus.Warning -> StatusTone.Warning
            IntegrityStatus.Failed -> StatusTone.Error
        }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatusDot(tone, Modifier.padding(top = 6.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(check.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Badge(
                    check.status.label,
                    when (check.status) {
                        IntegrityStatus.Passed -> BadgeTone.Success
                        IntegrityStatus.Warning -> BadgeTone.Warning
                        IntegrityStatus.Failed -> BadgeTone.Error
                    },
                )
            }
            Text(
                check.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun AboutScreen(state: ZephyrUiState.Ready) {
    val metrics = LocalZephyrMetrics.current
    ZephyrScrollPane(
        modifier =
            Modifier
                .fillMaxHeight()
                .widthIn(max = 840.dp)
                .fillMaxWidth(),
        spacing = metrics.spacing * 2,
    ) {
        PageTitle("About Zephyr", "A focused desktop control center for SDKMAN.")
        ZephyrPanel(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(metrics.panelPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                CandidateIcon(CandidateKind.Jdk)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("Zephyr", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    Text("Version 1.2.4", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Kotlin Multiplatform + Compose Desktop for Linux", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        ZephyrPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PanelHeading("Runtime", "Connected local environment")
                KeyValueRow("SDKMAN", sdkmanVersionLabel(state))
                KeyValueRow("Installation", state.sdkmanStatus.home ?: "Unavailable")
                KeyValueRow("License", "MIT")
            }
        }
        ZephyrPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelHeading("Project", "Open-source and designed for safe local toolchain management")
                LinkText("SDKMAN: https://sdkman.io/")
                Text(
                    "Zephyr delegates package management to SDKMAN, validates command and filesystem boundaries, and keeps destructive cleanup behind explicit review.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun PanelHeading(
    title: String,
    detail: String,
) {
    ZephyrSectionHeading(title = title, detail = detail)
}

@Composable
internal fun KeyValueRow(
    label: String,
    value: String,
) {
    val contentScale = zephyrContentScale()
    Layout(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        content = {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val breakpointPx = (520.dp * contentScale).roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val labelPlaceable = measurables[0].measure(loose)
            val valuePlaceable = measurables[1].measure(loose)
            val gapPx = 4.dp.roundToPx()
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(maxOf(labelPlaceable.width, valuePlaceable.width))
                }
            val height = constraints.constrainHeight(labelPlaceable.height + gapPx + valuePlaceable.height)
            layout(width, height) {
                labelPlaceable.placeRelative(0, 0)
                valuePlaceable.placeRelative(0, labelPlaceable.height + gapPx)
            }
        } else {
            val gapPx = 20.dp.roundToPx()
            val available = (maxWidth - gapPx).coerceAtLeast(0)
            val labelWidth = (available * 0.4f).roundToInt()
            val valueWidth = (available - labelWidth).coerceAtLeast(0)
            val labelPlaceable = measurables[0].measure(loose.copy(minWidth = labelWidth, maxWidth = labelWidth))
            val valuePlaceable = measurables[1].measure(loose.copy(minWidth = valueWidth, maxWidth = valueWidth))
            val height = constraints.constrainHeight(maxOf(labelPlaceable.height, valuePlaceable.height))
            layout(maxWidth, height) {
                labelPlaceable.placeRelative(0, 0)
                valuePlaceable.placeRelative(labelWidth + gapPx, 0)
            }
        }
    }
}

@Composable
private fun HealthRow(
    label: String,
    healthy: Boolean,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        StatusDot(if (healthy) StatusTone.Success else StatusTone.Warning)
        Text(label)
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    healthy: Boolean,
) {
    ZephyrRecordLayout(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        content = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusDot(if (healthy) StatusTone.Success else StatusTone.Warning)
                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
        },
    ) {
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        CopyTextButton(value)
    }
}
