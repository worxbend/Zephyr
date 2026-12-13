package com.worxbend.zephyr.settings

import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion

data class PortablePreferences(
    val themePreference: ThemePreference,
    val uiDensity: UiDensity,
    val textScale: TextScale,
    val motionPreference: MotionPreference,
    val metadataRefreshSchedule: MetadataRefreshSchedule,
    val updateNotificationPolicy: UpdateNotificationPolicy,
    val operationNotificationPolicy: OperationNotificationPolicy,
    val cleanupGracePeriod: CleanupGracePeriod,
    val showSdkmanHome: Boolean,
    val favoriteCandidates: Set<String>,
    val favoriteJdkVendors: Set<String>,
    val recentCandidates: List<String>,
    val toolchainProfiles: List<ToolchainProfile>,
    val navigationWidthDp: Int,
    val installedViewMode: CollectionViewMode,
    val catalogViewMode: CollectionViewMode,
    val savedJdkFilters: List<SavedJdkFilter>,
)

fun AppSettings.portablePreferences(): PortablePreferences =
    PortablePreferences(
        themePreference,
        uiDensity,
        textScale,
        motionPreference,
        metadataRefreshSchedule,
        updateNotificationPolicy,
        operationNotificationPolicy,
        cleanupGracePeriod,
        showSdkmanHome,
        favoriteCandidates,
        favoriteJdkVendors,
        recentCandidates,
        toolchainProfiles,
        navigationWidthDp,
        installedViewMode,
        catalogViewMode,
        savedJdkFilters,
    )

fun AppSettings.applyPortablePreferences(portable: PortablePreferences): AppSettings =
    copy(
        themePreference = portable.themePreference,
        uiDensity = portable.uiDensity,
        textScale = portable.textScale,
        motionPreference = portable.motionPreference,
        metadataRefreshSchedule = portable.metadataRefreshSchedule,
        updateNotificationPolicy = portable.updateNotificationPolicy,
        operationNotificationPolicy = portable.operationNotificationPolicy,
        cleanupGracePeriod = portable.cleanupGracePeriod,
        showSdkmanHome = portable.showSdkmanHome,
        favoriteCandidates = portable.favoriteCandidates,
        favoriteJdkVendors = portable.favoriteJdkVendors,
        recentCandidates = portable.recentCandidates,
        toolchainProfiles = portable.toolchainProfiles,
        navigationWidthDp = portable.navigationWidthDp.normalizedNavigationWidth(),
        installedViewMode = portable.installedViewMode,
        catalogViewMode = portable.catalogViewMode,
        savedJdkFilters = portable.savedJdkFilters,
    )

fun renderPortablePreferences(value: PortablePreferences): String {
    validatePortablePreferences(value)
    return buildString {
        appendLine("zephyr-portable-preferences=1")
        appendLine("theme=${value.themePreference.name}")
        appendLine("density=${value.uiDensity.name}")
        appendLine("text-scale=${value.textScale.name}")
        appendLine("motion=${value.motionPreference.name}")
        appendLine("refresh=${value.metadataRefreshSchedule.name}")
        appendLine("update-notifications=${value.updateNotificationPolicy.name}")
        appendLine("operation-notifications=${value.operationNotificationPolicy.name}")
        appendLine("cleanup-grace=${value.cleanupGracePeriod.name}")
        appendLine("show-sdkman-home=${value.showSdkmanHome}")
        appendLine("installed-view=${value.installedViewMode.name}")
        appendLine("catalog-view=${value.catalogViewMode.name}")
        appendLine("navigation-width=${value.navigationWidthDp.normalizedNavigationWidth()}")
        value.favoriteCandidates.sorted().forEach { appendLine("favorite-candidate\t${it.escaped()}") }
        value.favoriteJdkVendors.sorted().forEach { appendLine("favorite-vendor\t${it.escaped()}") }
        value.recentCandidates.distinct().forEach { appendLine("recent\t${it.escaped()}") }
        value.toolchainProfiles.sortedBy { it.name }.forEach { profile ->
            profile.targets.sortedBy { it.candidate }.forEach { target ->
                appendLine("profile\t${profile.name.escaped()}\t${target.candidate.escaped()}\t${target.version.escaped()}")
            }
        }
        value.savedJdkFilters.sortedBy { it.name }.forEach {
            appendLine(
                listOf("filter", it.name, it.query, it.status, it.providerCode.orEmpty(), it.sort)
                    .joinToString("\t") { field -> field.escaped() },
            )
        }
    }
}

