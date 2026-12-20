package com.worxbend.zephyr.features.catalog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.AccordionHeader
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.EmptyState
import com.worxbend.zephyr.InlineFeedbackText
import com.worxbend.zephyr.InlineFeedbackTone
import com.worxbend.zephyr.JavaVersionGrouping
import com.worxbend.zephyr.JavaVersionSort
import com.worxbend.zephyr.JavaVersionStatusFilter
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PackageCard
import com.worxbend.zephyr.PackageTable
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.SearchField
import com.worxbend.zephyr.VersionTerminalLaunchController
import com.worxbend.zephyr.VersionTerminalLaunchState
import com.worxbend.zephyr.ZephyrLazyGridScrollPane
import com.worxbend.zephyr.ZephyrLazyScrollPane
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrProgressIndicator
import com.worxbend.zephyr.ZephyrSegmentedControl
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.catalogFreshnessDescription
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.JDK_VENDOR_KNOWLEDGE_VERSION
import com.worxbend.zephyr.domain.JavaVersion
import com.worxbend.zephyr.domain.JdkVendorKnowledge
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.containsTarget
import com.worxbend.zephyr.domain.isControlCharacter
import com.worxbend.zephyr.domain.jdkVendorKnowledge
import com.worxbend.zephyr.domain.toJavaVersion
import com.worxbend.zephyr.features.maintenance.trustedCleanupVersions
import com.worxbend.zephyr.filterAndSort
import com.worxbend.zephyr.groupBy
import com.worxbend.zephyr.rememberVersionTerminalLaunchController
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CollectionViewMode
import com.worxbend.zephyr.settings.SavedJdkFilter
import com.worxbend.zephyr.updateTargets
import com.worxbend.zephyr.updated
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import com.worxbend.zephyr.zephyrContentScale

@Composable
internal fun BrowseScreen(
    title: String,
    subtitle: String,
    items: List<CandidateCatalogItem>,
    loading: Boolean,
    favoriteCandidates: Set<String>,
    viewMode: CollectionViewMode,
    onViewModeChange: (CollectionViewMode) -> Unit,
    onFavoriteChange: (String, Boolean) -> Unit,
    onOpen: (CandidateCatalogItem) -> Unit,
    onRefresh: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var catalogFilter by remember { mutableStateOf(CatalogFilter.All) }
    val filtered =
        remember(items, query, catalogFilter, favoriteCandidates) {
            items
                .filter { item ->
                    val matchesQuery =
                        query.isBlank() ||
                            item.displayName.contains(query, ignoreCase = true) ||
                            item.name.contains(query, ignoreCase = true) ||
                            item.description.orEmpty().contains(query, ignoreCase = true)
                    val matchesFilter =
                        when (catalogFilter) {
                            CatalogFilter.All -> true
                            CatalogFilter.Installed -> item.isInstalled
                            CatalogFilter.Available -> !item.isInstalled
                        }
                    matchesQuery && matchesFilter
                }.sortedWith(
                    compareByDescending<CandidateCatalogItem> { it.name in favoriteCandidates }
                        .thenBy { it.displayName.lowercase() },
                )
        }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
        PageTitle(title, "$subtitle Explore ${items.size} SDKMAN package(s), then inspect available versions.")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SearchField(query, { query = it }, "Search SDKs", Modifier.width(300.dp))
            ZephyrSegmentedControl(
                options = CatalogFilter.entries,
                selected = catalogFilter,
                label = CatalogFilter::label,
                onSelected = { catalogFilter = it },
            )
            ZephyrSegmentedControl(
                options = CollectionViewMode.entries,
                selected = viewMode,
                label = CollectionViewMode::label,
                onSelected = onViewModeChange,
            )
            Text(
                "${filtered.size} shown",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (loading) ZephyrProgressIndicator()
        if (filtered.isEmpty()) {
            if (!loading) {
                val hasActiveFilters = query.isNotBlank() || catalogFilter != CatalogFilter.All
                EmptyState(
                    if (hasActiveFilters) "No matching SDKs" else "SDK catalog unavailable",
                    if (hasActiveFilters) {
                        "No SDKMAN packages match the active search and status filters."
                    } else {
                        "Refresh SDKMAN metadata to load packages available for installation."
                    },
                    if (hasActiveFilters) "Clear filters" else "Refresh metadata",
                ) {
                    if (hasActiveFilters) {
                        query = ""
                        catalogFilter = CatalogFilter.All
                    } else {
                        onRefresh()
                    }
                }
            }
        } else {
            if (viewMode == CollectionViewMode.Cards) {
                ZephyrLazyGridScrollPane(
                    columns = GridCells.Adaptive(280.dp * zephyrContentScale()),
                    modifier = Modifier.fillMaxSize(),
                    spacing = LocalZephyrMetrics.current.spacing,
                ) {
                    items(filtered, key = { it.name }) { item ->
                        val favorite = item.name in favoriteCandidates
                        PackageCard(
                            item = item,
                            isFavorite = favorite,
                            onToggleFavorite = { onFavoriteChange(item.name, !favorite) },
                            onClick = { onOpen(item) },
                        )
                    }
                }
            } else {
                PackageTable(
                    packages = filtered,
                    favoriteCandidates = favoriteCandidates,
                    onFavoriteChange = onFavoriteChange,
                    onOpen = onOpen,
                )
            }
        }
    }
}

