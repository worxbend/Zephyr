package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.JavaVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.cleanupEligibility
import com.worxbend.zephyr.domain.javaProviderName
import kotlin.math.roundToInt

/** Keep record identity readable before allowing actions to wrap underneath it. */
@Composable
internal fun ZephyrRecordLayout(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val contentScale = zephyrContentScale()
    Layout(
        modifier = modifier,
        content = {
            Column { content() }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                actions()
            }
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val breakpointPx = (760.dp * contentScale).roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val contentPlaceable =
                measurables[0].measure(
                    if (constraints.hasBoundedWidth) loose.copy(minWidth = maxWidth, maxWidth = maxWidth) else loose,
                )
            val actionsPlaceable = measurables[1].measure(loose)
            val gapPx = if (actionsPlaceable.height > 0) 12.dp.roundToPx() else 0
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(maxOf(contentPlaceable.width, actionsPlaceable.width))
                }
            val height = constraints.constrainHeight(contentPlaceable.height + gapPx + actionsPlaceable.height)
            layout(width, height) {
                contentPlaceable.placeRelative(0, 0)
                if (actionsPlaceable.height > 0) {
                    actionsPlaceable.placeRelative(0, contentPlaceable.height + gapPx)
                }
            }
        } else {
            val horizontalGapPx = 20.dp.roundToPx()
            val actionMaxWidth = (maxWidth * 0.45f).roundToInt().coerceAtMost((maxWidth - horizontalGapPx).coerceAtLeast(0))
            val actionsPlaceable = measurables[1].measure(loose.copy(maxWidth = actionMaxWidth))
            val gapPx = if (actionsPlaceable.width > 0) horizontalGapPx else 0
            val contentWidth = (maxWidth - actionsPlaceable.width - gapPx).coerceAtLeast(0)
            val contentPlaceable = measurables[0].measure(loose.copy(minWidth = contentWidth, maxWidth = contentWidth))
            val height = constraints.constrainHeight(maxOf(contentPlaceable.height, actionsPlaceable.height))
            layout(maxWidth, height) {
                contentPlaceable.placeRelative(0, (height - contentPlaceable.height) / 2)
                if (actionsPlaceable.width > 0) {
                    actionsPlaceable.placeRelative(
                        (maxWidth - actionsPlaceable.width).coerceAtLeast(0),
                        (height - actionsPlaceable.height) / 2,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CandidateGrid(
    candidates: List<Candidate>,
    protectedVersions: Set<ProtectedVersion> = emptySet(),
    reviewDueVersions: Set<ProtectedVersion> = emptySet(),
    cleanupVersionsByCandidate: Map<String, List<String>> = emptyMap(),
    onOpen: (Candidate) -> Unit,
    onClean: (String, List<String>) -> Unit,
) {
    val spacing = LocalZephyrMetrics.current.spacing
    LazyVerticalGrid(
        columns = GridCells.Adaptive(280.dp * zephyrContentScale()),
        verticalArrangement = Arrangement.spacedBy(spacing),
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        items(candidates, key = { it.name }) { candidate ->
            val trustedCleanupVersions = cleanupVersionsByCandidate[candidate.name]
            val cleanupEvidenceTrusted = trustedCleanupVersions != null
            val cleanableVersions =
                remember(candidate, protectedVersions, trustedCleanupVersions) {
                    val eligibility = cleanupEligibility(candidate, protectedVersions, cleanupEvidenceTrusted)
                    val trustedSet = trustedCleanupVersions?.toSet().orEmpty()
                    eligibility.eligibleVersions.filter { it in trustedSet }
                }
            val protectedLocalOnlyCount =
                remember(candidate, protectedVersions) {
                    candidate.localOnlyVersions.count { version ->
                        ProtectedVersion(candidate.name, version) in protectedVersions
                    }
                }
            val reviewDueCount =
                remember(candidate, reviewDueVersions) {
                    candidate.localOnlyVersions.count { version ->
                        ProtectedVersion(candidate.name, version) in reviewDueVersions
                    }
                }
            CandidateCard(
                candidate = candidate,
                protectedLocalOnlyCount = protectedLocalOnlyCount,
                reviewDueCount = reviewDueCount,
                cleanupEvidenceTrusted = cleanupEvidenceTrusted,
                cleanableVersions = cleanableVersions,
                onClick = { onOpen(candidate) },
                onClean = { onClean(candidate.name, cleanableVersions) },
            )
        }
    }
}

@Composable
internal fun CandidateTable(
    candidates: List<Candidate>,
    protectedVersions: Set<ProtectedVersion> = emptySet(),
    cleanupVersionsByCandidate: Map<String, List<String>> = emptyMap(),
    onOpen: (Candidate) -> Unit,
    onClean: (String, List<String>) -> Unit,
) {
    val spacing = LocalZephyrMetrics.current.spacing
    val clipboard = LocalAppServices.current.clipboardService
    ZephyrLazyScrollPane(
        modifier = Modifier.fillMaxSize(),
        spacing = spacing,
    ) {
        items(candidates, key = Candidate::name) { candidate ->
            val trustedCleanupVersions = cleanupVersionsByCandidate[candidate.name]
            val cleanable =
                remember(candidate, protectedVersions, trustedCleanupVersions) {
                    val eligibility = cleanupEligibility(candidate, protectedVersions, trustedCleanupVersions != null)
                    val trustedSet = trustedCleanupVersions?.toSet().orEmpty()
                    eligibility.eligibleVersions.filter { it in trustedSet }
                }
            val installedCount =
                remember(candidate) {
                    candidate.installedVersions.count { it.isInstalled }
                }
            val contextActions =
                remember(candidate, cleanable, clipboard, onOpen, onClean) {
                    buildList {
                        add(ContextAction("Inspect") { onOpen(candidate) })
                        add(ContextAction("Copy SDKMAN key") { clipboard.copy(candidate.name) })
                        if (cleanable.isNotEmpty()) {
                            add(ContextAction("Clean unprotected") { onClean(candidate.name, cleanable) })
                        }
                    }
                }
            ContextActionArea(
                actions = contextActions,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ZephyrClickablePanel(onClick = { onOpen(candidate) }, modifier = Modifier.fillMaxWidth()) {
                    ZephyrRecordLayout(
                        modifier = Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
                        content = {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                CandidateIcon(candidate.kind)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        candidate.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        candidate.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        "$installedCount installed",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        candidate.defaultVersion?.let { Badge("Default: $it", BadgeTone.Primary) }
                                        if (candidate.hasLocalOnlyVersions) {
                                            Badge("${candidate.localOnlyVersionCount} local-only", BadgeTone.Warning)
                                        }
                                    }
                                }
                            }
                        },
                    ) {
                        CopyTextButton(candidate.name, "Copy key")
                        if (cleanable.isNotEmpty()) {
                            OutlinedButton(onClick = { onClean(candidate.name, cleanable) }) {
                                Text("Clean")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PackageTable(
    packages: List<CandidateCatalogItem>,
    favoriteCandidates: Set<String>,
    onFavoriteChange: (String, Boolean) -> Unit,
    onOpen: (CandidateCatalogItem) -> Unit,
) {
    val spacing = LocalZephyrMetrics.current.spacing
    val clipboard = LocalAppServices.current.clipboardService
    ZephyrLazyScrollPane(
        modifier = Modifier.fillMaxSize(),
        spacing = spacing,
    ) {
        items(packages, key = CandidateCatalogItem::name) { item ->
            val favorite = item.name in favoriteCandidates
            val contextActions =
                remember(item, favorite, clipboard, onOpen, onFavoriteChange) {
                    listOf(
                        ContextAction("Inspect") { onOpen(item) },
                        ContextAction("Copy SDKMAN key") { clipboard.copy(item.name) },
                        ContextAction(if (favorite) "Remove favorite" else "Add favorite") {
                            onFavoriteChange(item.name, !favorite)
                        },
                    )
                }
            ContextActionArea(
                actions = contextActions,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ZephyrClickablePanel(onClick = { onOpen(item) }, modifier = Modifier.fillMaxWidth()) {
                    ZephyrRecordLayout(
                        modifier = Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
                        content = {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                CandidateIcon(item.kind)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(item.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        item.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        item.stableVersion?.let { Badge("Stable: $it", BadgeTone.Success) }
                                        if (item.isInstalled) Badge("Installed", BadgeTone.Primary)
                                        if (favorite) Badge("Favorite", BadgeTone.Primary)
                                    }
                                }
                            }
                        },
                    ) {
                        CopyTextButton(item.name, "Copy key")
                        TextButton(
                            onClick = { onFavoriteChange(item.name, !favorite) },
                            modifier =
                                Modifier.semantics {
                                    contentDescription =
                                        if (favorite) {
                                            "Remove ${item.displayName} from favorites"
                                        } else {
                                            "Add ${item.displayName} to favorites"
                                        }
                                },
                        ) {
                            Text(
                                if (favorite) "★" else "☆",
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CandidateCard(
    candidate: Candidate,
    protectedLocalOnlyCount: Int,
    reviewDueCount: Int = 0,
    cleanupEvidenceTrusted: Boolean = false,
    cleanableVersions: List<String> = emptyList(),
    onClick: () -> Unit,
    onClean: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val clipboard = LocalAppServices.current.clipboardService
    val cleanable = cleanupEvidenceTrusted && cleanableVersions.isNotEmpty()
    val installedCount = remember(candidate) { candidate.installedVersions.count { it.isInstalled } }
    val contextActions =
        remember(candidate.name, cleanable, clipboard, onClick, onClean) {
            buildList {
                add(ContextAction("Inspect") { onClick() })
                add(ContextAction("Copy SDKMAN key") { clipboard.copy(candidate.name) })
                if (cleanable) add(ContextAction("Clean unprotected") { onClean() })
            }
        }
    ContextActionArea(
        actions = contextActions,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ZephyrClickablePanel(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth().heightIn(min = metrics.candidateCardMinHeight),
        ) {
            Column(Modifier.fillMaxSize().padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(metrics.spacing)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CandidateIcon(candidate.kind)
                    Column(Modifier.weight(1f)) {
                        Text(candidate.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "SDKMAN key: ${candidate.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                LinkText(
                    text = candidate.description ?: "$installedCount installed version(s)",
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 2,
                )
                Spacer(Modifier.weight(1f))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    candidate.defaultVersion?.let { Badge("Default: $it", BadgeTone.Primary) }
                    if (candidate.hasLocalOnlyVersions) Badge("${candidate.localOnlyVersionCount} local-only", BadgeTone.Warning)
                    if (reviewDueCount > 0) Badge("$reviewDueCount review due", BadgeTone.Error)
                    if (protectedLocalOnlyCount > 0) Badge("$protectedLocalOnlyCount protected", BadgeTone.Primary)
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CopyTextButton(candidate.name, "Copy key")
                    if (candidate.hasLocalOnlyVersions) {
                        if (cleanable) {
                            OutlinedButton(onClick = onClean, modifier = Modifier.heightIn(min = metrics.controlHeight)) {
                                Text("Clean unprotected", style = MaterialTheme.typography.labelLarge)
                            }
                        } else if (cleanupEvidenceTrusted) {
                            Text(
                                "All local-only versions are default or protected",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "Cleanup requires a completed trusted read",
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

@Composable
internal fun PackageCard(
    item: CandidateCatalogItem,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val clipboard = LocalAppServices.current.clipboardService
    val contextActions =
        remember(item.name, isFavorite, onToggleFavorite, clipboard, onClick) {
            buildList {
                add(ContextAction("Inspect") { onClick() })
                add(ContextAction("Copy SDKMAN key") { clipboard.copy(item.name) })
                onToggleFavorite?.let { toggle ->
                    add(ContextAction(if (isFavorite) "Remove favorite" else "Add favorite") { toggle() })
                }
            }
        }
    ContextActionArea(
        actions = contextActions,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ZephyrClickablePanel(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth().heightIn(min = metrics.packageCardMinHeight),
        ) {
            Column(Modifier.fillMaxSize().padding(metrics.panelPadding), verticalArrangement = Arrangement.spacedBy(metrics.spacing)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CandidateIcon(item.kind)
                    Column(Modifier.weight(1f)) {
                        Text(item.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "SDKMAN key: ${item.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                LinkText(item.description ?: "Available from SDKMAN.", Modifier.weight(1f, fill = false), maxLines = 2)
                Spacer(Modifier.weight(1f))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item.stableVersion?.let { Badge("Stable: $it", BadgeTone.Success) }
                    if (item.isInstalled) Badge("Installed", BadgeTone.Primary)
                    if (isFavorite) Badge("Favorite", BadgeTone.Primary)
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CopyTextButton(item.name, "Copy key")
                    if (onToggleFavorite != null) {
                        TextButton(
                            onClick = onToggleFavorite,
                            modifier =
                                Modifier
                                    .heightIn(min = metrics.controlHeight)
                                    .semantics {
                                        contentDescription =
                                            if (isFavorite) {
                                                "Remove ${item.displayName} from favorites"
                                            } else {
                                                "Add ${item.displayName} to favorites"
                                            }
                                    },
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (isFavorite) "★" else "☆",
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                                Text(if (isFavorite) "Favorited" else "Favorite")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun JdkVersionCard(
    version: JavaVersion,
    default: String?,
    isProtected: Boolean,
    onToggleProtected: () -> Unit,
    onClean: () -> Unit,
    onOpenTerminal: (() -> Unit)? = null,
    cleanupEligible: Boolean = false,
    terminalLaunching: Boolean = false,
) {
    val metrics = LocalZephyrMetrics.current
    val clipboard = LocalAppServices.current.clipboardService
    val contextActions =
        remember(
            version.identifier,
            isProtected,
            cleanupEligible,
            terminalLaunching,
            onOpenTerminal,
            onToggleProtected,
            onClean,
            clipboard,
        ) {
            buildList {
                add(ContextAction("Copy version") { clipboard.copy(version.identifier) })
                onOpenTerminal?.let { open ->
                    add(
                        ContextAction(
                            label = "Open activated terminal",
                            enabled = !terminalLaunching,
                            onClick = open,
                        ),
                    )
                }
                add(ContextAction(if (isProtected) "Unpin" else "Protect") { onToggleProtected() })
                if (cleanupEligible) {
                    add(ContextAction("Clean") { onClean() })
                }
            }
        }
    ContextActionArea(
        actions = contextActions,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ZephyrPanel {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                content = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                        CandidateIcon(CandidateKind.Jdk)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "JDK ${version.featureVersion}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(version.identifier, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                version.providerName ?: javaProviderName(version.providerCode) ?: "Provider unknown",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Badge("SDKMAN key: java")
                                if (version.identifier == default) Badge("Default", BadgeTone.Primary)
                                when {
                                    version.isConfirmedLocalOnly -> Badge("Local only", BadgeTone.Warning)
                                    !version.isRemoteAvailable -> Badge("Availability unknown", BadgeTone.Neutral)
                                }
                                if (isProtected) Badge("Protected", BadgeTone.Primary)
                            }
                        }
                    }
                },
            ) {
                CopyTextButton(version.identifier, "Copy version")
                if (onOpenTerminal != null) {
                    TerminalLaunchButton(
                        launching = terminalLaunching,
                        enabled = !terminalLaunching,
                        onClick = onOpenTerminal,
                    )
                }
                TextButton(onClick = onToggleProtected) { Text(if (isProtected) "Unpin" else "Protect") }
                if (cleanupEligible) {
                    OutlinedButton(onClick = onClean) { Text("Clean") }
                }
                if (version.isConfirmedLocalOnly && version.identifier == default) {
                    Text(
                        "Choose another default first",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