private fun validatePortablePreferences(value: PortablePreferences) {
    value.favoriteCandidates.forEach { candidate ->
        require(candidate.isNotBlank()) { "Favorite candidate must not be blank." }
    }
    value.favoriteJdkVendors.forEach { vendor ->
        require(vendor.isNotBlank()) { "Favorite vendor must not be blank." }
    }
    value.recentCandidates.forEach { candidate ->
        require(candidate.isNotBlank()) { "Recent candidate must not be blank." }
    }
    val seenProfileNames = linkedSetOf<String>()
    value.toolchainProfiles.forEach { profile ->
        require(profile.name.isNotBlank()) { "Profile name must not be blank." }
        require(!profile.name.containsControlCharacters()) { "Profile name cannot contain control characters." }
        require(seenProfileNames.add(profile.name)) { "Duplicate profile name '${profile.name}'." }
        require(profile.targets.isNotEmpty()) { "Profile '${profile.name}' must have at least one target." }
        val seenCandidates = linkedSetOf<String>()
        profile.targets.forEach { target ->
            require(isValidSdkmanCandidateName(target.candidate)) { "Invalid profile candidate name." }
            require(isValidSdkmanVersion(target.version)) { "Invalid profile version identifier." }
            require(seenCandidates.add(target.candidate)) {
                "Duplicate candidate '${target.candidate}' in profile '${profile.name}'."
            }
        }
    }
    value.savedJdkFilters.forEach { filter ->
        require(filter.name.isNotBlank()) { "Saved filter name must not be blank." }
    }
}

private val V1_SCALAR_KEYS: Set<String> =
    setOf(
        "theme",
        "density",
        "text-scale",
        "motion",
        "refresh",
        "update-notifications",
        "operation-notifications",
        "cleanup-grace",
        "show-sdkman-home",
        "installed-view",
        "catalog-view",
        "navigation-width",
    )

