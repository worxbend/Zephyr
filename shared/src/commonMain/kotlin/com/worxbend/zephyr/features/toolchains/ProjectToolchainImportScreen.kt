package com.worxbend.zephyr.features.toolchains

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.InlineFeedbackText
import com.worxbend.zephyr.LocalAppServices
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.PanelHeading
import com.worxbend.zephyr.ProjectTargetStatus
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.compareProjectToolchainByState
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.viewmodel.ZephyrUiState

@Composable
internal fun ProjectToolchainImportScreen(state: ZephyrUiState.Ready) {
    val metrics = LocalZephyrMetrics.current
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val presenter = remember(services) { ProjectToolchainPresenter(services.projectToolchainService, scope) }
    DisposableEffect(presenter) { onDispose(presenter::close) }
    val workflow by presenter.state.collectAsState()
    val document = workflow.document
    val loading = workflow.busy
    val error = workflow.error
    val installedByName = remember(state.candidates) { state.candidates.installedStateByName() }
    val displayNameByCandidate = remember(state.candidates) { state.candidates.associate { it.name to it.displayName } }
    val diff =
        remember(document, installedByName) {
            document?.let { compareProjectToolchainByState(it.targets, installedByName) }.orEmpty()
        }
    val chooseDocument: () -> Unit = presenter::chooseDocument
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val warningsMaxHeight = maxHeight * 0.28f
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
        ) {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    PageTitle(
                        "Project Toolchain Import",
                        "Read a project .sdkmanrc and review its required local changes without modifying SDKMAN.",
                    )
                },
            ) {
                ZephyrToolbarButton(
                    label = if (loading) "Choosing…" else "Choose .sdkmanrc",
                    onClick = chooseDocument,
                    enabled = !loading,
                )
            }
            error?.let { InlineFeedbackText(message = it, isError = true) }
            val current = document
            if (current == null) {
                EmptyState(
                    title = "Choose a project toolchain",
                    text = "Zephyr reads candidate=version entries locally and shows a reviewable diff.",
                    action = "Choose .sdkmanrc",
                    onAction = chooseDocument,
                    actionBusy = loading,
                )
                return@Column
            }
            ZephyrPanel(Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding)) {
                    Text(current.fileName, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${current.targets.size} target(s) • ${current.warnings.size} warning(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (current.warnings.isNotEmpty()) {
                ZephyrPanel(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PanelHeading("Parser warnings", "Ignored lines do not enter the review")
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = warningsMaxHeight)
                                    .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            current.warnings.forEach { warning ->
                                Text("• $warning", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            if (diff.isEmpty()) {
                EmptyState(
                    title = "No valid targets",
                    text = "The selected file contains no valid candidate=version entries.",
                    action = "Choose another file",
                    onAction = chooseDocument,
                    actionBusy = loading,
                )
            } else {
                ZephyrLazyScrollPane(
                    modifier = Modifier.fillMaxSize(),
                    spacing = metrics.spacing,
                ) {
                    itemsIndexed(
                        diff,
                        key = { index, item -> "$index:${item.target.candidate}:${item.target.version}" },
                    ) { _, item ->
                        ZephyrPanel(Modifier.fillMaxWidth()) {
                            ZephyrRecordLayout(
                                modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                                content = {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            "${item.target.candidate} ${item.target.version}",
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            if (item.status == ProjectTargetStatus.Invalid) {
                                                "Invalid SDKMAN target identifier"
                                            } else {
                                                displayNameByCandidate[item.target.candidate]
                                                    ?: displayNameFor(item.target.candidate)
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                            ) {
                                Badge(
                                    item.status.label,
                                    item.status.badgeTone(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
