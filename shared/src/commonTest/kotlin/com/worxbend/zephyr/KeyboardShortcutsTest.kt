package com.worxbend.zephyr

import com.worxbend.zephyr.actions.ZephyrActionIds
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyboardShortcutsTest {
    @Test
    fun resolvesPrimaryShiftWorkspaceRoutes() {
        assertEquals(
            ZephyrRoute.UpdateCenter,
            resolveWorkspaceShortcut(WorkspaceShortcutKey.U, primaryPressed = true, shiftPressed = true),
        )
        assertEquals(
            ZephyrRoute.History,
            resolveWorkspaceShortcut(WorkspaceShortcutKey.H, primaryPressed = true, shiftPressed = true),
        )
    }

    @Test
    fun ignoresIncompleteShortcutModifiers() {
        assertNull(
            resolveWorkspaceShortcut(WorkspaceShortcutKey.O, primaryPressed = true, shiftPressed = false),
        )
    }

    @Test
    fun shortcutHelpIncludesEscapeAndConsolidatedKeycapLabels() {
        assertTrue(keyboardShortcutHelp.any { it.keys == ZephyrShortcutKeys.ESCAPE })
        assertEquals(ZephyrShortcutKeys.UPDATE_CENTER, workspaceShortcutLabel(ZephyrRoute.UpdateCenter))
        assertEquals(ZephyrShortcutKeys.TASK_CENTER, workspaceShortcutLabel(ZephyrRoute.History))
        assertNull(workspaceShortcutLabel(ZephyrRoute.Settings))
        assertEquals(ZephyrShortcutKeys.REFRESH_INSTALLED, actionShortcutLabel(ZephyrActionIds.REFRESH_INSTALLED))
        assertEquals(ZephyrShortcutKeys.SCAN_LOCAL_ONLY, actionShortcutLabel(ZephyrActionIds.SCAN_LOCAL_ONLY))
        assertNull(actionShortcutLabel("zephyr.unknown"))
    }
}
