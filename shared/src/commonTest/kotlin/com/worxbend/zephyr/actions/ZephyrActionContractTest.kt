package com.worxbend.zephyr.actions

import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.RecoveryAction
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.recoveryGuidance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun pinsAllSixV1ContractIdsAndReviewRequirements() {
        assertEquals(1, ZEPHYR_ACTION_CONTRACT_VERSION)
        assertEquals("zephyr.read.refresh-installed", ZephyrActionIds.REFRESH_INSTALLED)
        assertEquals("zephyr.read.scan-local-only", ZephyrActionIds.SCAN_LOCAL_ONLY)
        assertEquals("zephyr.read.refresh-connectivity", ZephyrActionIds.REFRESH_CONNECTIVITY)
        assertEquals("zephyr.read.run-connection-diagnostics", ZephyrActionIds.RUN_DIAGNOSTICS)
        assertEquals("zephyr.review.refresh-metadata", ZephyrActionIds.REFRESH_METADATA)
        assertEquals("zephyr.review.check-sdkman-updates", ZephyrActionIds.CHECK_SDKMAN_UPDATES)

        val expectedById =
            mapOf(
                "zephyr.read.refresh-installed" to false,
                "zephyr.read.scan-local-only" to false,
                "zephyr.read.refresh-connectivity" to false,
                "zephyr.read.run-connection-diagnostics" to false,
                "zephyr.review.refresh-metadata" to true,
                "zephyr.review.check-sdkman-updates" to true,
            )
        assertEquals(expectedById.keys.toList(), ZEPHYR_ACTIONS.map(ZephyrActionDescriptor::id))
        assertEquals(expectedById, ZEPHYR_ACTIONS.associate { it.id to it.requiresReview })
    }

    @Test
    fun descriptorSelfValidationRejectsInvalidMetadataAndPrefixMismatches() {
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.review.refresh-metadata", "Refresh", "Description", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.refresh-installed", "Refresh", "Description", requiresReview = true)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.refresh-installed", "   ", "Description", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.refresh-installed", "Title\nBad", "Description", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.refresh-installed", "Title", "   ", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.refresh-installed", "Title", "Desc\u0085Bad", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor(" ", "Title", "Description", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("a".repeat(MAX_ACTION_ID_LENGTH + 1), "Title", "Description", requiresReview = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ZephyrActionDescriptor("zephyr.read.bad\u0000id", "Title", "Description", requiresReview = false)
        }
        for (nonV1Id in listOf("plugin.custom", "zephyr.write.install", "zephyr.read.", "zephyr.review.", "zephyr.read.   ")) {
            assertFailsWith<IllegalArgumentException>("id=$nonV1Id requiresReview=false") {
                ZephyrActionDescriptor(nonV1Id, "Title", "Description", requiresReview = false)
            }
            assertFailsWith<IllegalArgumentException>("id=$nonV1Id requiresReview=true") {
                ZephyrActionDescriptor(nonV1Id, "Title", "Description", requiresReview = true)
            }
        }

        val maxParamKey = "k".repeat(MAX_ACTION_ID_LENGTH)
        val validWithMaxParam =
            ZephyrActionDescriptor(
                id = "zephyr.read.custom-check",
                title = "Title",
                description = "Description",
                requiresReview = false,
                allowedParameters = setOf(maxParamKey),
            )
        assertEquals(setOf(maxParamKey), validWithMaxParam.allowedParameters)

        for (badParamKey in listOf("", "   ", "k".repeat(MAX_ACTION_ID_LENGTH + 1), "bad\nkey", "bad\u0000key")) {
            assertFailsWith<IllegalArgumentException>("paramKey=$badParamKey") {
                ZephyrActionDescriptor(
                    id = "zephyr.read.custom-check",
                    title = "Title",
                    description = "Description",
                    requiresReview = false,
                    allowedParameters = setOf(badParamKey),
                )
            }
        }
    }

    @Test
    fun descriptorTightensActionSuffixAndAllowedParameterKebabCaseSyntax() {
        val validDescriptor =
            ZephyrActionDescriptor(
                id = "zephyr.read.custom-check-2",
                title = "Custom check",
                description = "Runs a custom read check.",
                requiresReview = false,
                allowedParameters = setOf("candidate", "target-version", "v2"),
            )
        assertEquals(setOf("candidate", "target-version", "v2"), validDescriptor.allowedParameters)

        val invalidTokens =
            listOf(
                "refresh installed",
                " leading-space",
                "trailing-space ",
                "Refresh-Installed",
                "camelCase",
                "UPPER",
                "snake_case",
                "dot.separated",
                "path/segment",
                "../escape",
                "back\\slash",
                "semi;colon",
                "-leading-hyphen",
                "trailing-hyphen-",
                "double--hyphen",
            )
        for (invalidToken in invalidTokens) {
            assertFailsWith<IllegalArgumentException>("read suffix=$invalidToken") {
                ZephyrActionDescriptor(
                    id = "zephyr.read.$invalidToken",
                    title = "Title",
                    description = "Description",
                    requiresReview = false,
                )
            }
            assertFailsWith<IllegalArgumentException>("review suffix=$invalidToken") {
                ZephyrActionDescriptor(
                    id = "zephyr.review.$invalidToken",
                    title = "Title",
                    description = "Description",
                    requiresReview = true,
                )
            }
            assertFailsWith<IllegalArgumentException>("allowedParameter=$invalidToken") {
                ZephyrActionDescriptor(
                    id = "zephyr.read.custom-check",
                    title = "Title",
                    description = "Description",
                    requiresReview = false,
                    allowedParameters = setOf(invalidToken),
                )
            }
        }
    }

    @Test
    fun validationErrorChecksSchemaVersionBoundedIdsControlCharactersAndParameterValues() {
        for (badVersion in listOf(0, -1, 2)) {
            val request = ZephyrActionRequest(ZephyrActionIds.REFRESH_INSTALLED, contractVersion = badVersion)
            assertEquals("Unsupported action contract version.", request.validationError())
            assertNull(request.resolveAction())
        }

        assertEquals("Unknown action ID.", ZephyrActionRequest("").validationError())
        assertEquals("Unknown action ID.", ZephyrActionRequest("plugin.unknown").validationError())

        val oversizedId = "a".repeat(MAX_ACTION_ID_LENGTH + 1)
        assertEquals("Invalid action ID.", ZephyrActionRequest(oversizedId).validationError())
        assertNull(ZephyrActionRequest(oversizedId).resolveAction())

        for (controlId in listOf(
            "${ZephyrActionIds.REFRESH_INSTALLED}\u0000",
            "${ZephyrActionIds.REFRESH_INSTALLED}\n",
            "${ZephyrActionIds.REFRESH_INSTALLED}\u007F",
            "${ZephyrActionIds.REFRESH_INSTALLED}\u0085",
            "${ZephyrActionIds.REFRESH_INSTALLED}\u009F",
        )) {
            assertEquals("Invalid action ID.", ZephyrActionRequest(controlId).validationError())
            assertNull(ZephyrActionRequest(controlId).resolveAction())
        }

        assertTrue(isValidActionParameterValue(""))
        assertTrue(isValidActionParameterValue("normal-value 123"))
        assertTrue(isValidActionParameterValue("a".repeat(MAX_ACTION_PARAMETER_VALUE_LENGTH)))
        assertFalse(isValidActionParameterValue("a".repeat(MAX_ACTION_PARAMETER_VALUE_LENGTH + 1)))
        for (invalidValue in listOf("a\u0000b", "a\tb", "a\nb", "a\rb", "a\u001Fb", "a\u007Fb", "a\u0080b", "a\u0085b", "a\u009Fb")) {
            assertFalse(isValidActionParameterValue(invalidValue), "Expected control-character rejection for $invalidValue")
        }
    }
}
