package com.worxbend.zephyr.features.toolchains

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.InlineFeedbackText
import com.worxbend.zephyr.InlineFeedbackTone
import com.worxbend.zephyr.LocalAppServices
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.viewmodel.ZephyrUiState

@Composable
internal fun ProjectToolchainExportScreen(
    state: ZephyrUiState.Ready,
    onBrowse: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val presenter = remember(services) { ProjectToolchainPresenter(services.projectToolchainService, scope) }
    DisposableEffect(presenter) { onDispose(presenter::close) }
    val workflow by presenter.state.collectAsState()
    val defaults =
        remember(state.candidates) {
            state.candidates.mapNotNull { candidate ->
                candidate.defaultVersion?.let { version ->
                    ExportableDefault(
                        candidate = candidate.name,
                        displayName = candidate.displayName,
                        target = InstallTarget(candidate.name, version),
                    )
                }
            }
        }
    val defaultIds = remember(defaults) { defaults.mapTo(linkedSetOf(), ExportableDefault::candidate) }
    var excluded by remember { mutableStateOf(emptySet<String>()) }
    val selected = remember(defaultIds, excluded) { defaultIds - excluded }
    val exporting = workflow.busy
    val message = workflow.message
    val error = workflow.error

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
    ) {
        ZephyrRecordLayout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                PageTitle(
                    "Project Toolchain Export",
                    "Choose persisted defaults and generate a deterministic .sdkmanrc for a project.",
                )
            },
        ) {
            ZephyrToolbarButton(
                label = if (exporting) "Exporting…" else "Export selected (${selected.size})",
                onClick = { presenter.export(defaults.filter { it.candidate in selected }.map(ExportableDefault::target)) },
                enabled = !exporting && selected.isNotEmpty(),
            )
        }
        message?.let { InlineFeedbackText(message = it, tone = InlineFeedbackTone.Accent) }
        error?.let { InlineFeedbackText(message = it, isError = true) }
        if (defaults.isEmpty()) {
            EmptyState(
                "No defaults to export",
                "Set a persisted default for at least one installed candidate first.",
                "Browse SDKs",
            ) {
                onBrowse()
            }
            return@Column
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            ZephyrToolbarButton(
                label = if (selected.size == defaults.size) "Clear selection" else "Select all",
                onClick = {
                    excluded = if (selected.size == defaults.size) defaultIds else emptySet()
                },
            )
            Text(
                "Existing files require an explicit overwrite confirmation.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ZephyrLazyScrollPane(
            modifier = Modifier.fillMaxSize(),
            spacing = metrics.spacing,
        ) {
            items(defaults, key = ExportableDefault::candidate) { item ->
                ZephyrPanel(Modifier.fillMaxWidth()) {
                    ZephyrRecordLayout(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        content = {
                            val checked = item.candidate in selected
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth().toggleable(
                                        value = checked,
                                        role = Role.Checkbox,
                                        onValueChange = { check ->
                                            excluded = if (check) excluded - item.candidate else excluded + item.candidate
                                        },
                                    ),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Column(Modifier.weight(1f)) {
                                    Text(item.displayName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${item.target.candidate}=${item.target.version}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                    ) {
                        Badge("Persisted default", BadgeTone.Primary)
                    }
                }
            }
        }
    }
}

private data class ExportableDefault(
    val candidate: String,
    val displayName: String,
    val target: InstallTarget,
)
