package com.worxbend.zephyr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.actions.ZephyrAction
import com.worxbend.zephyr.actions.ZephyrActionHandler
import com.worxbend.zephyr.actions.ZephyrActionIds
import com.worxbend.zephyr.actions.resolveAction
import com.worxbend.zephyr.data.currentEpochMillis
import com.worxbend.zephyr.data.formatLocalTimestamp
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.copyableCommand
import com.worxbend.zephyr.domain.formatByteSize
import com.worxbend.zephyr.domain.requiresNetwork
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.MAX_NAVIGATION_WIDTH_DP
import com.worxbend.zephyr.settings.MIN_NAVIGATION_WIDTH_DP
import com.worxbend.zephyr.settings.MetadataRefreshSchedule
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.normalizedNavigationWidth
import com.worxbend.zephyr.settings.recordRecentCandidate
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

internal val LocalSidebarRecompositionObserver = staticCompositionLocalOf<(() -> Unit)?> { null }

internal fun zephyrActionHandler(viewModel: ZephyrViewModel): ZephyrActionHandler =
    ZephyrActionHandler { request ->
        val action = request.resolveAction() ?: return@ZephyrActionHandler false
        when (action) {
            ZephyrAction.RefreshInstalled -> viewModel.refreshInstalled()
            ZephyrAction.ScanLocalOnly -> viewModel.scanLocalOnly()
            ZephyrAction.RefreshConnectivity -> viewModel.refreshConnectivity()
            ZephyrAction.RunDiagnostics -> viewModel.refreshConnectivity()
            ZephyrAction.RefreshMetadata -> viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata)
            ZephyrAction.CheckSdkmanUpdates -> viewModel.requestTransaction(SdkmanTransaction.SelfUpdate)
        }
        true
    }

private val COLLAPSIBLE_NAVIGATION_TASKS =
    setOf(
        NavigationTask.Installed,
        NavigationTask.Discover,
        NavigationTask.Projects,
        NavigationTask.Storage,
        NavigationTask.Activity,
    )

@Immutable
internal data class WorkbenchToolbarModel(
    val title: String,
    val subtitle: String,
    val canGoBack: Boolean,
    val unreadActivityCount: Int,
    val networkLabel: String,
    val metadataLabel: String,
    val updateLabel: String,
    val busy: Boolean,
    val connectivityChecking: Boolean,
)

@Immutable
internal data class WorkbenchSidebarModel(
    val route: ZephyrRoute,
    val installedCandidates: Int,
    val installedSdks: Int,
    val installedJdkVersions: Int?,
    val localOnlyCount: Int,
    val availableUpdatesCount: Int,
    val operationJournalCount: Int,
)

@Immutable
internal data class LocalOnlyAuditStatusModel(
    val summary: String,
    val accessibilityDescription: String,
    val hasFailures: Boolean,
    val canRetryFailed: Boolean,
)

@Immutable
internal data class WorkbenchStatusBarModel(
    val busyLabel: String?,
    val localOnlyAudit: LocalOnlyAuditStatusModel?,
    val connectivityState: ConnectivityState,
    val candidateCount: Int,
    val jdkSubtitle: String,
    val catalogCachedAtEpochMillis: Long?,
    val retryLabel: String?,
    val sdkmanHome: String,
    val sdkmanVersionLabel: String,
)

private fun Modifier.isolateBackgroundFocus(overlayOpen: Boolean): Modifier =
    if (overlayOpen) {
        focusProperties {
            canFocus = false
            onEnter = { cancelFocusChange() }
        }.focusGroup()
    } else {
        this
    }

