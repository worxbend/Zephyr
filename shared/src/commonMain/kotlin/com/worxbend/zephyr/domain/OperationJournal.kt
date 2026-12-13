package com.worxbend.zephyr.domain

enum class OperationStatus(
    val label: String,
) {
    Running("Running"),
    Succeeded("Succeeded"),
    Failed("Failed"),
    Interrupted("Interrupted"),
    Indeterminate("Could not verify"),
}

enum class OperationStepStatus(
    val label: String,
) {
    Pending("Pending"),
    Running("Running"),
    Succeeded("Succeeded"),
    Failed("Failed"),
    Interrupted("Interrupted"),
    Indeterminate("Could not verify"),
    Skipped("Skipped"),
}

data class OperationStep(
    val index: Int,
    val command: PlannedSdkmanCommand,
    val status: OperationStepStatus = OperationStepStatus.Pending,
    val outcome: String? = null,
    val completedAtEpochMillis: Long? = null,
)

data class OperationJournalEntry(
    val id: Long,
    val transaction: SdkmanTransaction,
    val startedAtEpochMillis: Long,
    val completedAtEpochMillis: Long? = null,
    val status: OperationStatus = OperationStatus.Running,
    val outcome: String? = null,
    val steps: List<OperationStep> =
        transaction.commands.mapIndexed { index, command ->
            OperationStep(index = index, command = command)
        },
)

fun OperationJournalEntry.resumableCommands(): List<PlannedSdkmanCommand> =
    steps
        .filter {
            it.status == OperationStepStatus.Pending ||
                it.status == OperationStepStatus.Failed ||
                it.status == OperationStepStatus.Interrupted ||
                it.status == OperationStepStatus.Skipped
        }.sortedBy(OperationStep::index)
        .map(OperationStep::command)

fun OperationJournalEntry.hasIndeterminateSteps(): Boolean = steps.any { it.status == OperationStepStatus.Indeterminate }

fun OperationJournalEntry.resumeTransaction(): SdkmanTransaction? = transaction.withCommands(resumableCommands())