@Composable
internal fun BrowseScreen(
    state: ZephyrUiState.Ready,
    viewModel: ZephyrViewModel,
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
) {
    val javaCandidate = remember(state.candidates) { state.candidates.firstOrNull { it.name == "java" } }
    val jdkPackage = state.selectedCandidate?.takeIf { it.name == "java" } ?: javaCandidate
    var filters by remember { mutableStateOf(JdkFilterState.Default) }
    var grouping by remember { mutableStateOf(JavaVersionGrouping.FeatureVersion) }
    var collapsedGroups by remember(grouping, filters) { mutableStateOf(emptySet<String>()) }
    val allJavaVersions =
        remember(jdkPackage?.installedVersions) {
            jdkPackage?.installedVersions.orEmpty().map { it.toJavaVersion() }
        }
    val providers =
        remember(allJavaVersions) {
            allJavaVersions
                .mapNotNull { version ->
                    version.providerCode?.let { code -> code to (version.providerName ?: code) }
                }.distinctBy { it.first }
                .sortedBy { it.second }
        }
    val providerLabels = remember(providers) { providers.toMap() }
    val selectedProviderLabel = filters.providerCode?.let { code -> providerLabels[code] ?: code }
    val filteredVersions =
        remember(allJavaVersions, filters) {
            allJavaVersions.filterAndSort(
                query = filters.query,
                status = filters.status,
                providerCode = filters.providerCode,
                sort = filters.sort,
            )
        }
    val orderedGroups =
        remember(filteredVersions, grouping, settings.favoriteJdkVendors) {
            val groups = filteredVersions.groupBy(grouping)
            if (grouping == JavaVersionGrouping.Provider) {
                groups.entries.sortedWith(
                    compareByDescending<Map.Entry<String, List<JavaVersion>>> { entry ->
                        entry.value.firstOrNull()?.providerCode in settings.favoriteJdkVendors
                    }.thenBy { it.key },
                )
            } else {
                groups.entries.toList()
            }
        }
    val updateTargets = remember(jdkPackage?.installedVersions) { jdkPackage?.installedVersions.orEmpty().updateTargets() }
    val cleanupVersions =
        remember(state.localOnlyScanProgress, state.protectedVersions, jdkPackage) {
            jdkPackage?.let { trustedCleanupVersions(state, it).toSet() }.orEmpty()
        }
    val catalogActions =
        remember(viewModel) {
            CatalogActions(
                viewModel::requestTransaction,
                viewModel::setVersionProtected,
            )
        }
    val terminalLaunchController = rememberVersionTerminalLaunchController()
    val terminalLaunchState by terminalLaunchController.state.collectAsState()
    val isLoadingJava = state.detailLoadingCandidate == "java" && state.selectedCandidate?.name != "java"
    val resetFilters: () -> Unit = { filters = JdkFilterState.Default }
    val refreshMetadata: () -> Unit = { viewModel.requestTransaction(SdkmanTransaction.RefreshMetadata) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Expanded filters remain reachable without pushing the version list out of the window.
        val filterMaxHeight = maxHeight * 0.5f
        Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
            JdkBrowseFilterPanel(
                subtitle = "${state.catalogFreshnessDescription()} ${jdkPackage?.installedVersions?.size ?: 0} version(s) loaded.",
                filters = filters,
                grouping = grouping,
                providers = providers,
                selectedProviderLabel = selectedProviderLabel,
                shownCount = filteredVersions.size,
                favoriteJdkVendorsCount = settings.favoriteJdkVendors.size,
                savedFilters = settings.savedJdkFilters,
                onFiltersChange = { filters = it },
                onResetFilters = resetFilters,
                onGroupingChange = { grouping = it },
                onSaveFilter = { saved ->
                    onSettingsChange {
                        it.copy(
                            savedJdkFilters =
                                (
                                    it.savedJdkFilters.filterNot { existing ->
                                        existing.name.equals(saved.name, ignoreCase = true)
                                    } + saved
                                ).sortedBy { filter -> filter.name.lowercase() },
                        )
                    }
                },
                onDeleteSavedFilter = { saved ->
                    onSettingsChange { it.copy(savedJdkFilters = it.savedJdkFilters - saved) }
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = filterMaxHeight)
                        .verticalScroll(rememberScrollState()),
            )
            if (isLoadingJava && allJavaVersions.isEmpty()) {
                ZephyrProgressIndicator()
                return@Column
            }
            if (jdkPackage == null) {
                JdkRefreshEmptyState(
                    title = "JDK versions unavailable",
                    onRefreshMetadata = refreshMetadata,
                )
                return@Column
            }
            if (isLoadingJava) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ZephyrProgressIndicator(compact = true)
                    InlineFeedbackText(message = "Loading JDK versions…", tone = InlineFeedbackTone.Neutral)
                }
            }
            if (filteredVersions.isEmpty()) {
                if (allJavaVersions.isNotEmpty() && filters.isActive) {
                    EmptyState(
                        "No matching JDKs",
                        "No Java versions match the active search, status, and vendor filters.",
                        "Clear filters",
                        onAction = resetFilters,
                    )
                } else {
                    JdkRefreshEmptyState(
                        title = "No JDK versions available",
                        onRefreshMetadata = refreshMetadata,
                    )
                }
                return@Column
            }
            JdkVersionGroupsList(
                orderedGroups = orderedGroups,
                grouping = grouping,
                collapsedGroups = collapsedGroups,
                onToggleGroup = { title ->
                    collapsedGroups = collapsedGroups.updated(title, title !in collapsedGroups)
                },
                favoriteJdkVendors = settings.favoriteJdkVendors,
                onToggleFavoriteVendor = { code, favorite ->
                    onSettingsChange {
                        it.copy(favoriteJdkVendors = it.favoriteJdkVendors.updated(code, !favorite))
                    }
                },
                updateTargets = updateTargets,
                catalogActions = catalogActions,
                sdkmanHome = state.sdkmanStatus.home,
                protectedVersions = state.protectedVersions,
                cleanupVersions = cleanupVersions,
                onClean = onClean,
                onUninstall = onUninstall,
                terminalLaunchState = terminalLaunchState,
                terminalLaunchController = terminalLaunchController,
            )
        }
    }
}