@Composable
internal fun ZephyrScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
    settingsSaveStatus: SettingsSaveStatus? = null,
    settingsSaveStatusFlow: StateFlow<SettingsSaveStatus>? = null,
    onRetrySettingsSave: () -> Unit = {},
) {
    val metrics = LocalZephyrMetrics.current
    val defaultNavigationWidth = metrics.navigationWidth.value
    val resolvedNavigationWidth =
        settings.navigationWidthDp
            .normalizedNavigationWidth()
            .takeIf { it > 0 }
            ?.toFloat()
            ?: defaultNavigationWidth
    var navigationWidth by remember { mutableFloatStateOf(resolvedNavigationWidth) }
    LaunchedEffect(resolvedNavigationWidth) {
        navigationWidth = resolvedNavigationWidth
    }
    val sidebarWidthProvider: () -> Dp = remember { { navigationWidth.dp } }
    val drawerWidthProvider: () -> Dp = remember { { 320.dp } }
    val displayDensity = LocalDensity.current.density
    val shellFocusRequester = remember { FocusRequester() }
    var shellHasFocus by remember { mutableStateOf(false) }
    var activeSearchMode by remember { mutableStateOf<SearchOverlayMode?>(null) }
    var navigationOverlayOpen by remember { mutableStateOf(false) }
    val activeCollapsibleTask = navigationTaskFor(state.route)?.takeIf { it in COLLAPSIBLE_NAVIGATION_TASKS }
    var userExpandedTasks by remember { mutableStateOf(emptySet<NavigationTask>()) }
    var collapsedForActiveTask by remember(activeCollapsibleTask) { mutableStateOf(false) }
    // Keep the set instance stable across unrelated recompositions so WorkbenchSidebar can skip.
    val expandedTasks =
        remember(userExpandedTasks, activeCollapsibleTask, collapsedForActiveTask) {
            if (activeCollapsibleTask != null && !collapsedForActiveTask) {
                userExpandedTasks + activeCollapsibleTask
            } else {
                userExpandedTasks
            }
        }
    val onToggleTask: (NavigationTask) -> Unit =
        remember(activeCollapsibleTask) {
            { task ->
                if (task in COLLAPSIBLE_NAVIGATION_TASKS) {
                    val currentlyExpanded =
                        if (task == activeCollapsibleTask) {
                            !collapsedForActiveTask || task in userExpandedTasks
                        } else {
                            task in userExpandedTasks
                        }
                    userExpandedTasks = if (currentlyExpanded) userExpandedTasks - task else userExpandedTasks + task
                    if (task == activeCollapsibleTask) {
                        collapsedForActiveTask = currentlyExpanded
                    }
                }
            }
        }
    val onNavigate: (ZephyrRoute) -> Unit = remember(viewModel) { viewModel::navigate }
    val onDrawerNavigate: (ZephyrRoute) -> Unit =
        remember(viewModel) {
            { route ->
                navigationOverlayOpen = false
                viewModel.navigate(route)
            }
        }
    val onClean: (String, List<String>) -> Unit =
        remember(viewModel) {
            { candidate, versions ->
                viewModel.requestTransaction(SdkmanTransaction.CleanLocalOnly(candidate, versions))
            }
        }
    val onUninstall: (String, String) -> Unit =
        remember(viewModel) {
            { candidate, version ->
                viewModel.requestTransaction(SdkmanTransaction.Uninstall(candidate, version))
            }
        }
    val onRetryFailedLocalOnlyReads: () -> Unit = remember(viewModel) { viewModel::retryFailedLocalOnlyReads }
    val onConfirmTransaction: () -> Unit = remember(viewModel) { { viewModel.confirmTransaction() } }
    val onDismissTransaction: () -> Unit = remember(viewModel) { viewModel::dismissTransaction }
    val onHandleActivityAction: (ActivityAction) -> Unit = remember(viewModel) { viewModel::handleActivityAction }
    val onDismissActivity: (Long) -> Unit = remember(viewModel) { viewModel::dismissActivity }
    val onToggleActivityCenter: () -> Unit = remember(viewModel) { viewModel::toggleActivityCenter }
    val onDismissMessage: (Long) -> Unit =
        remember(viewModel) {
            { eventId ->
                if (eventId == LEGACY_MESSAGE_EVENT_ID) viewModel.clearMessages() else viewModel.dismissActivity(eventId)
            }
        }
    val onToolbarToggleNavigation: () -> Unit = remember { { navigationOverlayOpen = !navigationOverlayOpen } }
    val onToolbarToggleActivity: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.toggleActivityCenter()
            }
        }
    val onToolbarToggleTheme: () -> Unit =
        remember(onToggleTheme) {
            {
                navigationOverlayOpen = false
                onToggleTheme()
            }
        }
    val onToolbarRefresh: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.refreshInstalled()
            }
        }
    val onToolbarRefreshConnectivity: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.refreshConnectivity()
            }
        }
    val onToolbarRefreshMetadata: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata)
            }
        }
    val onToolbarScan: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.scanLocalOnly()
            }
        }
    val onToolbarCheckUpdates: () -> Unit =
        remember(viewModel) {
            {
                navigationOverlayOpen = false
                viewModel.requestTransaction(SdkmanTransaction.SelfUpdate)
            }
        }
    val busyLabel = state.busyLabel()
    val unreadActivityCount = remember(state.activityEvents) { state.activityEvents.count { !it.acknowledged } }
    val toolbarModel =
        WorkbenchToolbarModel(
            title = headerTitle(state),
            subtitle = if (settings.showSdkmanHome) state.sdkmanStatus.home.orEmpty() else sdkmanVersionLabel(state),
            canGoBack = state.previousRoute != null,
            unreadActivityCount = unreadActivityCount,
            networkLabel = state.connectivityStatus.state.label,
            metadataLabel = metadataShortLabel(state.sdkmanStatus.metadataStatus),
            updateLabel = selfUpdateShortLabel(state.sdkmanStatus.selfUpdateStatus),
            busy = busyLabel != null,
            connectivityChecking = state.connectivityStatus.state == ConnectivityState.Checking,
        )
    val sidebarCounts =
        remember(state.candidates) {
            var sdkCount = 0
            var jdkCount = 0
            var jdkVersionCount: Int? = null
            var localOnlyCount = 0
            state.candidates.forEach { candidate ->
                when (candidate.kind) {
                    CandidateKind.Sdk -> {
                        sdkCount++
                    }

                    CandidateKind.Jdk -> {
                        jdkCount++
                        if (jdkVersionCount == null) {
                            jdkVersionCount = candidate.installedVersions.count { it.isInstalled }
                        }
                    }
                }
                localOnlyCount += candidate.localOnlyVersionCount
            }
            SidebarCounts(
                installedCandidates = sdkCount + jdkCount,
                installedSdks = sdkCount,
                installedJdkVersions = jdkVersionCount,
                localOnly = localOnlyCount,
            )
        }
    val availableUpdatesCount =
        remember(state.candidates, state.catalog) {
            availableCandidateUpdates(state.candidates, state.catalog).size
        }
    val sidebarModel =
        WorkbenchSidebarModel(
            route = state.route,
            installedCandidates = sidebarCounts.installedCandidates,
            installedSdks = sidebarCounts.installedSdks,
            installedJdkVersions = sidebarCounts.installedJdkVersions,
            localOnlyCount = sidebarCounts.localOnly,
            availableUpdatesCount = availableUpdatesCount,
            operationJournalCount = state.operationJournal.size,
        )
    val localOnlyAuditModel =
        remember(state.localOnlyScanProgress) {
            state.localOnlyScanProgress?.let { progress ->
                val summary =
                    "${progress.completed}/${progress.total} audited, " +
                        "${progress.trustedFindings.sumOf { it.localOnlyVersionCount }} findings, " +
                        "${progress.failures.size} failures"
                LocalOnlyAuditStatusModel(
                    summary = summary,
                    accessibilityDescription =
                        buildString {
                            append("Local-only audit $summary.")
                            if (progress.activeCandidates.isNotEmpty()) {
                                append(" Active candidates: ${progress.activeCandidates.joinToString()}.")
                            }
                        },
                    hasFailures = progress.failures.isNotEmpty(),
                    canRetryFailed = progress.failures.isNotEmpty() && !progress.running,
                )
            }
        }
    val statusBarModel =
        WorkbenchStatusBarModel(
            busyLabel = busyLabel,
            localOnlyAudit = localOnlyAuditModel,
            connectivityState = state.connectivityStatus.state,
            candidateCount = state.candidates.size,
            jdkSubtitle = jdkSubtitle(state),
            catalogCachedAtEpochMillis = state.catalogCachedAtEpochMillis?.takeIf { state.catalogIsCached },
            retryLabel =
                state.readRetryStatus?.let { retry ->
                    "Retrying ${retry.operation.label} (${retry.nextAttempt}/${retry.maximumAttempts})"
                },
            sdkmanHome = state.sdkmanStatus.home.orEmpty(),
            sdkmanVersionLabel = sdkmanVersionLabel(state),
        )
    val busyOverlayModel = BusyOverlayModel(busyLabel)
    val messageOverlayModel = state.toMessageOverlayModel()
    val actionHandler = remember(viewModel) { zephyrActionHandler(viewModel) }
    val searchAllowed = state.pendingTransaction == null && !state.activityCenterOpen
    val openSearch: (SearchOverlayMode) -> Unit =
        remember(searchAllowed) {
            { mode ->
                if (searchAllowed) {
                    navigationOverlayOpen = false
                    activeSearchMode = mode
                }
            }
        }
    val onToolbarOpenSearch: () -> Unit = remember(openSearch) { { openSearch(SearchOverlayMode.GlobalSearch) } }
    val activateSearchTarget: (GlobalSearchTarget) -> Unit =
        remember(viewModel, actionHandler) {
            { target ->
                activeSearchMode = null
                navigationOverlayOpen = false
                when (target) {
                    is GlobalSearchTarget.Navigate -> viewModel.navigate(target.route)
                    is GlobalSearchTarget.Execute -> actionHandler.handle(target.request)
                }
            }
        }

    LaunchedEffect(state.pendingTransaction != null) {
        if (state.pendingTransaction != null) {
            activeSearchMode = null
        }
    }

    val higherPriorityDialogOpen = state.pendingTransaction != null || activeSearchMode != null
    val modalOverlayOpen = state.activityCenterOpen || higherPriorityDialogOpen
    val overlayOpen = modalOverlayOpen || navigationOverlayOpen
    val onToolbarBack: () -> Unit =
        remember(viewModel, overlayOpen, shellFocusRequester) {
            {
                navigationOverlayOpen = false
                viewModel.goBack()
                if (!overlayOpen) {
                    shellFocusRequester.requestFocus()
                }
            }
        }
    val onMessageDismissedWhileFocused: () -> Unit =
        remember(overlayOpen, shellFocusRequester) {
            {
                if (!overlayOpen) {
                    shellFocusRequester.requestFocus()
                }
            }
        }
    var hadOverlayOpen by remember { mutableStateOf(overlayOpen) }
    LaunchedEffect(Unit) {
        if (!overlayOpen) {
            shellFocusRequester.requestFocus()
        }
    }
    LaunchedEffect(modalOverlayOpen, navigationOverlayOpen) {
        if (modalOverlayOpen && navigationOverlayOpen) {
            navigationOverlayOpen = false
        }
    }
    LaunchedEffect(overlayOpen) {
        if (hadOverlayOpen && !overlayOpen) {
            shellFocusRequester.requestFocus()
        }
        hadOverlayOpen = overlayOpen
    }

    LaunchedEffect(state.route) {
        navigationOverlayOpen = false
        val candidate =
            when (val route = state.route) {
                is ZephyrRoute.JdkDetail -> route.candidate
                is ZephyrRoute.SdkDetail -> route.candidate
                else -> null
            }
        if (candidate != null) {
            onSettingsChange { it.recordRecentCandidate(candidate) }
        }
        if (!overlayOpen && !shellHasFocus) {
            shellFocusRequester.requestFocus()
        }
    }

    state.pendingTransaction?.let { transaction ->
        TransactionPreviewDialog(
            transaction = transaction,
            diskImpact = state.pendingTransactionDiskImpact,
            onConfirm = onConfirmTransaction,
            onDismiss = onDismissTransaction,
        )
    }

    if (state.pendingTransaction == null) {
        activeSearchMode?.let { mode ->
            GlobalSearchDialog(
                state = state,
                mode = mode,
                onDismiss = { activeSearchMode = null },
                onSelect = activateSearchTarget,
                onSwitchMode = { activeSearchMode = it },
            )
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .onPreviewKeyEvent { event ->
                if (modalOverlayOpen) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (navigationOverlayOpen) {
                        navigationOverlayOpen = false
                        true
                    } else {
                        false
                    }
                } else if (
                    event.type != KeyEventType.KeyDown ||
                    event.isAltPressed ||
                    (!event.isCtrlPressed && !event.isMetaPressed)
                ) {
                    false
                } else {
                    val workspaceRoute =
                        event.key.toWorkspaceShortcutKey()?.let { key ->
                            resolveWorkspaceShortcut(
                                key = key,
                                primaryPressed = true,
                                shiftPressed = event.isShiftPressed,
                            )
                        }
                    when {
                        event.key == Key.K && !event.isShiftPressed -> {
                            openSearch(SearchOverlayMode.GlobalSearch)
                            true
                        }

                        event.key == Key.P && event.isShiftPressed -> {
                            openSearch(SearchOverlayMode.CommandPalette)
                            true
                        }

                        workspaceRoute != null -> {
                            activateSearchTarget(GlobalSearchTarget.Navigate(workspaceRoute))
                            true
                        }

                        event.key == Key.R && event.isShiftPressed -> {
                            activateSearchTarget(
                                GlobalSearchTarget.Execute(
                                    com.worxbend.zephyr.actions
                                        .ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED),
                                ),
                            )
                            true
                        }

                        event.key == Key.L && event.isShiftPressed -> {
                            activateSearchTarget(
                                GlobalSearchTarget.Execute(
                                    com.worxbend.zephyr.actions
                                        .ZephyrActionRequest(ZephyrActionIds.SCAN_LOCAL_ONLY),
                                ),
                            )
                            true
                        }

                        else -> {
                            false
                        }
                    }
                }
            }.onFocusChanged { shellHasFocus = it.hasFocus }
            .focusRequester(shellFocusRequester)
            .focusable(enabled = !overlayOpen),
    ) {
        val scaledWidthDp = maxWidth.value / zephyrContentScale()
        val shellLayout = shellLayoutForWidth(scaledWidthDp)
        val compactHeader = usesCompactHeader(scaledWidthDp)
        LaunchedEffect(shellLayout) {
            if (shellLayout.hasPersistentNavigation) navigationOverlayOpen = false
        }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().isolateBackgroundFocus(overlayOpen)) {
                WorkbenchToolbar(
                    model = toolbarModel,
                    layout = shellLayout,
                    compactHeader = compactHeader,
                    darkTheme = darkTheme,
                    onBack = onToolbarBack,
                    onToggleNavigation = onToolbarToggleNavigation,
                    onOpenSearch = onToolbarOpenSearch,
                    onToggleActivity = onToolbarToggleActivity,
                    onToggleTheme = onToolbarToggleTheme,
                    onRefresh = onToolbarRefresh,
                    onRefreshConnectivity = onToolbarRefreshConnectivity,
                    onRefreshMetadata = onToolbarRefreshMetadata,
                    onScan = onToolbarScan,
                    onCheckUpdates = onToolbarCheckUpdates,
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Row(Modifier.fillMaxSize().isolateBackgroundFocus(overlayOpen)) {
                    if (shellLayout.hasPersistentNavigation) {
                        WorkbenchSidebar(
                            model = sidebarModel,
                            widthProvider = sidebarWidthProvider,
                            expandedTasks = expandedTasks,
                            onToggleTask = onToggleTask,
                            onNavigate = onNavigate,
                        )
                        NavigationResizeHandle(
                            onDrag = { pixels ->
                                navigationWidth =
                                    (navigationWidth + pixels / displayDensity)
                                        .coerceIn(MIN_NAVIGATION_WIDTH_DP.toFloat(), MAX_NAVIGATION_WIDTH_DP.toFloat())
                            },
                            onDragFinished = {
                                onSettingsChange { it.copy(navigationWidthDp = navigationWidth.roundToInt()) }
                            },
                        )
                    }
                    Content(
                        state = state,
                        viewModel = viewModel,
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        onClean = onClean,
                        onUninstall = onUninstall,
                        settingsSaveStatus = settingsSaveStatus,
                        settingsSaveStatusFlow = settingsSaveStatusFlow,
                        onRetrySettingsSave = onRetrySettingsSave,
                    )
                }
                if (shellLayout == ShellLayout.Narrow && navigationOverlayOpen && !modalOverlayOpen) {
                    val drawerFocusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) {
                        drawerFocusRequester.requestFocus()
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.24f))
                            .semantics { contentDescription = "Close navigation" }
                            .focusProperties { canFocus = false }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { navigationOverlayOpen = false },
                    )
                    Surface(
                        modifier =
                            Modifier
                                .fillMaxHeight()
                                .widthIn(max = 320.dp)
                                .fillMaxWidth()
                                .padding(end = 8.dp)
                                .focusRequester(drawerFocusRequester)
                                .focusable(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 12.dp,
                    ) {
                        WorkbenchSidebar(
                            model = sidebarModel,
                            widthProvider = drawerWidthProvider,
                            expandedTasks = expandedTasks,
                            onToggleTask = onToggleTask,
                            onNavigate = onDrawerNavigate,
                        )
                    }
                }
            }
            Box(Modifier.fillMaxWidth().isolateBackgroundFocus(overlayOpen)) {
                WorkbenchStatusBar(
                    model = statusBarModel,
                    compact = shellLayout != ShellLayout.Wide,
                    showSdkmanHome = settings.showSdkmanHome,
                    metadataRefreshSchedule = settings.metadataRefreshSchedule,
                    onRetryFailedLocalOnlyReads = onRetryFailedLocalOnlyReads,
                )
            }
        }
        BusyOverlay(busyOverlayModel)
        if (!state.activityCenterOpen) {
            MessageOverlay(
                model = messageOverlayModel,
                onDismiss = onDismissMessage,
                onAction = onHandleActivityAction,
                modifier = Modifier.isolateBackgroundFocus(overlayOpen),
                onDismissedWhileFocused = onMessageDismissedWhileFocused,
            )
        }
    }

    if (state.activityCenterOpen) {
        ActivityCenterPanel(
            state = state,
            onDismissEvent = onDismissActivity,
            onAction = onHandleActivityAction,
            onClose = onToggleActivityCenter,
            obscuredByDialog = higherPriorityDialogOpen,
        )
    }
}

