package com.worxbend.zephyr.features.maintenance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.CandidateIcon
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.PanelHeading
import com.worxbend.zephyr.ZephyrDestructiveButton
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.uninstallSelectionItems
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel

@Composable
internal fun BatchUninstallScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
) {
    val metrics = LocalZephyrMetrics.current
    val items =
        remember(state.candidates, state.protectedVersions) {
            uninstallSelectionItems(state.candidates, state.protectedVersions)
        }
    val eligible = remember(items) { items.filter { it.blockedReason == null } }
    val eligibleIdSet =
        remember(eligible) {
            eligible.mapTo(linkedSetOf()) { "${it.target.candidate}:${it.target.version}" }
        }
    val groupedItems = remember(items) { items.groupBy { it.displayName } }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val effectiveSelected = remember(selected, eligibleIdSet) { selected.intersect(eligibleIdSet) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val progressMaxHeight = maxHeight * 0.28f
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
        ) {
            PageTitle(
                "Batch Uninstall",
                "Remove selected non-default, unprotected versions with one reviewed transaction.",
            )
            if (items.isEmpty()) {
                EmptyState(
                    "No installed versions",
                    "Install a JDK or SDK version before preparing an uninstall batch.",
                    "Browse SDKs",
                ) {
                    viewModel.navigate(ZephyrRoute.BrowseSdks)
                }
                return@Column
            }
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ZephyrToolbarButton(
                            label =
                                if (effectiveSelected.size == eligible.size && eligible.isNotEmpty()) {
                                    "Clear selection"
                                } else {
                                    "Select all eligible"
                                },
                            onClick = {
                                selected = if (effectiveSelected.size == eligible.size) emptySet() else eligibleIdSet
                            },
                            enabled = eligible.isNotEmpty(),
                        )
                        Text(
                            "${effectiveSelected.size} selected • ${items.size - eligible.size} excluded",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            ) {
                ZephyrDestructiveButton(
                    label = "Review uninstall (${effectiveSelected.size})",
                    onClick = {
                        val targets =
                            eligible
                                .filter { "${it.target.candidate}:${it.target.version}" in effectiveSelected }
                                .map { it.target }
                        if (targets.isNotEmpty()) {
                            viewModel.requestTransaction(SdkmanTransaction.BatchUninstall(targets))
                        }
                    },
                    enabled = effectiveSelected.isNotEmpty(),
                )
            }
            if (state.batchUninstallProgress.isNotEmpty()) {
                ZephyrPanel(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        PanelHeading("Batch progress", "Sequential uninstall results")
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = progressMaxHeight)
                                    .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            state.batchUninstallProgress.forEach { item ->
                                ZephyrRecordLayout(
                                    modifier = Modifier.fillMaxWidth(),
                                    content = {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                            itemVerticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Badge(item.status.label, batchStatusTone(item.status))
                                            Text("${item.target.candidate} ${item.target.version}")
                                        }
                                    },
                                ) {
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
            ZephyrLazyScrollPane(
                modifier = Modifier.fillMaxSize(),
                spacing = metrics.spacing,
            ) {
                groupedItems.forEach { (candidate, versions) ->
                    item(key = "header:$candidate") {
                        Text(candidate, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    items(versions, key = { "${it.target.candidate}:${it.target.version}" }) { item ->
                        val id = "${item.target.candidate}:${item.target.version}"
                        val enabled = item.blockedReason == null
                        val checked = id in effectiveSelected
                        ZephyrPanel(Modifier.fillMaxWidth()) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .toggleable(
                                            value = checked,
                                            enabled = enabled,
                                            role = Role.Checkbox,
                                            onValueChange = { check ->
                                                selected = if (check) effectiveSelected + id else effectiveSelected - id
                                            },
                                        ).padding(metrics.panelPadding),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, enabled = enabled, onCheckedChange = null)
                                CandidateIcon(item.kind)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(item.target.version, fontWeight = FontWeight.SemiBold)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Badge("SDKMAN key: ${item.target.candidate}")
                                        item.blockedReason?.let { Badge(it, BadgeTone.Warning) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun batchStatusTone(status: BatchItemStatus): BadgeTone =
    when (status) {
        BatchItemStatus.Succeeded -> BadgeTone.Success
        BatchItemStatus.Failed -> BadgeTone.Error
        BatchItemStatus.Skipped -> BadgeTone.Warning
        BatchItemStatus.Interrupted -> BadgeTone.Warning
        BatchItemStatus.Indeterminate -> BadgeTone.Warning
        BatchItemStatus.Running -> BadgeTone.Primary
        BatchItemStatus.Pending -> BadgeTone.Neutral
    }
