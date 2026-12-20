package com.worxbend.zephyr

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.currentEpochMillis
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.RecoveryAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.features.catalog.BrowseScreen
import com.worxbend.zephyr.features.catalog.CandidateComparisonScreen
import com.worxbend.zephyr.features.catalog.CandidateDetailScreen
import com.worxbend.zephyr.features.catalog.CatalogActions
import com.worxbend.zephyr.features.catalog.InstalledJdkScreen
import com.worxbend.zephyr.features.catalog.InstalledSdksScreen
import com.worxbend.zephyr.features.maintenance.BatchUninstallScreen
import com.worxbend.zephyr.features.maintenance.LocalOnlyScreen
import com.worxbend.zephyr.features.maintenance.StorageCenterScreen
import com.worxbend.zephyr.features.settings.SettingsScreen
import com.worxbend.zephyr.features.tasks.OperationHistoryScreen
import com.worxbend.zephyr.features.toolchains.EnvironmentSnapshotScreen
import com.worxbend.zephyr.features.toolchains.ProjectToolchainExportScreen
import com.worxbend.zephyr.features.toolchains.ProjectToolchainImportScreen
import com.worxbend.zephyr.features.toolchains.ProjectWorkspacesScreen
import com.worxbend.zephyr.features.toolchains.ToolchainProfilesScreen
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.reviewDueLocalOnly
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun Content(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
    settingsSaveStatus: SettingsSaveStatus? = null,
    settingsSaveStatusFlow: StateFlow<SettingsSaveStatus>? = null,
    onRetrySettingsSave: () -> Unit = {},
) {
    val metrics = LocalZephyrMetrics.current
    val catalogActions =
        remember(viewModel) {
            CatalogActions(viewModel::requestTransaction, viewModel::setVersionProtected)
        }
    Box(Modifier.fillMaxSize().padding(metrics.pagePadding), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 1280.dp).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            when (val route = state.route) {
                ZephyrRoute.Overview -> {
                    OverviewScreen(state, viewModel, settings, onSettingsChange)
                }

                ZephyrRoute.InstalledJdk -> {
                    InstalledJdkScreen(
                        state,
                        viewModel::navigate,
                        viewModel::setVersionProtected,
                        onClean,
                    )
                }

                ZephyrRoute.InstalledSdks -> {
                    InstalledSdksScreen(
                        state,
                        settings,
                        onSettingsChange,
                        viewModel::navigate,
                        onClean,
                    )
                }

                ZephyrRoute.BrowseJdks -> {
                    BrowseScreen(
                        state = state,
                        viewModel = viewModel,
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        onClean = onClean,
                        onUninstall = onUninstall,
                    )
                }

                ZephyrRoute.BrowseSdks -> {
                    val sdkCatalog = remember(state.catalog) { state.catalog.filter { it.kind == CandidateKind.Sdk } }
                    BrowseScreen(
                        title = "Browse SDKs",
                        subtitle = state.catalogFreshnessDescription(),
                        items = sdkCatalog,
                        loading = state.isCatalogLoading,
                        favoriteCandidates = settings.favoriteCandidates,
                        viewMode = settings.catalogViewMode,
                        onViewModeChange = { mode ->
                            onSettingsChange { it.copy(catalogViewMode = mode) }
                        },
                        onFavoriteChange = { candidate, favorite ->
                            onSettingsChange {
                                it.copy(
                                    favoriteCandidates = it.favoriteCandidates.updated(candidate, favorite),
                                )
                            }
                        },
                        onOpen = { viewModel.navigate(ZephyrRoute.SdkDetail(it.name)) },
                        onRefresh = { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) },
                    )
                }

                ZephyrRoute.LocalOnly -> {
                    val reviewDueVersions =
                        remember(settings.localOnlyObservations, settings.cleanupGracePeriod) {
                            settings.reviewDueLocalOnly(currentEpochMillis())
                        }
                    LocalOnlyScreen(
                        state = state,
                        cleanupGracePeriod = settings.cleanupGracePeriod,
                        reviewDueVersions = reviewDueVersions,
                        onNavigate = viewModel::navigate,
                        onScan = viewModel::scanLocalOnly,
                        onRetryFailed = viewModel::retryFailedLocalOnlyReads,
                        onClean = onClean,
                    )
                }

                ZephyrRoute.Storage -> {
                    StorageCenterScreen(state, viewModel)
                }

                ZephyrRoute.UpdateCenter -> {
                    UpdateCenterScreen(state, viewModel)
                }

                ZephyrRoute.BatchUninstall -> {
                    BatchUninstallScreen(state, viewModel)
                }

                ZephyrRoute.Profiles -> {
                    ToolchainProfilesScreen(state, viewModel, settings, onSettingsChange)
                }

                ZephyrRoute.ProjectWorkspaces -> {
                    ProjectWorkspacesScreen(
                        state,
                        { targets ->
                            val validTargets = sanitizedBatchInstallTargets(targets)
                            if (validTargets.isNotEmpty()) {
                                viewModel.requestTransaction(SdkmanTransaction.BatchInstall(validTargets))
                            }
                        },
                        settings,
                        onSettingsChange,
                    )
                }

                ZephyrRoute.ProjectImport -> {
                    ProjectToolchainImportScreen(state)
                }

                ZephyrRoute.ProjectExport -> {
                    ProjectToolchainExportScreen(state, { viewModel.navigate(ZephyrRoute.BrowseSdks) })
                }

                ZephyrRoute.EnvironmentSnapshot -> {
                    EnvironmentSnapshotScreen(state, {
                        viewModel.requestTransaction(SdkmanTransaction.SnapshotRestore(it))
                    }, { viewModel.navigate(ZephyrRoute.BrowseSdks) }, onSettingsChange)
                }

                ZephyrRoute.Comparison -> {
                    CandidateComparisonScreen(state, viewModel)
                }

                ZephyrRoute.Diagnostics -> {
                    DiagnosticsScreen(
                        state,
                        viewModel::refreshConnectivity,
                        viewModel::refreshIntegrity,
                        viewModel::exportDiagnostics,
                    )
                }

                ZephyrRoute.History -> {
                    OperationHistoryScreen(
                        state,
                        viewModel::exportJournal,
                        { viewModel.navigate(ZephyrRoute.UpdateCenter) },
                        { entry, action ->
                            when (action) {
                                RecoveryAction.Retry -> {
                                    if (entry.transaction is SdkmanTransaction.CleanLocalOnly) {
                                        viewModel.retryTransaction(entry.transaction)
                                    } else {
                                        viewModel.requestResumeOperation(entry.id)
                                    }
                                }

                                RecoveryAction.RefreshInstalled -> {
                                    viewModel.refreshInstalled()
                                }

                                RecoveryAction.RefreshMetadata -> {
                                    viewModel.requestTransaction(
                                        SdkmanTransaction.RefreshMetadata,
                                    )
                                }

                                RecoveryAction.ScanLocalOnly -> {
                                    viewModel.scanLocalOnly()
                                }

                                RecoveryAction.OpenDiagnostics -> {
                                    viewModel.navigate(ZephyrRoute.Diagnostics)
                                }
                            }
                        },
                        viewModel::requestResumeOperation,
                        onRetryLedgerSave = viewModel::retryOperationLedgerSave,
                    )
                }

                ZephyrRoute.Settings -> {
                    SettingsRouteContent(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        settingsSaveStatus = settingsSaveStatus,
                        settingsSaveStatusFlow = settingsSaveStatusFlow,
                        onRetrySettingsSave = onRetrySettingsSave,
                    )
                }

                ZephyrRoute.About -> {
                    AboutScreen(state)
                }

                is ZephyrRoute.JdkDetail -> {
                    CandidateDetailScreen(
                        state,
                        route.candidate,
                        true,
                        catalogActions,
                        onClean,
                        onUninstall,
                    )
                }

                is ZephyrRoute.SdkDetail -> {
                    CandidateDetailScreen(
                        state,
                        route.candidate,
                        false,
                        catalogActions,
                        onClean,
                        onUninstall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsRouteContent(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    settingsSaveStatus: SettingsSaveStatus?,
    settingsSaveStatusFlow: StateFlow<SettingsSaveStatus>?,
    onRetrySettingsSave: () -> Unit,
) {
    val resolvedSaveStatus = settingsSaveStatusFlow?.collectAsState()?.value ?: settingsSaveStatus
    SettingsScreen(settings, onSettingsChange, resolvedSaveStatus, onRetrySettingsSave)
}

internal fun ZephyrUiState.Ready.catalogFreshnessDescription(): String =
    catalogCachedAtEpochMillis
        ?.takeIf { catalogIsCached }
        ?.let { "Cached metadata (${candidateCacheAgeLabel(it, currentEpochMillis())}). Refresh to check upstream." }
        ?: if (isCatalogLoading) "Refreshing SDKMAN metadata." else "Live SDKMAN metadata."
