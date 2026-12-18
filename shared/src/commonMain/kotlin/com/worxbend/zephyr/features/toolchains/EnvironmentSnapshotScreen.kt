package com.worxbend.zephyr.features.toolchains

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.worxbend.zephyr.InlineFeedbackTone
import com.worxbend.zephyr.LocalAppServices
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.PanelHeading
import com.worxbend.zephyr.StatusTone
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrMetricTile
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.data.SnapshotCandidateDiff
import com.worxbend.zephyr.data.diffEnvironmentSnapshots
import com.worxbend.zephyr.data.planSnapshotRestore
import com.worxbend.zephyr.desiredStateFromSnapshotOrNull
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.viewmodel.ZephyrUiState

@Composable
internal fun EnvironmentSnapshotScreen(
    state: ZephyrUiState.Ready,
    onReviewRestore: (List<PlannedSdkmanCommand>) -> Unit,
    onBrowse: () -> Unit,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val presenter =
        remember(services) {
            EnvironmentSnapshotPresenter(
                service = services.environmentSnapshotService,
                parentScope = scope,
                initialCandidates = state.candidates,
            )
        }
    DisposableEffect(presenter) { onDispose(presenter::close) }
    val lastSyncedCandidates = remember(presenter) { LastSyncedCandidates(state.candidates) }
    LaunchedEffect(presenter, state.candidates) {
        if (lastSyncedCandidates.value != state.candidates) {
            lastSyncedCandidates.value = state.candidates
            presenter.updateCandidates(state.candidates)
        }
    }
    val workflow by presenter.state.collectAsState()
    val current = workflow.current
    val baseline = workflow.baseline
    val restoreSnapshot = workflow.restoreSnapshot
    val choosingSnapshot = workflow.choosing
    val exporting = workflow.exporting
    val busy = choosingSnapshot || exporting
    val message = workflow.message
    val error = workflow.error
    val changes =
        remember(baseline, current) {
            baseline?.let { diffEnvironmentSnapshots(it, current) }.orEmpty()
        }
    val changesByCandidate = remember(changes) { changes.associateBy { it.candidate } }
    // Candidates present in the baseline but no longer installed have no current card to carry their diff.
    val removedChanges =
        remember(changes, current.candidates) {
            val currentCandidateNames = current.candidates.mapTo(hashSetOf()) { it.candidate }
            changes.filter { it.candidate !in currentCandidateNames }
        }
    val restorePlan =
        remember(restoreSnapshot, state.candidates) {
            restoreSnapshot?.let { planSnapshotRestore(it, state.candidates) }.orEmpty()
        }
    val lastRun = remember(restorePlan, state.snapshotRestoreProgress) { restoreRunFor(restorePlan, state.snapshotRestoreProgress) }
    val importedDesiredState =
        remember(restoreSnapshot) {
            restoreSnapshot?.let(::desiredStateFromSnapshotOrNull)
        }
    val currentDesiredState =
        remember(current) {
            desiredStateFromSnapshotOrNull(current)
        }
    val versionCount = remember(current.candidates) { current.candidates.sumOf { it.installedVersions.size } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val restorePlanMaxHeight = maxHeight * 0.25f
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing * 2),
        ) {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    PageTitle(
                        "Environment Snapshot",
                        "Capture installed SDKMAN versions and persisted defaults in a deterministic, portable file.",
                    )
                },
            ) {
                ZephyrToolbarButton(
                    label = if (choosingSnapshot) "Choosing…" else "Import restore…",
                    onClick = { presenter.importRestore() },
                    enabled = !busy && !state.isRefreshing,
                )
                ZephyrToolbarButton(
                    label =
                        when {
                            restoreSnapshot == null -> {
                                "Review restore"
                            }

                            restorePlan.isEmpty() -> {
                                "Already restored"
                            }

                            lastRun?.any { it.status.isFinished && it.status != BatchItemStatus.Succeeded } == true -> {
                                "Resume ${restorePlan.size} step(s)"
                            }

                            else -> {
                                "Restore ${restorePlan.size} step(s)"
                            }
                        },
                    onClick = {
                        onReviewRestore(restorePlan)
                    },
                    enabled = restorePlan.isNotEmpty() && !state.isRefreshing,
                )
                ZephyrToolbarButton(
                    label = "Capture baseline",
                    onClick = { presenter.captureBaseline() },
                    enabled = current.candidates.isNotEmpty(),
                )
                ZephyrToolbarButton(
                    label = if (exporting) "Exporting…" else "Export snapshot",
                    onClick = { presenter.export() },
                    enabled = !busy && current.candidates.isNotEmpty(),
                )
            }
            message?.let { InlineFeedbackText(message = it, tone = InlineFeedbackTone.Accent) }
            error?.let { InlineFeedbackText(message = it, isError = true) }
            restoreSnapshot?.let {
                ZephyrPanel(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        PanelHeading(
                            "Restore preview",
                            if (restorePlan.isEmpty()) {
                                "This environment already matches every version and default in the imported snapshot."
                            } else {
                                "${restorePlan.count { command -> command.action == SdkmanCommandAction.Install }} install(s) and " +
                                    "${restorePlan.count { command -> command.action == SdkmanCommandAction.SetDefault }} default change(s)"
                            },
                        )
                        if (restorePlan.isNotEmpty()) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = restorePlanMaxHeight)
                                        .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                restorePlan.forEach { command ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Badge(command.action.label, BadgeTone.Primary)
                                        Text(
                                            "${command.candidate} ${command.version}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                        lastRun?.let { run ->
                            InlineFeedbackText(
                                message =
                                    "Last run: " +
                                        run
                                            .groupingBy { progress -> progress.status }
                                            .eachCount()
                                            .entries
                                            .sortedBy { entry -> entry.key.ordinal }
                                            .joinToString { entry -> "${entry.value} ${entry.key.label.lowercase()}" },
                                tone = InlineFeedbackTone.Neutral,
                            )
                        }
                        ZephyrToolbarButton(
                            "Use imported as desired",
                            enabled = importedDesiredState != null,
                            onClick = {
                                val desired = importedDesiredState ?: return@ZephyrToolbarButton
                                onSettingsChange { settings ->
                                    settings.copy(desiredToolchainState = desired)
                                }
                                presenter.message("Imported snapshot is now the desired state.")
                            },
                        )
                    }
                }
            }
            if (current.candidates.isEmpty() && changes.isEmpty()) {
                EmptyState(
                    NOTHING_TO_CAPTURE_TITLE,
                    NOTHING_TO_CAPTURE_TEXT,
                    "Browse SDKs",
                ) {
                    onBrowse()
                }
                return@Column
            }
            ZephyrLazyScrollPane(
                modifier = Modifier.fillMaxSize(),
                spacing = metrics.spacing,
            ) {
                item(key = "snapshot-metrics") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(metrics.spacing),
                    ) {
                        ZephyrMetricTile(
                            label = "Candidates",
                            value = current.candidates.size.toString(),
                            detail = "with installed versions or defaults",
                            tone = StatusTone.Accent,
                            modifier = Modifier.weight(1f),
                        )
                        ZephyrMetricTile(
                            label = "Installed versions",
                            value = versionCount.toString(),
                            detail = "included in export",
                            tone = StatusTone.Success,
                            modifier = Modifier.weight(1f),
                        )
                        ZephyrMetricTile(
                            label = "Baseline diff",
                            value = if (baseline == null) "Not captured" else "${changes.size} changed",
                            detail =
                                if (baseline == null) {
                                    "Capture to compare during this session"
                                } else {
                                    "stable candidate-level comparison"
                                },
                            tone = if (changes.isEmpty()) StatusTone.Success else StatusTone.Warning,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (current.candidates.isEmpty()) {
                    // Everything captured in the baseline was removed: keep the diff visible below this notice.
                    item(key = "empty-environment") {
                        ZephyrPanel(Modifier.fillMaxWidth()) {
                            ZephyrRecordLayout(
                                modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                                content = { PanelHeading(NOTHING_TO_CAPTURE_TITLE, NOTHING_TO_CAPTURE_TEXT) },
                            ) {
                                ZephyrToolbarButton("Browse SDKs", onClick = onBrowse)
                            }
                        }
                    }
                } else {
                    item(key = "desired-state-baseline") {
                        ZephyrPanel(Modifier.fillMaxWidth()) {
                            ZephyrRecordLayout(
                                modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                                content = {
                                    Column {
                                        Text("Desired-state baseline", fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "Persist this snapshot’s candidate/version identifiers without retaining a source file path.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                            ) {
                                ZephyrToolbarButton(
                                    "Use current as desired",
                                    enabled = currentDesiredState != null,
                                    onClick = {
                                        val desired = currentDesiredState ?: return@ZephyrToolbarButton
                                        onSettingsChange { settings ->
                                            settings.copy(desiredToolchainState = desired)
                                        }
                                        presenter.message("Current environment is now the desired state.")
                                    },
                                )
                            }
                        }
                    }
                }
                items(current.candidates, key = { it.candidate }) { candidate ->
                    val change = changesByCandidate[candidate.candidate]
                    ZephyrPanel(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ZephyrRecordLayout(
                                modifier = Modifier.fillMaxWidth(),
                                content = {
                                    Column {
                                        Text(displayNameFor(candidate.candidate), fontWeight = FontWeight.SemiBold)
                                        Text(
                                            candidate.candidate,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                            ) {
                                candidate.defaultVersion?.let { Badge("Default $it", BadgeTone.Primary) }
                                Badge("${candidate.installedVersions.size} installed", BadgeTone.Success)
                            }
                            Text(
                                candidate.installedVersions.joinToString("  •  "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            change?.let {
                                Text(
                                    it.summary(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                        }
                    }
                }
                items(removedChanges, key = { "removed:${it.candidate}" }) { change ->
                    RemovedCandidateCard(change)
                }
            }
        }
    }
}

@Composable
private fun RemovedCandidateCard(change: SnapshotCandidateDiff) {
    val metrics = LocalZephyrMetrics.current
    ZephyrPanel(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(metrics.panelPadding),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    Column {
                        Text(displayNameFor(change.candidate), fontWeight = FontWeight.SemiBold)
                        Text(
                            change.candidate,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            ) {
                Badge("Removed since baseline", BadgeTone.Warning)
            }
            Text(
                change.summary(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

/** "default 21 → none • removed 17, 21" style summary of one candidate's baseline diff. */
private fun SnapshotCandidateDiff.summary(): String =
    buildList {
        if (previousDefault != currentDefault) add("default ${previousDefault ?: "none"} → ${currentDefault ?: "none"}")
        if (addedVersions.isNotEmpty()) add("added ${addedVersions.joinToString()}")
        if (removedVersions.isNotEmpty()) add("removed ${removedVersions.joinToString()}")
    }.joinToString(" • ")

private const val NOTHING_TO_CAPTURE_TITLE = "Nothing to capture"
private const val NOTHING_TO_CAPTURE_TEXT = "Install a JDK or SDK with SDKMAN, then return to create an environment snapshot."

private class LastSyncedCandidates(
    var value: List<Candidate>,
)