@Composable
private fun JdkBrowseFilterPanel(
    subtitle: String,
    filters: JdkFilterState,
    grouping: JavaVersionGrouping,
    providers: List<Pair<String, String>>,
    selectedProviderLabel: String?,
    shownCount: Int,
    favoriteJdkVendorsCount: Int,
    savedFilters: List<SavedJdkFilter>,
    onFiltersChange: (JdkFilterState) -> Unit,
    onResetFilters: () -> Unit,
    onGroupingChange: (JavaVersionGrouping) -> Unit,
    onSaveFilter: (SavedJdkFilter) -> Unit,
    onDeleteSavedFilter: (SavedJdkFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    var savedFilterName by remember { mutableStateOf("") }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PageTitle("Browse JDKs", subtitle)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchField(
                value = filters.query,
                onValueChange = { onFiltersChange(filters.copy(query = it)) },
                placeholder = "Search JDKs",
                modifier = Modifier.width(280.dp),
            )
            ZephyrSegmentedControl(
                options = JavaVersionGrouping.entries,
                selected = grouping,
                label = JavaVersionGrouping::label,
                onSelected = onGroupingChange,
            )
            ZephyrToolbarButton(
                label = "Favorite vendors",
                detail = favoriteJdkVendorsCount.takeIf { it > 0 }?.toString(),
                onClick = { onGroupingChange(JavaVersionGrouping.Provider) },
            )
        }
        JdkFilterToolbarRow(
            filters = filters,
            providers = providers,
            selectedProviderLabel = selectedProviderLabel,
            shownCount = shownCount,
            onFiltersChange = onFiltersChange,
        )
        if (filters.isActive) {
            JdkActiveFiltersRow(
                filters = filters,
                selectedProviderLabel = selectedProviderLabel,
                savedFilterName = savedFilterName,
                onSavedFilterNameChange = { savedFilterName = it.filterNot(Char::isControlCharacter).take(40) },
                onClearFilters = onResetFilters,
                onSaveFilter = {
                    onSaveFilter(filters.toSavedJdkFilter(savedFilterName))
                    savedFilterName = ""
                },
            )
        }
        filters.providerCode?.let(::jdkVendorKnowledge)?.let { knowledge ->
            JdkVendorKnowledgeCard(knowledge)
        }
        if (savedFilters.isNotEmpty()) {
            SavedJdkFiltersRow(
                savedFilters = savedFilters,
                onApplyFilter = { onFiltersChange(it.toJdkFilterState()) },
                onDeleteFilter = onDeleteSavedFilter,
            )
        }
    }
}