fun parsePortablePreferences(content: String): PortablePreferences {
    val lines = content.lineSequence().filter(String::isNotBlank).toList()
    require(lines.firstOrNull() == "zephyr-portable-preferences=1") { "Unsupported portable preferences schema." }
    val scalars = linkedMapOf<String, String>()
    val favoriteCandidates = linkedSetOf<String>()
    val favoriteJdkVendors = linkedSetOf<String>()
    val recentCandidates = linkedSetOf<String>()
    val profileTargets = linkedMapOf<String, MutableList<InstallTarget>>()
    val profileCandidates = linkedMapOf<String, MutableSet<String>>()
    val savedJdkFilters = mutableListOf<SavedJdkFilter>()

    for (line in lines.drop(1)) {
        if ('\t' !in line) {
            val separatorIndex = line.indexOf('=')
            require(separatorIndex > 0) { "Malformed portable preference line." }
            val key = line.substring(0, separatorIndex)
            require(key in V1_SCALAR_KEYS) { "Unsupported portable preference key: $key." }
            require(key !in scalars) { "Duplicate portable preference key: $key." }
            scalars[key] = line.substring(separatorIndex + 1)
            continue
        }
        val rawFields = line.split('\t')
        when (val tag = rawFields.first()) {
            "favorite-candidate" -> {
                require(rawFields.size == 2) { "Malformed favorite-candidate record." }
                val value = rawFields[1].unescaped()
                require(value.isNotBlank()) { "Favorite candidate must not be blank." }
                favoriteCandidates += value
            }

            "favorite-vendor" -> {
                require(rawFields.size == 2) { "Malformed favorite-vendor record." }
                val value = rawFields[1].unescaped()
                require(value.isNotBlank()) { "Favorite vendor must not be blank." }
                favoriteJdkVendors += value
            }

            "recent" -> {
                require(rawFields.size == 2) { "Malformed recent record." }
                val value = rawFields[1].unescaped()
                require(value.isNotBlank()) { "Recent candidate must not be blank." }
                recentCandidates += value
            }

            "profile" -> {
                val (profileName, target) = parseProfileTarget(rawFields)
                val seenCandidates = profileCandidates.getOrPut(profileName) { linkedSetOf() }
                require(seenCandidates.add(target.candidate)) {
                    "Duplicate candidate '${target.candidate}' in profile '$profileName'."
                }
                profileTargets.getOrPut(profileName) { mutableListOf() } += target
            }

            "filter" -> {
                require(rawFields.size == 6) { "Malformed filter record." }
                val name = rawFields[1].unescaped()
                require(name.isNotBlank()) { "Saved filter name must not be blank." }
                savedJdkFilters +=
                    SavedJdkFilter(
                        name,
                        rawFields[2].unescaped(),
                        rawFields[3].unescaped(),
                        rawFields[4].unescaped().ifBlank { null },
                        rawFields[5].unescaped(),
                    )
            }

            else -> {
                throw IllegalArgumentException("Unsupported portable preferences record: $tag.")
            }
        }
    }

    fun scalar(key: String) = requireNotNull(scalars[key]) { "Missing $key preference." }
    val profiles = profileTargets.map { (name, targets) -> ToolchainProfile(name, targets.toList()) }
    return PortablePreferences(
        enumValueOf(scalar("theme")),
        enumValueOf(scalar("density")),
        enumValueOf(scalar("text-scale")),
        enumValueOf(scalar("motion")),
        enumValueOf(scalar("refresh")),
        enumValueOf(scalar("update-notifications")),
        enumValueOf(scalar("operation-notifications")),
        enumValueOf(scalar("cleanup-grace")),
        scalar("show-sdkman-home").toBooleanStrict(),
        favoriteCandidates.toSet(),
        favoriteJdkVendors.toSet(),
        recentCandidates.toList(),
        profiles.toList(),
        scalar("navigation-width").toInt().normalizedNavigationWidth(),
        enumValueOf(scalar("installed-view")),
        enumValueOf(scalar("catalog-view")),
        savedJdkFilters.toList(),
    )
}

private fun parseProfileTarget(rawFields: List<String>): Pair<String, InstallTarget> {
    require(rawFields.size == 4) { "Malformed profile record." }
    val name = rawFields[1].unescaped()
    val candidate = rawFields[2].unescaped()
    val version = rawFields[3].unescaped()
    require(name.isNotBlank()) { "Profile name must not be blank." }
    require(!name.containsControlCharacters()) { "Profile name cannot contain control characters." }
    require(isValidSdkmanCandidateName(candidate)) { "Invalid profile candidate name." }
    require(isValidSdkmanVersion(version)) { "Invalid profile version identifier." }
    return name to InstallTarget(candidate, version)
}

private fun String.escaped(): String =
    replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

private fun String.unescaped(): String {
    val result = StringBuilder()
    var escaped = false
    forEach { character ->
        if (escaped) {
            result.append(
                when (character) {
                    '\\' -> '\\'
                    't' -> '\t'
                    'n' -> '\n'
                    'r' -> '\r'
                    else -> throw IllegalArgumentException("Unsupported escape sequence: \\$character.")
                },
            )
            escaped = false
        } else if (character == '\\') {
            escaped = true
        } else {
            result.append(character)
        }
    }
    require(!escaped) { "Unterminated escape sequence in portable preferences." }
    return result.toString()
}
