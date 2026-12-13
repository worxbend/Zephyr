package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DomainContractTest {
    @Test
    fun sdkmanIdentifierValidatorsRejectReservedCurrentAndOversizedCandidateNames() {
        assertFalse(isValidSdkmanVersion("current"))
        assertFalse(isValidSdkmanVersion("CURRENT"))
        assertFalse(isValidSdkmanVersion("Current"))
        assertTrue(isValidSdkmanVersion("current-1"))
        assertTrue(isValidSdkmanVersion("21.0.10-tem"))

        assertTrue(isValidSdkmanCandidateName("a".repeat(128)))
        assertFalse(isValidSdkmanCandidateName("a".repeat(129)))
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "current")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "CURRENT")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "a".repeat(129), "1.0.0")
        }
    }

    @Test
    fun readRetryStatusEnforcesAttemptBounds() {
        val valid = ReadRetryStatus(RetryableReadOperation.InstalledCandidates, nextAttempt = 2, maximumAttempts = 3)
        assertEquals(2, valid.nextAttempt)
        assertEquals(3, valid.maximumAttempts)

        assertFailsWith<IllegalArgumentException> {
            ReadRetryStatus(RetryableReadOperation.InstalledCandidates, nextAttempt = 1, maximumAttempts = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ReadRetryStatus(RetryableReadOperation.InstalledCandidates, nextAttempt = 0, maximumAttempts = 3)
        }
        assertFailsWith<IllegalArgumentException> {
            ReadRetryStatus(RetryableReadOperation.InstalledCandidates, nextAttempt = 4, maximumAttempts = 3)
        }
    }

    @Test
    fun plannedTargetCommandsRequireValidatedTargets() {
        for (action in listOf(SdkmanCommandAction.Install, SdkmanCommandAction.Uninstall, SdkmanCommandAction.SetDefault)) {
            assertFailsWith<IllegalArgumentException> { PlannedSdkmanCommand(action) }
            assertFailsWith<IllegalArgumentException> { PlannedSdkmanCommand(action, "gradle", null) }
            assertFailsWith<IllegalArgumentException> { PlannedSdkmanCommand(action, "../gradle", "8.0") }
            assertFailsWith<IllegalArgumentException> { PlannedSdkmanCommand(action, "gradle", "8.0;bad") }
        }
    }

    @Test
    fun metadataCommandsCannotCarryUnrelatedTargets() {
        for (action in listOf(SdkmanCommandAction.UpdateMetadata, SdkmanCommandAction.SelfUpdate)) {
            assertEquals(action, PlannedSdkmanCommand(action).action)
            assertFailsWith<IllegalArgumentException> { PlannedSdkmanCommand(action, "gradle", "8.0") }
        }
    }

    @Test
    fun commandSuccessCannotDisagreeWithVerificationStatus() {
        for (status in CommandOutcomeStatus.entries) {
            val succeeded =
                status in
                    setOf(CommandOutcomeStatus.Applied, CommandOutcomeStatus.AppliedWithWarning, CommandOutcomeStatus.AlreadySatisfied)
            assertEquals(succeeded, CommandOutcome(succeeded, "fixture", status).success)
            assertFailsWith<IllegalArgumentException> { CommandOutcome(!succeeded, "fixture", status) }
        }
    }
}
