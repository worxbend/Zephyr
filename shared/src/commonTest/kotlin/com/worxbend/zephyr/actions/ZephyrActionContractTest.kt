package com.worxbend.zephyr.actions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ZephyrActionContractTest {
    @Test
    fun versionOnePublicConstantNamesRemainSourceCompatible() {
        assertEquals(ZephyrActionIds.REFRESH_INSTALLED, ZephyrActionIds.RefreshInstalled)
        assertEquals(ZephyrActionIds.SCAN_LOCAL_ONLY, ZephyrActionIds.ScanLocalOnly)
        assertEquals(ZephyrActionIds.REFRESH_CONNECTIVITY, ZephyrActionIds.RefreshConnectivity)
        assertEquals(ZephyrActionIds.RUN_DIAGNOSTICS, ZephyrActionIds.RunDiagnostics)
        assertEquals(ZephyrActionIds.REFRESH_METADATA, ZephyrActionIds.RefreshMetadata)
        assertEquals(ZephyrActionIds.CHECK_SDKMAN_UPDATES, ZephyrActionIds.CheckSdkmanUpdates)
    }

    @Test
    fun stableActionIdsAreUniqueAndRequestsRejectUnknownSurfaceArea() {
        assertEquals(ZEPHYR_ACTIONS.size, ZEPHYR_ACTIONS.distinctBy { it.id }.size)
        assertEquals(null, ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED).validationError())
        assertEquals(
            null,
            ZephyrActionRequest(ZephyrActionIds.RUN_DIAGNOSTICS).validationError(),
        )
        assertEquals("Unknown action ID.", ZephyrActionRequest("plugin.unknown").validationError())
        assertEquals(
            "Action contains unsupported parameters.",
            ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, parameters = mapOf("path" to "/tmp")).validationError(),
        )
    }

    @Test
    fun typedActionsMapOneToOneAndResolveOnlyValidRequests() {
        assertEquals(ZEPHYR_ACTIONS.map(ZephyrActionDescriptor::id), ZephyrAction.entries.map(ZephyrAction::id))
        for (action in ZephyrAction.entries) {
            assertEquals(action, ZephyrAction.fromId(action.id))
            assertEquals(action, ZephyrActionRequest(action.id).resolveAction())
        }
        assertNull(ZephyrAction.fromId("plugin.unknown"))
        assertNull(ZephyrActionRequest("plugin.unknown").resolveAction())
        assertNull(
            ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, contractVersion = ZEPHYR_ACTION_CONTRACT_VERSION + 1)
                .resolveAction(),
        )
        assertNull(
            ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, parameters = mapOf("extra" to "x\u007F"))
                .resolveAction(),
        )
    }
}
