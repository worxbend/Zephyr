package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.SnapshotRestoreProgress

/**
 * Returns the shared restore [progress] only when it belongs to the imported snapshot's remaining [plan].
 *
 * The progress list is also written by toolchain activations and earlier restores, so it is attributed to
 * this snapshot only when every remaining command was part of that run. Returns null otherwise.
 */
internal fun restoreRunFor(
    plan: List<PlannedSdkmanCommand>,
    progress: List<SnapshotRestoreProgress>,
): List<SnapshotRestoreProgress>? {
    if (plan.isEmpty() || progress.isEmpty()) return null
    val runCommands = progress.mapTo(HashSet()) { it.command }
    return progress.takeIf { plan.all(runCommands::contains) }
}
