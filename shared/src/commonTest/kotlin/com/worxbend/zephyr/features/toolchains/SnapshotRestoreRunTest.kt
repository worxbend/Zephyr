package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SnapshotRestoreProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SnapshotRestoreRunTest {
    private val installJava = PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21.0.5-tem")
    private val defaultJava = PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21.0.5-tem")
    private val installGradle = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "9.1.0")

    @Test
    fun progressFromAnUnrelatedRunIsNotAttributedToTheSnapshot() {
        val unrelated = listOf(SnapshotRestoreProgress(installGradle, BatchItemStatus.Failed))

        assertNull(restoreRunFor(listOf(installJava, defaultJava), unrelated))
    }

    @Test
    fun progressCoveringTheWholePlanIsReturned() {
        val progress =
            listOf(
                SnapshotRestoreProgress(installJava, BatchItemStatus.Succeeded),
                SnapshotRestoreProgress(defaultJava, BatchItemStatus.Failed),
            )

        assertEquals(progress, restoreRunFor(listOf(installJava, defaultJava), progress))
    }

    @Test
    fun emptyPlanOrEmptyProgressHasNoLastRun() {
        val progress = listOf(SnapshotRestoreProgress(installJava, BatchItemStatus.Succeeded))

        assertNull(restoreRunFor(emptyList(), progress))
        assertNull(restoreRunFor(listOf(installJava), emptyList()))
    }

    @Test
    fun partiallyRestoredPlanStillMatchesTheRunThatProducedIt() {
        val progress =
            listOf(
                SnapshotRestoreProgress(installJava, BatchItemStatus.Succeeded),
                SnapshotRestoreProgress(defaultJava, BatchItemStatus.Interrupted),
            )

        assertEquals(progress, restoreRunFor(listOf(defaultJava), progress))
    }

    @Test
    fun planWithACommandOutsideTheRunIsNotAttributed() {
        val progress = listOf(SnapshotRestoreProgress(installJava, BatchItemStatus.Succeeded))

        assertNull(restoreRunFor(listOf(installJava, installGradle), progress))
    }
}