@Composable
private fun JdkFilterToolbarRow(
    filters: JdkFilterState,
    providers: List<Pair<String, String>>,
    selectedProviderLabel: String?,
    shownCount: Int,
    onFiltersChange: (JdkFilterState) -> Unit,
) {
    var providerMenuOpen by remember { mutableStateOf(false) }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ZephyrSegmentedControl(
            options = JavaVersionStatusFilter.entries,
            selected = filters.status,
            label = JavaVersionStatusFilter::label,
            onSelected = { onFiltersChange(filters.copy(status = it)) },
        )
        Box {
            ZephyrToolbarButton(
                label = "Vendor",
                detail = selectedProviderLabel ?: "all",
                onClick = { providerMenuOpen = true },
            )
            DropdownMenu(
                expanded = providerMenuOpen,
                onDismissRequest = { providerMenuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text("All vendors") },
                    onClick = {
                        onFiltersChange(filters.copy(providerCode = null))
                        providerMenuOpen = false
                    },
                )
                providers.forEach { (code, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        onClick = {
                            onFiltersChange(filters.copy(providerCode = code))
                            providerMenuOpen = false
                        },
                    )
                }
            }
        }
        ZephyrSegmentedControl(
            options = JavaVersionSort.entries,
            selected = filters.sort,
            label = JavaVersionSort::label,
            onSelected = { onFiltersChange(filters.copy(sort = it)) },
        )
        Text(
            "$shownCount shown",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun JdkActiveFiltersRow(
    filters: JdkFilterState,
    selectedProviderLabel: String?,
    savedFilterName: String,
    onSavedFilterNameChange: (String) -> Unit,
    onClearFilters: () -> Unit,
    onSaveFilter: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (filters.query.isNotBlank()) Badge("Search: ${filters.query}")
        if (filters.status != JavaVersionStatusFilter.All) Badge(filters.status.label, BadgeTone.Primary)
        selectedProviderLabel?.let { label ->
            Badge("Vendor: $label", BadgeTone.Primary)
        }
        if (filters.sort != JavaVersionSort.Catalog) Badge("Sort: ${filters.sort.label}")
        ZephyrToolbarButton(
            label = "Clear filters",
            onClick = onClearFilters,
        )
        OutlinedTextField(
            value = savedFilterName,
            onValueChange = onSavedFilterNameChange,
            modifier = Modifier.width(180.dp),
            singleLine = true,
            label = { Text("Filter name") },
        )
        ZephyrToolbarButton(
            label = "Save filter",
            onClick = onSaveFilter,
            enabled = savedFilterName.isNotBlank(),
        )
    }
}