fun SdkmanTransaction.withCommands(commands: List<PlannedSdkmanCommand>): SdkmanTransaction? {
    if (commands.isEmpty()) return null
    return when (this) {
        is SdkmanTransaction.Install -> {
            commands
                .singleOrNull()
                ?.takeIf { it.action == SdkmanCommandAction.Install }
                ?.toSingleTransaction()
        }

        is SdkmanTransaction.BatchInstall -> {
            if (!commands.all { it.action == SdkmanCommandAction.Install }) return null
            val targets =
                commands.map { command ->
                    InstallTarget(requireNotNull(command.candidate), requireNotNull(command.version))
                }
            if (targets.distinct().size != targets.size) return null
            SdkmanTransaction.BatchInstall(targets)
        }

        is SdkmanTransaction.SnapshotRestore -> {
            if (!isValidInstallThenDefaultPlan(commands)) return null
            SdkmanTransaction.SnapshotRestore(commands)
        }

        is SdkmanTransaction.ToolchainActivation -> {
            if (!isValidInstallThenDefaultPlan(commands)) return null
            SdkmanTransaction.ToolchainActivation(profileName, commands)
        }

        is SdkmanTransaction.UpdateActivation -> {
            if (!isValidInstallThenDefaultPlan(commands)) return null
            val installCommands = commands.filter { it.action == SdkmanCommandAction.Install }
            val defaultCommands = commands.filter { it.action == SdkmanCommandAction.SetDefault }
            if (defaultCommands.isEmpty()) {
                return if (installCommands.size == 1) {
                    installCommands.single().toSingleTransaction()
                } else {
                    SdkmanTransaction.BatchInstall(
                        installCommands.map { command ->
                            InstallTarget(requireNotNull(command.candidate), requireNotNull(command.version))
                        },
                    )
                }
            }
            if (defaultCommands.distinctBy(PlannedSdkmanCommand::candidate).size != defaultCommands.size) {
                return null
            }
            val defaultPairs =
                defaultCommands
                    .map { requireNotNull(it.candidate) to requireNotNull(it.version) }
                    .toSet()
            val installPairs =
                installCommands
                    .map { requireNotNull(it.candidate) to requireNotNull(it.version) }
                    .toSet()
            if (!installPairs.all { it in defaultPairs }) return null
            SdkmanTransaction.UpdateActivation(
                defaultCommands.map { command ->
                    val candidate = requireNotNull(command.candidate)
                    val version = requireNotNull(command.version)
                    UpdateActivationTarget(
                        candidate = candidate,
                        version = version,
                        requiresInstall = (candidate to version) in installPairs,
                    )
                },
            )
        }

        is SdkmanTransaction.Uninstall -> {
            commands
                .singleOrNull()
                ?.takeIf { it.action == SdkmanCommandAction.Uninstall }
                ?.toSingleTransaction()
        }

        is SdkmanTransaction.BatchUninstall -> {
            if (!commands.all { it.action == SdkmanCommandAction.Uninstall }) return null
            val targets =
                commands.map { command ->
                    UninstallTarget(requireNotNull(command.candidate), requireNotNull(command.version))
                }
            if (targets.distinct().size != targets.size) return null
            SdkmanTransaction.BatchUninstall(targets)
        }

        is SdkmanTransaction.SetDefault -> {
            commands
                .singleOrNull()
                ?.takeIf { it.action == SdkmanCommandAction.SetDefault }
                ?.toSingleTransaction()
        }

        is SdkmanTransaction.CleanLocalOnly -> {
            if (!commands.all { it.action == SdkmanCommandAction.Uninstall }) return null
            val candidate =
                commands.map { requireNotNull(it.candidate) }.distinct().singleOrNull()
                    ?: return null
            val versions = commands.map { requireNotNull(it.version) }
            if (versions.distinct().size != versions.size) return null
            SdkmanTransaction.CleanLocalOnly(
                candidate = candidate,
                versions = versions,
            )
        }

        SdkmanTransaction.RefreshMetadata -> {
            if (commands.singleOrNull()?.action == SdkmanCommandAction.UpdateMetadata) this else null
        }

        SdkmanTransaction.SelfUpdate -> {
            if (commands.singleOrNull()?.action == SdkmanCommandAction.SelfUpdate) this else null
        }
    }
}

private fun PlannedSdkmanCommand.toSingleTransaction(): SdkmanTransaction =
    when (action) {
        SdkmanCommandAction.Install -> {
            SdkmanTransaction.Install(requireNotNull(candidate), requireNotNull(version))
        }

        SdkmanCommandAction.Uninstall -> {
            SdkmanTransaction.Uninstall(requireNotNull(candidate), requireNotNull(version))
        }

        SdkmanCommandAction.SetDefault -> {
            SdkmanTransaction.SetDefault(requireNotNull(candidate), requireNotNull(version))
        }

        SdkmanCommandAction.UpdateMetadata -> {
            SdkmanTransaction.RefreshMetadata
        }

        SdkmanCommandAction.SelfUpdate -> {
            SdkmanTransaction.SelfUpdate
        }
    }

data class JournalExportResult(
    val path: String,
    val exportedEntries: Int,
)

fun List<OperationJournalEntry>.searchOperationJournal(query: String): List<OperationJournalEntry> {
    if (query.isBlank()) return this
    return filter { entry ->
        buildString {
            append(entry.transaction.title)
            append(' ')
            append(entry.status.label)
            append(' ')
            append(entry.outcome.orEmpty())
            entry.transaction.commands.forEach { command ->
                append(' ')
                append(command.action.label)
                append(' ')
                append(command.candidate.orEmpty())
                append(' ')
                append(command.version.orEmpty())
            }
        }.contains(query, ignoreCase = true)
    }
}
