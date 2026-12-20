package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DomainContractTest {
    @Test
    fun sdkmanIdentifierValidatorsAcceptUpstreamFormatsAndRejectTraversalAndReservedNames() {
        val validVersions =
            listOf(
                "25.0.5.1+2-tem",
                "26.0.2.0+11.1-amzn",
                "11.0.33.0-fx+10-zulu",
                "swan-lake-p3",
                "latest",
                "current-1",
                "21.0.10-tem",
                "1".repeat(256),
            )
        validVersions.forEach { version ->
            assertTrue(isValidSdkmanVersion(version), "Expected valid version: $version")
        }

        val invalidVersions =
            listOf(
                "",
                "1".repeat(257),
                "current",
                "CURRENT",
                "Current",
                ".",
                "..",
                "../21",
                "21/../17",
                "21/17",
                "21\\17",
                "a..b",
                "1.0.",
                ".hidden",
                "21\u0000-tem",
                "21\n-tem",
                "21\u0085-tem",
            )
        invalidVersions.forEach { version ->
            assertFalse(isValidSdkmanVersion(version), "Expected invalid version: $version")
        }

        assertTrue(isValidSdkmanCandidateName("java"))
        assertTrue(isValidSdkmanCandidateName("spring-boot"))
        assertTrue(isValidSdkmanCandidateName("a".repeat(128)))
        val invalidCandidates =
            listOf(
                "",
                "a".repeat(129),
                "Java",
                "-java",
                "../java",
                "java/21",
                "java\\21",
                "java_1",
                "java.21",
                "java\n",
            )
        invalidCandidates.forEach { candidate ->
            assertFalse(isValidSdkmanCandidateName(candidate), "Expected invalid candidate: $candidate")
        }

        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "current")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "CURRENT")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "a..b")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "1.0.")
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedSdkmanCommand(SdkmanCommandAction.Install, "a".repeat(129), "1.0.0")
        }
    }

    @Test
    fun javaFeatureVersionAndProviderCodeHandlePlusBuildMetadataAndDotlessIdentifiers() {
        assertEquals("25", javaFeatureVersion("25+36-tem"))
        assertEquals("tem", javaProviderCode("25+36-tem"))

        assertEquals("25", javaFeatureVersion("25.0.5.1+2-tem"))
        assertEquals("tem", javaProviderCode("25.0.5.1+2-tem"))

        assertEquals("26", javaFeatureVersion("26.0.2.0+11.1-amzn"))
        assertEquals("amzn", javaProviderCode("26.0.2.0+11.1-amzn"))

        assertEquals("11", javaFeatureVersion("11.0.33.0-fx+10-zulu"))
        assertEquals("zulu", javaProviderCode("11.0.33.0-fx+10-zulu"))

        assertFalse(SdkmanSelfUpdateStatus.Failed("Offline").indeterminate)
        assertTrue(SdkmanSelfUpdateStatus.Failed("Timed out", indeterminate = true).indeterminate)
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

    @Test
    fun activityEventEnforcesNonNegativeIdentityTimestampAndNonBlankMessage() {
        val boundary =
            ActivityEvent(
                id = 0L,
                timestampEpochMillis = 0L,
                severity = ActivitySeverity.Info,
                message = "Initialized",
            )
        assertEquals(0L, boundary.id)
        assertEquals(0L, boundary.timestampEpochMillis)

        assertFailsWith<IllegalArgumentException> {
            ActivityEvent(id = -1L, timestampEpochMillis = 0L, severity = ActivitySeverity.Info, message = "Negative id")
        }
        assertFailsWith<IllegalArgumentException> {
            ActivityEvent(id = 0L, timestampEpochMillis = -1L, severity = ActivitySeverity.Info, message = "Negative timestamp")
        }
        assertFailsWith<IllegalArgumentException> {
            ActivityEvent(id = 0L, timestampEpochMillis = 0L, severity = ActivitySeverity.Info, message = "")
        }
        assertFailsWith<IllegalArgumentException> {
            ActivityEvent(id = 0L, timestampEpochMillis = 0L, severity = ActivitySeverity.Info, message = "  \t\n ")
        }
    }

    @Test
    fun diagnosticsSnapshotAndSupportBundleExportResultEnforceBounds() {
        val status = SdkmanStatus(isInstalled = true, home = "/sdkman")
        val connectivity = ConnectivityStatus(state = ConnectivityState.Unknown)
        val boundary =
            DiagnosticsSnapshot(
                generatedAtEpochMillis = 0L,
                sdkmanStatus = status,
                connectivityStatus = connectivity,
                integrityChecks = emptyList(),
                installedCandidates = 0,
                installedVersions = 0,
                localOnlyVersions = 0,
                protectedVersions = 0,
                journal = emptyList(),
            )
        assertEquals(0L, boundary.generatedAtEpochMillis)
        assertEquals(0, boundary.installedCandidates)

        assertFailsWith<IllegalArgumentException> { boundary.copy(generatedAtEpochMillis = -1L) }
        assertFailsWith<IllegalArgumentException> { boundary.copy(installedCandidates = -1) }
        assertFailsWith<IllegalArgumentException> { boundary.copy(installedVersions = -1) }
        assertFailsWith<IllegalArgumentException> { boundary.copy(localOnlyVersions = -1) }
        assertFailsWith<IllegalArgumentException> { boundary.copy(protectedVersions = -1) }

        assertEquals("/tmp/support.txt", SupportBundleExportResult("/tmp/support.txt").path)
        assertFailsWith<IllegalArgumentException> { SupportBundleExportResult("") }
        assertFailsWith<IllegalArgumentException> { SupportBundleExportResult("  \t\n ") }
    }
}
