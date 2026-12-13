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
    fun controlCharacterCheckIncludesC0DelAndC1Controls() {
        for (code in listOf(0x00, 0x09, 0x0A, 0x1F, 0x7F, 0x80, 0x85, 0x9B, 0x9F)) {
            val ch = code.toChar()
            assertTrue(ch.isControlCharacter(), "Expected U+${code.toString(16)} to be a control character")
            assertTrue("prefix${ch}suffix".containsControlCharacters())
        }
        for (code in listOf(0x20, 0x7E, 0xA0, 0x00E9)) {
            val ch = code.toChar()
            assertFalse(ch.isControlCharacter(), "Expected U+${code.toString(16)} not to be a control character")
            assertFalse("prefix${ch}suffix".containsControlCharacters())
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
