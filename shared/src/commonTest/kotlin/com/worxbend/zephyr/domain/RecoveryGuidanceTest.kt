package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecoveryGuidanceTest {
    @Test
    fun everyTransactionSubtypeProvidesActionableRecoverySteps() {
        val installJava = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21.0.5-tem")
        val setDefaultJava = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")
        val transactions: List<SdkmanTransaction> =
            listOf(
                SdkmanTransaction.Install("java", "21.0.5-tem"),
                SdkmanTransaction.BatchInstall(listOf(InstallTarget("java", "21.0.5-tem"))),
                SdkmanTransaction.SnapshotRestore(listOf(installJava, setDefaultJava)),
                SdkmanTransaction.ToolchainActivation("Backend", listOf(installJava, setDefaultJava)),
                SdkmanTransaction.UpdateActivation(listOf(UpdateActivationTarget("java", "21.0.5-tem", requiresInstall = true))),
                SdkmanTransaction.Uninstall("java", "17.0.1-tem"),
                SdkmanTransaction.BatchUninstall(listOf(UninstallTarget("java", "17.0.1-tem"))),
                SdkmanTransaction.SetDefault("java", "21.0.5-tem"),
                SdkmanTransaction.CleanLocalOnly("java", listOf("17.0.1-tem")),
                SdkmanTransaction.RefreshMetadata,
                SdkmanTransaction.SelfUpdate,
            )

        assertEquals(11, transactions.size)
        transactions.forEach { transaction ->
            val guidance = transaction.recoveryGuidance()
            assertTrue(guidance.title.isNotBlank(), "title blank for $transaction")
            assertTrue(guidance.steps.size >= 2, "too few steps for $transaction")
            assertTrue(guidance.actions.isNotEmpty(), "no actions for $transaction")
            assertContains(guidance.actions, RecoveryAction.OpenDiagnostics)
        }
    }

    @Test
    fun installRecoveryIncludesRetryAlongsideMetadataRefreshAndDiagnostics() {
        val guidance = SdkmanTransaction.Install("java", "21.0.5-tem").recoveryGuidance()

        assertEquals(
            listOf(
                RecoveryAction.RefreshMetadata,
                RecoveryAction.OpenDiagnostics,
                RecoveryAction.Retry,
            ),
            guidance.actions,
        )
    }

    @Test
    fun cleanupRecoveryRequiresARescanBeforeRetry() {
        val actions =
            SdkmanTransaction
                .CleanLocalOnly(
                    "java",
                    listOf("17.0.1-tem"),
                ).recoveryGuidance()
                .actions

        assertEquals(RecoveryAction.ScanLocalOnly, actions.first())
        assertContains(actions, RecoveryAction.Retry)
    }
}
