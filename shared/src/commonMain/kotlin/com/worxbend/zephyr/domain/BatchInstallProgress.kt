package com.worxbend.zephyr.domain

enum class BatchItemStatus(
    val label: String,
) {
    Pending("Pending"),
    Running("Running"),
    Succeeded("Succeeded"),
    Failed("Failed"),
    Skipped("Skipped"),
    Interrupted("Interrupted"),
    Indeterminate("Could not verify"),
    ;

    /** True once the step has reached a terminal state, whether or not it succeeded. */
    val isFinished: Boolean
        get() = this != Pending && this != Running
}

data class BatchInstallProgress(
    val target: InstallTarget,
    val status: BatchItemStatus = BatchItemStatus.Pending,
    val outcome: String? = null,
)

data class BatchUninstallProgress(
    val target: UninstallTarget,
    val status: BatchItemStatus = BatchItemStatus.Pending,
    val outcome: String? = null,
)

data class SnapshotRestoreProgress(
    val command: PlannedSdkmanCommand,
    val status: BatchItemStatus = BatchItemStatus.Pending,
    val outcome: String? = null,
)
