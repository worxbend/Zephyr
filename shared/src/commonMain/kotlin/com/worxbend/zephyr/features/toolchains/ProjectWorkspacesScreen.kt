package com.worxbend.zephyr.features.toolchains

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.InlineFeedbackText
import com.worxbend.zephyr.LocalAppServices
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.ProjectTargetDiff
import com.worxbend.zephyr.ProjectTargetStatus
import com.worxbend.zephyr.ProjectWorkspaceStatus
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.compareProjectToolchainByState
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.projectWorkspaceStatus
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.viewmodel.ZephyrUiState

@Composable
internal fun ProjectWorkspacesScreen(
    state: ZephyrUiState.Ready,
    onReviewMissing: (List<InstallTarget>) -> Unit,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val presenter = remember(services) { ProjectWorkspacesPresenter(services.projectToolchainService, services.terminalLauncher, scope) }
    DisposableEffect(presenter) { onDispose(presenter::close) }
    val workflow by presenter.state.collectAsState()
    val documents = workflow.documents
    val errors = workflow.errors
    val launchMessages = workflow.launchMessages
    val failedLaunchKeys = workflow.failedLaunchKeys
    val launchingKeys = workflow.launchingKeys
    val loading = workflow.loading
    val pinning = workflow.pinning
    val installedByName = remember(state.candidates) { state.candidates.installedStateByName() }
    LaunchedEffect(presenter, settings.projectWorkspaces) { presenter.refresh(settings.projectWorkspaces) }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
    ) {
        ZephyrRecordLayout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                PageTitle(
                    "Project Workspaces",
                    "Pin local .sdkmanrc projects and open terminals scoped to their directory and complete toolchain.",
                )
            },
        ) {
            ZephyrToolbarButton(
                label = if (loading) "Refreshing…" else "Refresh",
                onClick = { presenter.refresh(settings.projectWorkspaces) },
                enabled = !loading && !pinning,
            )
            ZephyrToolbarButton(
                label = if (pinning) "Choosing…" else "Pin .sdkmanrc",
                onClick = { presenter.pin(onSettingsChange) },
                enabled = !pinning && !loading,
            )
        }
        launchMessages[PIN_WORKSPACE_MESSAGE_KEY]?.let {
            InlineFeedbackText(
                message = it,
                isError = PIN_WORKSPACE_MESSAGE_KEY in failedLaunchKeys,
            )
        }
        if (settings.projectWorkspaces.isEmpty()) {
            EmptyState(
                title = "No project workspaces pinned",
                text = "Pin a real project .sdkmanrc. Its machine-local path stays out of portable preference exports.",
                action = "Pin .sdkmanrc",
                onAction = { presenter.pin(onSettingsChange) },
                actionEnabled = !loading,
                actionBusy = pinning,
            )
            return@Column
        }
        ZephyrLazyScrollPane(
            modifier = Modifier.fillMaxSize(),
            spacing = metrics.spacing,
        ) {
            itemsIndexed(
                settings.projectWorkspaces,
                key = { index, ref -> "$index:${ref.sdkmanRcPath}" },
            ) { _, reference ->
                val document = documents[reference.sdkmanRcPath]
                val error = errors[reference.sdkmanRcPath]
                val comparison =
                    remember(document, installedByName) {
                        val diff = document?.let { compareProjectToolchainByState(it.targets, installedByName) }.orEmpty()
                        WorkspaceComparison(
                            diff = diff,
                            status = projectWorkspaceStatus(diff),
                            missing =
                                diff
                                    .asSequence()
                                    .filter { it.status == ProjectTargetStatus.Install }
                                    .map(ProjectTargetDiff::target)
                                    .distinct()
                                    .toList(),
                            hasInvalidTargets = diff.any { it.status == ProjectTargetStatus.Invalid },
                        )
                    }
                val diff = comparison.diff
                val status = comparison.status
                val missing = comparison.missing
                val launching = reference.sdkmanRcPath in launchingKeys
                ZephyrPanel(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        ZephyrRecordLayout(
                            modifier = Modifier.fillMaxWidth(),
                            content = {
                                Column {
                                    Text(
                                        document?.reference?.displayName ?: reference.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        when {
                                            error != null -> {
                                                "Workspace unavailable"
                                            }

                                            document == null -> {
                                                "Loading local .sdkmanrc"
                                            }

                                            status == ProjectWorkspaceStatus.Empty -> {
                                                "No valid targets"
                                            }

                                            status == ProjectWorkspaceStatus.Invalid -> {
                                                "Contains invalid target identifiers and cannot be launched."
                                            }

                                            status == ProjectWorkspaceStatus.DefaultsDiffer -> {
                                                "All versions are installed; global defaults differ and will remain unchanged."
                                            }

                                            status == ProjectWorkspaceStatus.Ready -> {
                                                "Every target is installed and already matches the persisted defaults."
                                            }

                                            else -> {
                                                "${missing.size} target(s) must be installed before launch."
                                            }
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                        ) {
                            if (document != null && document.targets.isNotEmpty()) {
                                Badge(
                                    status.label,
                                    when (status) {
                                        ProjectWorkspaceStatus.Empty -> BadgeTone.Neutral
                                        ProjectWorkspaceStatus.Ready -> BadgeTone.Success
                                        ProjectWorkspaceStatus.DefaultsDiffer -> BadgeTone.Primary
                                        ProjectWorkspaceStatus.Missing -> BadgeTone.Warning
                                        ProjectWorkspaceStatus.Invalid -> BadgeTone.Error
                                    },
                                )
                            }
                            ZephyrToolbarButton(
                                "Remove",
                                // A removal while the chooser is open would race the pin's own settings change.
                                enabled = !pinning,
                                onClick = {
                                    onSettingsChange {
                                        it.copy(
                                            projectWorkspaces =
                                                it.projectWorkspaces.filterNot { workspace ->
                                                    workspace.sdkmanRcPath == reference.sdkmanRcPath
                                                },
                                        )
                                    }
                                },
                            )
                        }
                        error?.let { InlineFeedbackText(message = it, isError = true) }
                        document?.let { workspace ->
                            if (workspace.warnings.isNotEmpty()) {
                                Text(
                                    "${workspace.warnings.size} invalid line(s) were ignored; only validated targets are used.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                diff.forEach { item ->
                                    Badge(
                                        "${item.target.candidate} ${item.target.version}",
                                        item.status.badgeTone(),
                                    )
                                }
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (missing.isNotEmpty()) {
                                    ZephyrToolbarButton(
                                        "Review missing (${missing.size})",
                                        onClick = {
                                            onReviewMissing(missing)
                                        },
                                    )
                                }
                                ZephyrToolbarButton(
                                    label = if (launching) "Opening…" else "Open scoped terminal",
                                    enabled =
                                        !launching &&
                                            !comparison.hasInvalidTargets &&
                                            missing.isEmpty() &&
                                            workspace.targets.isNotEmpty() &&
                                            !state.sdkmanStatus.home.isNullOrBlank(),
                                    onClick = { presenter.launch(state.sdkmanStatus.home.orEmpty(), workspace) },
                                )
                                launchMessages[reference.sdkmanRcPath]?.let { message ->
                                    InlineFeedbackText(
                                        message = message,
                                        isError = reference.sdkmanRcPath in failedLaunchKeys,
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

private const val PIN_WORKSPACE_MESSAGE_KEY = ProjectWorkspacesPresenter.PIN_WORKSPACE_MESSAGE_KEY

private data class WorkspaceComparison(
    val diff: List<ProjectTargetDiff>,
    val status: ProjectWorkspaceStatus,
    val missing: List<InstallTarget>,
    val hasInvalidTargets: Boolean,
)
