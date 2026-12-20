package com.worxbend.zephyr.actions

import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.RecoveryAction
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.recoveryGuidance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun checkSdkmanUpdatesPreservesV1IdReviewGateAndNativeCoreDescriptions() {
        val descriptor = ZEPHYR_ACTIONS.single { it.id == "zephyr.review.check-sdkman-updates" }
        assertEquals(ZephyrActionIds.CHECK_SDKMAN_UPDATES, descriptor.id)
        assertTrue(descriptor.requiresReview)
        assertTrue(descriptor.allowedParameters.isEmpty())
        assertContains(descriptor.description, "\$SDKMAN_DIR")
        assertContains(descriptor.description, "SDKMAN API v2 metadata")
        assertContains(descriptor.description, "pure-Kotlin core")
        assertContains(descriptor.description, "without modifying external CLI files")

        assertEquals(
            listOf(PlannedSdkmanCommand(SdkmanCommandAction.SelfUpdate)),
            SdkmanTransaction.SelfUpdate.commands,
        )
        assertFalse(SdkmanTransaction.SelfUpdate.destructive)
        assertContains(SdkmanTransaction.SelfUpdate.description, "\$SDKMAN_DIR")
        assertContains(SdkmanTransaction.SelfUpdate.description, "SDKMAN API v2 metadata")
        assertContains(SdkmanTransaction.SelfUpdate.description, "pure-Kotlin core")
        assertContains(SdkmanTransaction.SelfUpdate.description, "without modifying external CLI files")

        val guidance = SdkmanTransaction.SelfUpdate.recoveryGuidance()
        assertTrue(guidance.steps.any { "\$SDKMAN_DIR" in it && "pure-Kotlin core" in it })
        assertContains(guidance.actions, RecoveryAction.OpenDiagnostics)
        assertContains(guidance.actions, RecoveryAction.Retry)
    }
}
