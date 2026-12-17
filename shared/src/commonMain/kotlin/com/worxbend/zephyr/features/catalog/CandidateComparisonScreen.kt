package com.worxbend.zephyr.features.catalog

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.VersionComparisonRow
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.comparisonRows
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import com.worxbend.zephyr.zephyrContentScale

@Composable
internal fun CandidateComparisonScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
) {
    val metrics = LocalZephyrMetrics.current
    val candidates = remember(state.candidates) { state.candidates.filter { it.installedVersions.size >= 2 } }
    var preferredCandidateName by remember { mutableStateOf<String?>(null) }
    val candidate =
        remember(candidates, preferredCandidateName) {
            candidates.firstOrNull { it.name == preferredCandidateName } ?: candidates.firstOrNull()
        }
    val activeCandidateName = candidate?.name
    val versions = candidate?.installedVersions.orEmpty()
    val availableVersionIds = remember(versions) { versions.mapTo(linkedSetOf()) { it.version } }
    var chosenVersions by remember(activeCandidateName) {
        mutableStateOf(versions.take(2).mapTo(linkedSetOf()) { it.version }.toSet())
    }
    val selected =
        remember(chosenVersions, availableVersionIds) {
            chosenVersions.intersect(availableVersionIds)
        }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val candidateSelectorMaxHeight = maxHeight * 0.16f
        val versionSelectorMaxHeight = maxHeight * 0.3f
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
        ) {
            PageTitle(
                "Candidate Comparison",
                "Select two or more versions and compare runtime, availability, and safety status.",
            )
            if (candidates.isEmpty()) {
                EmptyState(
                    "Nothing to compare",
                    "At least one candidate needs two loaded versions. Open Browse or a candidate detail first.",
                    "Browse SDKs",
                ) {
                    viewModel.navigate(ZephyrRoute.BrowseSdks)
                }
                return@Column
            }
            FlowRow(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = candidateSelectorMaxHeight)
                        .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                candidates.forEach { item ->
                    val active = item.name == activeCandidateName
                    ZephyrToolbarButton(
                        label = item.displayName,
                        detail = item.installedVersions.size.toString(),
                        onClick = { preferredCandidateName = item.name },
                        modifier = Modifier.semantics { this.selected = active },
                        suggested = active,
                    )
                }
            }
            ZephyrPanel(Modifier.fillMaxWidth()) {
                FlowRow(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = versionSelectorMaxHeight)
                            .verticalScroll(rememberScrollState())
                            .padding(metrics.panelPadding),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    versions.forEach { version ->
                        val checked = version.version in selected
                        Row(
                            modifier =
                                Modifier.toggleable(
                                    value = checked,
                                    role = Role.Checkbox,
                                    onValueChange = { check ->
                                        chosenVersions = if (check) selected + version.version else selected - version.version
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Text(version.version)
                        }
                    }
                }
            }
            if (selected.size < 2) {
                EmptyState(
                    "Select at least two versions",
                    "Comparison remains hidden until two or more versions are selected.",
                    "Select first two",
                ) {
                    chosenVersions = versions.take(2).map { it.version }.toSet()
                }
                return@Column
            }
            val rows =
                remember(candidate, selected, state.protectedVersions) {
                    candidate?.comparisonRows(selected, state.protectedVersions).orEmpty()
                }
            ZephyrPanel(Modifier.fillMaxSize()) {
                BoxWithConstraints(Modifier.fillMaxSize().padding(metrics.panelPadding)) {
                    val compact = maxWidth < 900.dp * zephyrContentScale()
                    Column(Modifier.fillMaxSize()) {
                        if (!compact) {
                            ComparisonTableRow(
                                values = COMPARISON_HEADERS,
                                compact = false,
                                header = true,
                                modifier = Modifier.padding(end = 14.dp),
                            )
                        }
                        ZephyrLazyScrollPane(
                            modifier = Modifier.fillMaxSize(),
                            spacing = 4.dp,
                        ) {
                            items(rows, key = VersionComparisonRow::version) { row ->
                                ComparisonTableRow(
                                    values = remember(row) { row.cells() },
                                    compact = compact,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val COMPARISON_HEADERS = listOf("Version", "Vendor", "Installed", "Default", "Available", "Local-only", "Protected")

@Composable
private fun ComparisonTableRow(
    values: List<String>,
    compact: Boolean,
    header: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (compact) {
        if (!header) {
            Column(
                modifier = modifier.fillMaxWidth().padding(vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(values.first(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    values.drop(1).forEachIndexed { index, value ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                COMPARISON_HEADERS[index + 1],
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(value, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth().padding(vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            values.forEachIndexed { index, value ->
                Text(
                    value,
                    modifier = Modifier.weight(if (index < 2) 1.45f else 1f),
                    style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
                    color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (header || index == 0) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

private fun VersionComparisonRow.cells(): List<String> =
    listOf(
        version,
        vendor,
        installed.yesNo(),
        default.yesNo(),
        available.yesNo(),
        localOnly.yesNo(),
        protected.yesNo(),
    )

private fun Boolean.yesNo(): String = if (this) "Yes" else "No"
