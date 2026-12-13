package com.worxbend.zephyr

import com.worxbend.zephyr.actions.ZephyrActionIds
import com.worxbend.zephyr.viewmodel.ZephyrRoute

internal object ZephyrShortcutKeys {
    const val GLOBAL_SEARCH = "Ctrl/⌘ K"
    const val COMMAND_PALETTE = "Ctrl/⌘ Shift P"
    const val OVERVIEW = "Ctrl/⌘ Shift O"
    const val INSTALLED_JDK = "Ctrl/⌘ Shift J"
    const val INSTALLED_SDKS = "Ctrl/⌘ Shift S"
    const val UPDATE_CENTER = "Ctrl/⌘ Shift U"
    const val DIAGNOSTICS = "Ctrl/⌘ Shift D"
    const val TASK_CENTER = "Ctrl/⌘ Shift H"
    const val REFRESH_INSTALLED = "Ctrl/⌘ Shift R"
    const val SCAN_LOCAL_ONLY = "Ctrl/⌘ Shift L"
    const val FOCUS_TRAVERSAL = "Tab / Shift+Tab"
    const val ACTIVATE_CONTROL = "Enter / Space"
    const val ESCAPE = "Esc"
}

internal enum class WorkspaceShortcutKey {
    O,
    J,
    S,
    U,
    D,
    H,
}

internal data class KeyboardShortcutInfo(
    val keys: String,
    val description: String,
)

internal val keyboardShortcutHelp =
    listOf(
        KeyboardShortcutInfo(ZephyrShortcutKeys.GLOBAL_SEARCH, "Open global search"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.COMMAND_PALETTE, "Open command palette"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.OVERVIEW, "Open Overview"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.INSTALLED_JDK, "Open Installed JDK"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.INSTALLED_SDKS, "Open Installed SDKs"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.UPDATE_CENTER, "Open Update Center"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.DIAGNOSTICS, "Open Diagnostics"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.TASK_CENTER, "Open Task Center"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.REFRESH_INSTALLED, "Refresh local state"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.SCAN_LOCAL_ONLY, "Scan local-only versions"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.FOCUS_TRAVERSAL, "Move focus forward / backward"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.ACTIVATE_CONTROL, "Activate the focused control"),
        KeyboardShortcutInfo(ZephyrShortcutKeys.ESCAPE, "Close active overlay or dialog"),
    )

internal fun workspaceShortcutLabel(route: ZephyrRoute): String? =
    when (route) {
        ZephyrRoute.Overview -> ZephyrShortcutKeys.OVERVIEW
        ZephyrRoute.InstalledJdk -> ZephyrShortcutKeys.INSTALLED_JDK
        ZephyrRoute.InstalledSdks -> ZephyrShortcutKeys.INSTALLED_SDKS
        ZephyrRoute.UpdateCenter -> ZephyrShortcutKeys.UPDATE_CENTER
        ZephyrRoute.Diagnostics -> ZephyrShortcutKeys.DIAGNOSTICS
        ZephyrRoute.History -> ZephyrShortcutKeys.TASK_CENTER
        else -> null
    }

internal fun actionShortcutLabel(actionId: String): String? =
    when (actionId) {
        ZephyrActionIds.REFRESH_INSTALLED -> ZephyrShortcutKeys.REFRESH_INSTALLED
        ZephyrActionIds.SCAN_LOCAL_ONLY -> ZephyrShortcutKeys.SCAN_LOCAL_ONLY
        else -> null
    }

internal fun resolveWorkspaceShortcut(
    key: WorkspaceShortcutKey,
    primaryPressed: Boolean,
    shiftPressed: Boolean,
): ZephyrRoute? {
    if (!primaryPressed || !shiftPressed) return null
    return when (key) {
        WorkspaceShortcutKey.O -> ZephyrRoute.Overview
        WorkspaceShortcutKey.J -> ZephyrRoute.InstalledJdk
        WorkspaceShortcutKey.S -> ZephyrRoute.InstalledSdks
        WorkspaceShortcutKey.U -> ZephyrRoute.UpdateCenter
        WorkspaceShortcutKey.D -> ZephyrRoute.Diagnostics
        WorkspaceShortcutKey.H -> ZephyrRoute.History
    }
}
