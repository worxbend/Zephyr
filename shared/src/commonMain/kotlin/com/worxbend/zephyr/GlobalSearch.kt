package com.worxbend.zephyr

import com.worxbend.zephyr.actions.ZEPHYR_ACTIONS
import com.worxbend.zephyr.actions.ZephyrActionRequest
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.installedStateByName
import com.worxbend.zephyr.viewmodel.ZephyrRoute

internal enum class GlobalSearchKind(
    val label: String,
) {
    Page("Page"),
    Candidate("Candidate"),
    Version("Version"),
    Setting("Setting"),
    Action("Action"),
}

internal sealed interface GlobalSearchTarget {
    data class Navigate(
        val route: ZephyrRoute,
    ) : GlobalSearchTarget

    data class Execute(
        val request: ZephyrActionRequest,
    ) : GlobalSearchTarget
}

internal data class GlobalSearchItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val kind: GlobalSearchKind,
    val target: GlobalSearchTarget,
    val terms: List<String> = emptyList(),
    val shortcut: String? = null,
)

internal fun buildGlobalSearchIndex(
    candidates: List<Candidate>,
    catalog: List<CandidateCatalogItem>,
): List<GlobalSearchItem> =
    buildList {
        addPageItems()
        addSettingItems()
        addActionItems()

        val mergedCandidates = candidates.mergeForSearch()
        val catalogByName = catalog.associateBy(CandidateCatalogItem::name)
        (mergedCandidates.keys + catalogByName.keys)
            .sorted()
            .forEach { name ->
                val installed = mergedCandidates[name]
                val remote = catalogByName[name]
                val kind = installed?.kind ?: remote?.kind ?: CandidateKind.Sdk
                val displayName = installed?.displayName ?: remote?.displayName ?: name
                val installedCount = installed?.installedVersionNames?.size ?: 0
                val status =
                    if (installed != null) {
                        "$installedCount installed version(s)"
                    } else {
                        "Available from SDKMAN"
                    }
                add(
                    GlobalSearchItem(
                        id = "candidate:$name",
                        title = displayName,
                        subtitle = "${kind.searchLabel} • $status",
                        kind = GlobalSearchKind.Candidate,
                        target = GlobalSearchTarget.Navigate(kind.detailRoute(name)),
                        terms =
                            buildList {
                                add(name)
                                installed?.descriptions?.let(::addAll)
                                remote?.description?.let(::add)
                                remote?.stableVersion?.let(::add)
                            }.distinct(),
                    ),
                )
            }

        mergedCandidates.values.forEach { candidate ->
            candidate.versions.forEach { version ->
                val states =
                    buildList {
                        if (version.isDefault) add("Default")
                        if (version.isInstalled) add("Installed")
                        add(version.remoteAvailability.label)
                    }
                add(
                    GlobalSearchItem(
                        id = "version:${candidate.name}:${version.version}",
                        title = version.version,
                        subtitle = "${candidate.displayName} • ${states.joinToString(" • ")}",
                        kind = GlobalSearchKind.Version,
                        target = GlobalSearchTarget.Navigate(candidate.kind.detailRoute(candidate.name)),
                        terms = listOf(candidate.name, candidate.displayName) + states,
                    ),
                )
            }
        }
    }

internal fun searchGlobalIndex(
    items: List<GlobalSearchItem>,
    query: String,
    limit: Int = 10,
): List<GlobalSearchItem> {
    val normalized = query.trim().lowercase()
    if (normalized.isEmpty()) return items.take(limit)
    return items
        .mapNotNull { item -> item.matchScore(normalized)?.let { score -> score to item } }
        .sortedWith(
            compareBy<Pair<Int, GlobalSearchItem>> { it.first }
                .thenBy { it.second.kind.ordinal }
                .thenBy { it.second.title.lowercase() },
        ).take(limit)
        .map(Pair<Int, GlobalSearchItem>::second)
}

internal fun commandPaletteItems(items: List<GlobalSearchItem>): List<GlobalSearchItem> =
    items.filter { it.kind == GlobalSearchKind.Action || it.kind == GlobalSearchKind.Page }