@Composable
private fun JdkVendorKnowledgeCard(knowledge: JdkVendorKnowledge) {
    ZephyrPanel(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column {
                    Text(knowledge.displayName, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Maintained by ${knowledge.maintainer}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Badge("Knowledge $JDK_VENDOR_KNOWLEDGE_VERSION", BadgeTone.Primary)
            }
            Text(knowledge.summary, style = MaterialTheme.typography.bodySmall)
            Text(
                knowledge.supportCharacteristics,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Source: ${knowledge.sourceUrl}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

@Composable
private fun SavedJdkFiltersRow(
    savedFilters: List<SavedJdkFilter>,
    onApplyFilter: (SavedJdkFilter) -> Unit,
    onDeleteFilter: (SavedJdkFilter) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            "Saved:",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        savedFilters.forEach { saved ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                ZephyrToolbarButton(
                    label = saved.name,
                    onClick = { onApplyFilter(saved) },
                )
                TextButton(
                    onClick = { onDeleteFilter(saved) },
                    modifier =
                        Modifier.semantics {
                            contentDescription = "Delete saved filter ${saved.name}"
                        },
                ) {
                    Text("×", modifier = Modifier.clearAndSetSemantics {})
                }
            }
        }
    }
}

@Composable
private fun JdkRefreshEmptyState(
    title: String,
    onRefreshMetadata: () -> Unit,
) {
    EmptyState(
        title = title,
        text = "Refresh SDKMAN metadata to load Java distributions and versions.",
        action = "Refresh metadata",
        onAction = onRefreshMetadata,
    )
}

@Composable
private fun JdkVersionGroupsList(
    orderedGroups: List<Map.Entry<String, List<JavaVersion>>>,
    grouping: JavaVersionGrouping,
    collapsedGroups: Set<String>,
    onToggleGroup: (String) -> Unit,
    favoriteJdkVendors: Set<String>,
    onToggleFavoriteVendor: (String, Boolean) -> Unit,
    updateTargets: List<CandidateVersion>,
    catalogActions: CatalogActions,
    sdkmanHome: String?,
    protectedVersions: Set<ProtectedVersion>,
    cleanupVersions: Set<String>,
    onClean: (String, List<String>) -> Unit,
    onUninstall: (String, String) -> Unit,
    terminalLaunchState: VersionTerminalLaunchState,
    terminalLaunchController: VersionTerminalLaunchController,
) {
    ZephyrLazyScrollPane(modifier = Modifier.fillMaxSize(), spacing = 10.dp) {
        orderedGroups.forEach { (title, groupVersions) ->
            if (title.isNotBlank()) {
                item(key = "header:$title") {
                    val providerCode =
                        groupVersions
                            .firstOrNull()
                            ?.providerCode
                            .takeIf { grouping == JavaVersionGrouping.Provider }
                    val favorite = providerCode in favoriteJdkVendors
                    AccordionHeader(
                        title = title,
                        count = groupVersions.size,
                        collapsed = title in collapsedGroups,
                        onClick = { onToggleGroup(title) },
                        actionLabel =
                            providerCode?.let {
                                if (favorite) "Favorited" else "Favorite"
                            },
                        onAction =
                            providerCode?.let { code ->
                                { onToggleFavoriteVendor(code, favorite) }
                            },
                        actionLeadingGlyph =
                            providerCode?.let {
                                if (favorite) "★" else "☆"
                            },
                        actionContentDescription =
                            providerCode?.let {
                                if (favorite) {
                                    "Remove $title from favorite vendors"
                                } else {
                                    "Add $title to favorite vendors"
                                }
                            },
                    )
                }
            }
            if (title.isBlank() || title !in collapsedGroups) {
                items(groupVersions, key = { it.identifier }) { java ->
                    VersionRow(
                        candidateName = "java",
                        version = java.toCandidateVersion(),
                        updateTargets = updateTargets,
                        actions = catalogActions,
                        sdkmanHome = sdkmanHome,
                        isProtected = protectedVersions.containsTarget("java", java.identifier),
                        onClean = onClean,
                        onUninstall = onUninstall,
                        cleanupEligible = java.identifier in cleanupVersions,
                        terminalLaunching = terminalLaunchState.isLaunching("java", java.identifier),
                        terminalResult = terminalLaunchState.resultFor("java", java.identifier),
                        onOpenTerminal = { terminalLaunchController.launch(sdkmanHome, "java", java.identifier) },
                    )
                }
            }
        }
    }
}

private data class JdkFilterState(
    val query: String = "",
    val status: JavaVersionStatusFilter = JavaVersionStatusFilter.All,
    val providerCode: String? = null,
    val sort: JavaVersionSort = JavaVersionSort.Catalog,
) {
    val isActive: Boolean
        get() =
            query.isNotBlank() ||
                status != JavaVersionStatusFilter.All ||
                providerCode != null ||
                sort != JavaVersionSort.Catalog

    fun toSavedJdkFilter(name: String): SavedJdkFilter =
        SavedJdkFilter(
            name = name.filterNot(Char::isControlCharacter).trim(),
            query = query,
            status = status.name,
            providerCode = providerCode,
            sort = sort.name,
        )

    companion object {
        val Default = JdkFilterState()
    }
}

private fun SavedJdkFilter.toJdkFilterState(): JdkFilterState =
    JdkFilterState(
        query = query,
        status = JavaVersionStatusFilter.entries.firstOrNull { it.name == status } ?: JavaVersionStatusFilter.All,
        providerCode = providerCode,
        sort = JavaVersionSort.entries.firstOrNull { it.name == sort } ?: JavaVersionSort.Catalog,
    )

private enum class CatalogFilter(
    val label: String,
) {
    All("All"),
    Installed("Installed"),
    Available("Available"),
}