@Composable
internal fun TransactionPreviewDialog(
    transaction: SdkmanTransaction,
    diskImpact: DiskImpactEstimate? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large),
        title = {
            Text(
                transaction.title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            ZephyrScrollPane(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 440.dp),
                spacing = LocalZephyrMetrics.current.panelPadding,
            ) {
                Text(transaction.description)
                Badge(
                    if (transaction.requiresNetwork) "Network required" else "Works offline",
                    if (transaction.requiresNetwork) BadgeTone.Warning else BadgeTone.Success,
                )
                diskImpact?.let { DiskImpactSummary(it) }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Typed command plan",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ZephyrPanel(Modifier.fillMaxWidth()) {
                        Column(
                            modifier =
                                Modifier
                                    .padding(LocalZephyrMetrics.current.panelPadding),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            transaction.commands.forEachIndexed { index, command ->
                                PlannedCommandRow(index + 1, command)
                            }
                        }
                    }
                    Text(
                        "Arguments are validated and passed through Zephyr's typed SDKMAN boundary.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (transaction.destructive) {
                ZephyrDestructiveButton(transaction.confirmationLabel, onConfirm)
            } else {
                Button(onClick = onConfirm) { Text(transaction.confirmationLabel) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DiskImpactSummary(estimate: DiskImpactEstimate) {
    val label =
        when (estimate.kind) {
            DiskImpactKind.Required -> "Required disk space"
            DiskImpactKind.Reclaimable -> "Reclaimable disk space"
            DiskImpactKind.None -> "Disk impact"
            DiskImpactKind.Unknown -> "Disk impact unavailable"
        }
    val value =
        when (estimate.kind) {
            DiskImpactKind.None -> "No material change"
            else -> estimate.bytes?.let(::formatByteSize) ?: "Not measurable"
        }
    ZephyrPanel(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(LocalZephyrMetrics.current.panelPadding),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, fontWeight = FontWeight.SemiBold)
                Text(
                    value,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    estimate.confidence.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                estimate.availableBytes?.let {
                    Text(
                        "${formatByteSize(it)} currently available",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                estimate.explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun Key.toWorkspaceShortcutKey(): WorkspaceShortcutKey? =
    when (this) {
        Key.O -> WorkspaceShortcutKey.O
        Key.J -> WorkspaceShortcutKey.J
        Key.S -> WorkspaceShortcutKey.S
        Key.U -> WorkspaceShortcutKey.U
        Key.D -> WorkspaceShortcutKey.D
        Key.H -> WorkspaceShortcutKey.H
        else -> null
    }

@Composable
private fun PlannedCommandRow(
    step: Int,
    command: PlannedSdkmanCommand,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ZephyrKeycap(step.toString())
            Text(command.action.label, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            if (command.action != SdkmanCommandAction.SelfUpdate) {
                val copyable = command.copyableCommand()
                CopyTextButton(
                    text = copyable,
                    label = "Copy command",
                    contentDescription = "Copy step $step command: $copyable",
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            command.candidate?.let { Badge(it, BadgeTone.Primary) }
            command.version?.let { Badge(it) }
        }
    }
}

@Composable
private fun WorkbenchToolbar(
    model: WorkbenchToolbarModel,
    layout: ShellLayout,
    compactHeader: Boolean,
    darkTheme: Boolean,
    onBack: () -> Unit,
    onToggleNavigation: () -> Unit,
    onOpenSearch: () -> Unit,
    onToggleActivity: () -> Unit,
    onToggleTheme: () -> Unit,
    onRefresh: () -> Unit,
    onRefreshConnectivity: () -> Unit,
    onRefreshMetadata: () -> Unit,
    onScan: () -> Unit,
    onCheckUpdates: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = 0.dp,
    ) {
        CenteredHeader(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = metrics.toolbarHeight)
                    .padding(horizontal = if (compactHeader) 6.dp else metrics.panelPadding, vertical = 4.dp),
            start = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (layout == ShellLayout.Narrow) {
                        ZephyrHeaderButton("Open navigation", ZephyrIcon.Menu, onClick = onToggleNavigation)
                    }
                    if (model.canGoBack) {
                        ZephyrHeaderButton("Back", ZephyrIcon.Back, onClick = onBack)
                    }
                }
            },
            end = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ZephyrHeaderButton(
                        "Search / commands (${ZephyrShortcutKeys.GLOBAL_SEARCH})",
                        ZephyrIcon.Search,
                        onClick = onOpenSearch,
                    )
                    if (!compactHeader) {
                        ZephyrHeaderButton(
                            label = "Activity",
                            icon = ZephyrIcon.Activity,
                            badge = model.unreadActivityCount.takeIf { it > 0 }?.toString(),
                            onClick = onToggleActivity,
                        )
                    }
                    ToolbarOverflow(
                        showActivity = compactHeader,
                        unreadActivityCount = model.unreadActivityCount,
                        onToggleActivity = onToggleActivity,
                        darkTheme = darkTheme,
                        networkLabel = model.networkLabel,
                        metadataLabel = model.metadataLabel,
                        updateLabel = model.updateLabel,
                        busy = model.busy,
                        connectivityChecking = model.connectivityChecking,
                        onToggleTheme = onToggleTheme,
                        onRefresh = onRefresh,
                        onRefreshConnectivity = onRefreshConnectivity,
                        onRefreshMetadata = onRefreshMetadata,
                        onScan = onScan,
                        onCheckUpdates = onCheckUpdates,
                    )
                }
            },
            title = {
                Column(Modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        model.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!compactHeader) {
                        Text(
                            model.subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                }
            },
        )
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
}

@Composable
private fun CenteredHeader(
    modifier: Modifier = Modifier,
    start: @Composable () -> Unit,
    end: @Composable () -> Unit,
    title: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            Box { start() }
            Box { end() }
            Box { title() }
        },
    ) { measurables, constraints ->
        val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val startPlaceable = measurables[0].measure(looseConstraints)
        val endPlaceable = measurables[1].measure(looseConstraints)
        // Reserve equal wings so asymmetric actions never shift the window title.
        val wingWidth = maxOf(startPlaceable.width, endPlaceable.width)
        val titleWidth = (constraints.maxWidth - wingWidth * 2).coerceAtLeast(0)
        val stackedTitle = titleWidth < 120.dp.roundToPx()
        val stackedActions = startPlaceable.width + endPlaceable.width > constraints.maxWidth
        val titlePlaceable =
            measurables[2].measure(
                looseConstraints.copy(maxWidth = if (stackedTitle) constraints.maxWidth else titleWidth),
            )
        val actionHeight =
            if (stackedActions) {
                startPlaceable.height + endPlaceable.height
            } else {
                maxOf(startPlaceable.height, endPlaceable.height)
            }
        val titleGap = if (stackedTitle) 4.dp.roundToPx() else 0
        val height =
            constraints.constrainHeight(
                if (stackedTitle) {
                    titlePlaceable.height + titleGap + actionHeight
                } else {
                    maxOf(actionHeight, titlePlaceable.height)
                },
            )
        layout(constraints.maxWidth, height) {
            if (stackedTitle) {
                // Keep the title and all actions usable at narrow widths and large text sizes.
                titlePlaceable.placeRelative((constraints.maxWidth - titlePlaceable.width) / 2, 0)
                val actionTop = titlePlaceable.height + titleGap
                startPlaceable.placeRelative(0, actionTop)
                endPlaceable.placeRelative(
                    constraints.maxWidth - endPlaceable.width,
                    actionTop + if (stackedActions) startPlaceable.height else 0,
                )
            } else {
                startPlaceable.placeRelative(0, (height - startPlaceable.height) / 2)
                endPlaceable.placeRelative(constraints.maxWidth - endPlaceable.width, (height - endPlaceable.height) / 2)
                titlePlaceable.placeRelative((constraints.maxWidth - titlePlaceable.width) / 2, (height - titlePlaceable.height) / 2)
            }
        }
    }
}

@Composable
private fun ToolbarOverflow(
    showActivity: Boolean,
    unreadActivityCount: Int,
    onToggleActivity: () -> Unit,
    darkTheme: Boolean,
    networkLabel: String,
    metadataLabel: String,
    updateLabel: String,
    busy: Boolean,
    connectivityChecking: Boolean,
    onToggleTheme: () -> Unit,
    onRefresh: () -> Unit,
    onRefreshConnectivity: () -> Unit,
    onRefreshMetadata: () -> Unit,
    onScan: () -> Unit,
    onCheckUpdates: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val runAndClose: (() -> Unit) -> Unit = { action ->
        expanded = false
        action()
    }
    Box {
        ZephyrHeaderButton(
            label = "More actions",
            icon = ZephyrIcon.More,
            badge = unreadActivityCount.takeIf { showActivity && it > 0 }?.toString(),
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (showActivity) {
                DropdownMenuItem(
                    text = {
                        Text(if (unreadActivityCount > 0) "Activity ($unreadActivityCount unread)" else "Activity")
                    },
                    onClick = { runAndClose(onToggleActivity) },
                )
            }
            DropdownMenuItem(
                text = { Text("Network · ${networkLabel.lowercase()}") },
                enabled = !connectivityChecking,
                onClick = { runAndClose(onRefreshConnectivity) },
            )
            DropdownMenuItem(
                text = { Text("Refresh installed") },
                enabled = !busy,
                onClick = { runAndClose(onRefresh) },
            )
            DropdownMenuItem(
                text = { Text("Refresh metadata · $metadataLabel") },
                enabled = !busy,
                onClick = { runAndClose(onRefreshMetadata) },
            )
            DropdownMenuItem(
                text = { Text("Scan local-only versions") },
                enabled = !busy,
                onClick = { runAndClose(onScan) },
            )
            DropdownMenuItem(
                text = { Text("Verify SDKMAN & sync · $updateLabel") },
                enabled = !busy,
                onClick = { runAndClose(onCheckUpdates) },
            )
            DropdownMenuItem(
                text = { Text(if (darkTheme) "Use light theme" else "Use dark theme") },
                onClick = { runAndClose(onToggleTheme) },
            )
        }
    }
}

@Composable
internal fun ActivityCenterPanel(
    state: ZephyrUiState.Ready,
    onDismissEvent: (Long) -> Unit,
    onAction: (ActivityAction) -> Unit,
    onClose: () -> Unit,
    obscuredByDialog: Boolean = false,
) {
    val metrics = LocalZephyrMetrics.current
    val closeButtonFocusRequester = remember { FocusRequester() }
    LaunchedEffect(obscuredByDialog) {
        if (!obscuredByDialog) {
            closeButtonFocusRequester.requestFocus()
        }
    }
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .isolateBackgroundFocus(obscuredByDialog)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onClose()
                        true
                    } else {
                        false
                    }
                },
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.24f))
                    .semantics { contentDescription = "Close activity panel" }
                    .focusProperties { canFocus = false }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
        )
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(top = metrics.toolbarHeight + 8.dp, start = 12.dp, end = 12.dp, bottom = metrics.statusBarHeight + 8.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Surface(
                modifier =
                    Modifier
                        .widthIn(max = 480.dp)
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .focusGroup(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shadowElevation = 10.dp,
            ) {
                Column(
                    modifier = Modifier.padding(metrics.panelPadding),
                    verticalArrangement = Arrangement.spacedBy(metrics.spacing),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Activity",
                            modifier = Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Badge(state.activityEvents.size.toString(), BadgeTone.Primary)
                        TextButton(
                            onClick = onClose,
                            modifier = Modifier.focusRequester(closeButtonFocusRequester),
                        ) {
                            Text("Close")
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
                    if (state.activityEvents.isEmpty()) {
                        Text(
                            "No recent activity.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val semanticColors = LocalZephyrColors.current
                        ZephyrLazyScrollPane(
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                            spacing = metrics.spacing,
                        ) {
                            items(
                                items = state.activityEvents,
                                key = { it.id },
                                contentType = { "activity-event" },
                            ) { event ->
                                val accent =
                                    when (event.severity) {
                                        ActivitySeverity.Success -> semanticColors.success
                                        ActivitySeverity.Warning -> semanticColors.warning
                                        ActivitySeverity.Error -> MaterialTheme.colorScheme.error
                                        ActivitySeverity.Info -> semanticColors.info
                                    }
                                Surface(
                                    color = MaterialTheme.colorScheme.surface,
                                    shape = MaterialTheme.shapes.small,
                                    border =
                                        BorderStroke(
                                            1.dp,
                                            if (event.acknowledged) MaterialTheme.colorScheme.outlineVariant else accent.copy(alpha = 0.6f),
                                        ),
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                                        ) {
                                            Badge(
                                                event.severity.label,
                                                when (event.severity) {
                                                    ActivitySeverity.Success -> BadgeTone.Success
                                                    ActivitySeverity.Warning -> BadgeTone.Warning
                                                    ActivitySeverity.Error -> BadgeTone.Error
                                                    ActivitySeverity.Info -> BadgeTone.Neutral
                                                },
                                            )
                                            Text(
                                                formatLocalTimestamp(event.timestampEpochMillis),
                                                modifier = Modifier.weight(1f),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (!event.acknowledged) {
                                                TextButton(
                                                    onClick = {
                                                        onDismissEvent(event.id)
                                                        // The button leaves composition once the event is acknowledged;
                                                        // keep focus inside the panel so Escape still closes it.
                                                        closeButtonFocusRequester.requestFocus()
                                                    },
                                                ) { Text("Dismiss") }
                                            }
                                        }
                                        Text(event.message, style = MaterialTheme.typography.bodyMedium)
                                        event.action?.let { action ->
                                            TextButton(onClick = { onAction(action) }) { Text(action.label) }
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
}

private data class SidebarCounts(
    val installedCandidates: Int,
    val installedSdks: Int,
    val installedJdkVersions: Int?,
    val localOnly: Int,
)

private fun Modifier.deferredWidth(widthProvider: () -> Dp): Modifier =
    layout { measurable, constraints ->
        val widthPx = widthProvider().roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
        val placeable = measurable.measure(constraints.copy(minWidth = widthPx, maxWidth = widthPx))
        layout(placeable.width, placeable.height) {
            placeable.placeRelative(0, 0)
        }
    }

@Composable
private fun WorkbenchSidebar(
    model: WorkbenchSidebarModel,
    widthProvider: () -> Dp,
    expandedTasks: Set<NavigationTask>,
    onToggleTask: (NavigationTask) -> Unit,
    onNavigate: (ZephyrRoute) -> Unit,
) {
    LocalSidebarRecompositionObserver.current?.invoke()
    val metrics = LocalZephyrMetrics.current
    val activeTask = navigationTaskFor(model.route)
    ZephyrScrollPane(
        modifier =
            Modifier
                .deferredWidth(widthProvider)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
        spacing = 4.dp,
        contentPadding = PaddingValues(horizontal = metrics.spacing, vertical = metrics.panelPadding),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("Zephyr", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "SDKMAN toolchains",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ZephyrSectionLabel("Workspace")
        ZephyrNavigationItem(
            "O",
            "Overview",
            model.route is ZephyrRoute.Overview,
            { onNavigate(ZephyrRoute.Overview) },
        )
        NavigationTaskGroup(
            task = NavigationTask.Installed,
            glyph = "I",
            expanded = NavigationTask.Installed in expandedTasks,
            active = activeTask == NavigationTask.Installed,
            badge = model.installedCandidates.toString(),
            onToggle = { onToggleTask(NavigationTask.Installed) },
        ) {
            NavigationChild(
                glyph = "J",
                label = "Installed JDK",
                selected = model.route is ZephyrRoute.InstalledJdk,
                route = ZephyrRoute.InstalledJdk,
                onNavigate = onNavigate,
                badge = model.installedJdkVersions?.toString(),
            )
            NavigationChild(
                glyph = "S",
                label = "Installed SDKs",
                selected = model.route is ZephyrRoute.InstalledSdks,
                route = ZephyrRoute.InstalledSdks,
                onNavigate = onNavigate,
                badge = model.installedSdks.toString(),
            )
        }
        NavigationTaskGroup(
            task = NavigationTask.Discover,
            glyph = "⌕",
            expanded = NavigationTask.Discover in expandedTasks,
            active = activeTask == NavigationTask.Discover,
            onToggle = { onToggleTask(NavigationTask.Discover) },
        ) {
            NavigationChild("+J", "Browse JDKs", model.route is ZephyrRoute.BrowseJdks, ZephyrRoute.BrowseJdks, onNavigate)
            NavigationChild("+S", "Browse SDKs", model.route is ZephyrRoute.BrowseSdks, ZephyrRoute.BrowseSdks, onNavigate)
            NavigationChild("≡", "Compare versions", model.route is ZephyrRoute.Comparison, ZephyrRoute.Comparison, onNavigate)
        }
        NavigationTaskGroup(
            task = NavigationTask.Projects,
            glyph = "P",
            expanded = NavigationTask.Projects in expandedTasks,
            active = activeTask == NavigationTask.Projects,
            onToggle = { onToggleTask(NavigationTask.Projects) },
        ) {
            NavigationChild("W", "Workspaces", model.route is ZephyrRoute.ProjectWorkspaces, ZephyrRoute.ProjectWorkspaces, onNavigate)
            NavigationChild("P", "Profiles", model.route is ZephyrRoute.Profiles, ZephyrRoute.Profiles, onNavigate)
            NavigationChild("↥", "Import .sdkmanrc", model.route is ZephyrRoute.ProjectImport, ZephyrRoute.ProjectImport, onNavigate)
            NavigationChild("↧", "Export .sdkmanrc", model.route is ZephyrRoute.ProjectExport, ZephyrRoute.ProjectExport, onNavigate)
            NavigationChild("◎", "Snapshots", model.route is ZephyrRoute.EnvironmentSnapshot, ZephyrRoute.EnvironmentSnapshot, onNavigate)
        }
        ZephyrNavigationItem(
            "↑",
            "Updates",
            model.route is ZephyrRoute.UpdateCenter,
            { onNavigate(ZephyrRoute.UpdateCenter) },
            badge = model.availableUpdatesCount.takeIf { it > 0 }?.toString(),
        )
        NavigationTaskGroup(
            task = NavigationTask.Storage,
            glyph = "▣",
            expanded = NavigationTask.Storage in expandedTasks,
            active = activeTask == NavigationTask.Storage,
            badge = model.localOnlyCount.takeIf { it > 0 }?.toString(),
            onToggle = { onToggleTask(NavigationTask.Storage) },
        ) {
            NavigationChild("▣", "Storage overview", model.route is ZephyrRoute.Storage, ZephyrRoute.Storage, onNavigate)
            NavigationChild("!", "Local-only", model.route is ZephyrRoute.LocalOnly, ZephyrRoute.LocalOnly, onNavigate)
            NavigationChild("−", "Batch uninstall", model.route is ZephyrRoute.BatchUninstall, ZephyrRoute.BatchUninstall, onNavigate)
        }
        NavigationTaskGroup(
            task = NavigationTask.Activity,
            glyph = "A",
            expanded = NavigationTask.Activity in expandedTasks,
            active = activeTask == NavigationTask.Activity,
            badge =
                model.operationJournalCount
                    .takeIf { it > 0 }
                    ?.toString(),
            onToggle = { onToggleTask(NavigationTask.Activity) },
        ) {
            NavigationChild("D", "Diagnostics", model.route is ZephyrRoute.Diagnostics, ZephyrRoute.Diagnostics, onNavigate)
            NavigationChild("T", "Task Center", model.route is ZephyrRoute.History, ZephyrRoute.History, onNavigate)
        }
        Spacer(Modifier.height(8.dp))
        ZephyrSectionLabel("Application")
        ZephyrNavigationItem("⚙", "Settings", model.route is ZephyrRoute.Settings, { onNavigate(ZephyrRoute.Settings) })
        ZephyrNavigationItem("i", "About", model.route is ZephyrRoute.About, { onNavigate(ZephyrRoute.About) })
    }
}

@Composable
private fun NavigationTaskGroup(
    task: NavigationTask,
    glyph: String,
    expanded: Boolean,
    active: Boolean,
    badge: String? = null,
    onToggle: () -> Unit,
    children: @Composable () -> Unit,
) {
    ZephyrNavigationItem(
        glyph = if (expanded) "⌄$glyph" else "›$glyph",
        label = task.label,
        selected = active,
        onClick = onToggle,
        modifier = Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
        badge = badge,
    )
    if (expanded) {
        Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            children()
        }
    }
}

@Composable
private fun NavigationChild(
    glyph: String,
    label: String,
    selected: Boolean,
    route: ZephyrRoute,
    onNavigate: (ZephyrRoute) -> Unit,
    badge: String? = null,
) {
    ZephyrNavigationItem(
        glyph = glyph,
        label = label,
        selected = selected,
        onClick = { onNavigate(route) },
        modifier = Modifier.padding(start = 14.dp),
        badge = badge,
    )
}

@Composable
private fun NavigationResizeHandle(
    onDrag: (Float) -> Unit,
    onDragFinished: () -> Unit,
) {
    val latestOnDrag by rememberUpdatedState(onDrag)
    val latestOnDragFinished by rememberUpdatedState(onDragFinished)
    Box(
        modifier =
            Modifier
                .width(7.dp)
                .fillMaxHeight()
                .semantics { contentDescription = "Resize navigation sidebar" }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragEnd = { latestOnDragFinished() },
                        onDragCancel = { latestOnDragFinished() },
                    ) { change, dragAmount ->
                        change.consume()
                        latestOnDrag(dragAmount)
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
    }
}

@Composable
internal fun WorkbenchStatusBar(
    model: WorkbenchStatusBarModel,
    compact: Boolean,
    showSdkmanHome: Boolean,
    metadataRefreshSchedule: MetadataRefreshSchedule,
    onRetryFailedLocalOnlyReads: () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val busyLabel = model.busyLabel
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = metrics.statusBarHeight),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = metrics.panelPadding, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                busyLabel ?: "Ready",
                style = MaterialTheme.typography.labelSmall,
                color = if (busyLabel == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
            model.localOnlyAudit?.let { audit ->
                Spacer(Modifier.width(4.dp))
                Text(
                    audit.summary,
                    modifier =
                        Modifier.semantics {
                            contentDescription = audit.accessibilityDescription
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        if (!audit.hasFailures) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    maxLines = 1,
                )
                if (audit.canRetryFailed) {
                    TextButton(onClick = onRetryFailedLocalOnlyReads) {
                        Text("Retry failed")
                    }
                }
            }
            Spacer(Modifier.width(4.dp))
            StatusDot(
                tone =
                    when (model.connectivityState) {
                        ConnectivityState.Online -> StatusTone.Success
                        ConnectivityState.Offline -> StatusTone.Error
                        ConnectivityState.Checking -> StatusTone.Accent
                        ConnectivityState.Unknown -> StatusTone.Neutral
                    },
                modifier = Modifier.clearAndSetSemantics {},
            )
            Text(
                model.connectivityState.label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!compact) {
                Spacer(Modifier.width(4.dp))
                Text(
                    "${model.candidateCount} candidates",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    model.jdkSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (metadataRefreshSchedule != MetadataRefreshSchedule.Off) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Auto refresh: ${metadataRefreshSchedule.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                model.catalogCachedAtEpochMillis?.let { cachedAt ->
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Cached catalog: ${candidateCacheAgeLabel(cachedAt, currentEpochMillis())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            model.retryLabel?.let { retryLabel ->
                Spacer(Modifier.width(4.dp))
                Text(
                    retryLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(metrics.spacing))
            if (showSdkmanHome && !compact) {
                Text(
                    model.sdkmanHome,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                Spacer(Modifier.width(4.dp))
            }
            if (!compact) {
                Text(
                    model.sdkmanVersionLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}