private fun MutableList<GlobalSearchItem>.addPageItems() {
    listOf(
        "Overview" to ZephyrRoute.Overview,
        "Installed JDK" to ZephyrRoute.InstalledJdk,
        "Installed SDKs" to ZephyrRoute.InstalledSdks,
        "Browse JDKs" to ZephyrRoute.BrowseJdks,
        "Browse SDKs" to ZephyrRoute.BrowseSdks,
        "Local-only versions" to ZephyrRoute.LocalOnly,
        "Storage Center" to ZephyrRoute.Storage,
        "Update Center" to ZephyrRoute.UpdateCenter,
        "Batch Uninstall" to ZephyrRoute.BatchUninstall,
        "Toolchain Profiles" to ZephyrRoute.Profiles,
        "Project Workspaces" to ZephyrRoute.ProjectWorkspaces,
        "Import .sdkmanrc" to ZephyrRoute.ProjectImport,
        "Export .sdkmanrc" to ZephyrRoute.ProjectExport,
        "Environment Snapshot" to ZephyrRoute.EnvironmentSnapshot,
        "Candidate Comparison" to ZephyrRoute.Comparison,
        "Diagnostics" to ZephyrRoute.Diagnostics,
        "Task Center" to ZephyrRoute.History,
        "Settings" to ZephyrRoute.Settings,
        "About Zephyr" to ZephyrRoute.About,
    ).forEach { (title, route) ->
        add(
            GlobalSearchItem(
                id = "page:${title.lowercase()}",
                title = title,
                subtitle = "Open workspace destination",
                kind = GlobalSearchKind.Page,
                target = GlobalSearchTarget.Navigate(route),
                shortcut = workspaceShortcutLabel(route),
            ),
        )
    }
}

private fun MutableList<GlobalSearchItem>.addSettingItems() {
    listOf(
        Triple("Theme preference", "Choose System, Light, or Dark appearance", listOf("appearance", "color")),
        Triple("Information density", "Choose Compact or Comfortable spacing", listOf("ui", "layout", "spacing")),
        Triple("SDKMAN path privacy", "Show or hide the SDKMAN home path", listOf("home", "security")),
    ).forEach { (title, subtitle, terms) ->
        add(
            GlobalSearchItem(
                id = "setting:${title.lowercase()}",
                title = title,
                subtitle = subtitle,
                kind = GlobalSearchKind.Setting,
                target = GlobalSearchTarget.Navigate(ZephyrRoute.Settings),
                terms = terms,
            ),
        )
    }
}

private fun MutableList<GlobalSearchItem>.addActionItems() {
    ZEPHYR_ACTIONS.forEach { descriptor ->
        add(
            GlobalSearchItem(
                id = "action:${descriptor.id}",
                title = descriptor.title,
                subtitle = descriptor.description,
                kind = GlobalSearchKind.Action,
                target = GlobalSearchTarget.Execute(ZephyrActionRequest(descriptor.id)),
                shortcut = actionShortcutLabel(descriptor.id),
            ),
        )
    }
}

private fun GlobalSearchItem.matchScore(query: String): Int? {
    val normalizedTitle = title.lowercase()
    val searchableTerms = listOf(subtitle) + terms
    return when {
        normalizedTitle == query -> 0
        normalizedTitle.startsWith(query) -> 1
        normalizedTitle.contains(query) -> 2
        searchableTerms.any { it.lowercase().startsWith(query) } -> 3
        searchableTerms.any { it.lowercase().contains(query) } -> 4
        else -> null
    }
}

private data class MergedSearchCandidate(
    val name: String,
    val displayName: String,
    val kind: CandidateKind,
    val descriptions: List<String>,
    val installedVersionNames: Set<String>,
    val versions: List<MergedSearchVersion>,
)

private data class MergedSearchVersion(
    val version: String,
    val isInstalled: Boolean,
    val isDefault: Boolean,
    val remoteAvailability: RemoteAvailability,
)

private fun List<Candidate>.mergeForSearch(): Map<String, MergedSearchCandidate> {
    val installedByName = installedStateByName()
    return groupBy(Candidate::name).mapValues { (name, entries) ->
        val primary = entries.first()
        val installedState = installedByName[name]
        val installedNames = installedState?.installedVersions.orEmpty()
        val versions =
            entries
                .asSequence()
                .flatMap { it.installedVersions.asSequence() }
                .groupBy(CandidateVersion::version)
                .map { (versionName, versionEntries) ->
                    val isInstalled = versionEntries.any(CandidateVersion::isInstalled)
                    val isDefault =
                        versionEntries.any(CandidateVersion::isDefault) ||
                            (isInstalled && installedState?.isActiveDefault(versionName) == true)
                    val remoteAvailability =
                        when {
                            versionEntries.any(CandidateVersion::isConfirmedLocalOnly) -> RemoteAvailability.LocalOnly
                            versionEntries.any(CandidateVersion::isRemoteAvailable) -> RemoteAvailability.Available
                            else -> RemoteAvailability.Unknown
                        }
                    MergedSearchVersion(
                        version = versionName,
                        isInstalled = isInstalled,
                        isDefault = isDefault,
                        remoteAvailability = remoteAvailability,
                    )
                }
        MergedSearchCandidate(
            name = name,
            displayName = primary.displayName,
            kind = primary.kind,
            descriptions = entries.mapNotNull(Candidate::description).distinct(),
            installedVersionNames = installedNames,
            versions = versions,
        )
    }
}

private val CandidateKind.searchLabel: String
    get() = if (this == CandidateKind.Jdk) "JDK" else "SDK"

private fun CandidateKind.detailRoute(candidate: String): ZephyrRoute =
    if (this == CandidateKind.Jdk) ZephyrRoute.JdkDetail(candidate) else ZephyrRoute.SdkDetail(candidate)
