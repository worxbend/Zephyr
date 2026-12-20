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
) {
    init {
        require(index >= 0) { "Operation step index cannot be negative." }
        require(completedAtEpochMillis == null || completedAtEpochMillis >= 0) {
            "Operation step completion timestamp cannot be negative."
        }
    }
}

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
) {
    init {
        require(id > 0) { "Operation journal entry ID must be positive." }
        require(startedAtEpochMillis >= 0) { "Operation start timestamp cannot be negative." }
        require(completedAtEpochMillis == null || completedAtEpochMillis >= startedAtEpochMillis) {
            "Operation completion timestamp cannot precede start timestamp."
        }
        require(steps.map(OperationStep::index) == steps.indices.toList()) {
            "Operation step indices must be unique, ordered, and contiguous from zero."
        }
        require(steps.map(OperationStep::command) == transaction.commands) {
            "Operation steps must match the expected transaction plan."
        }
        require(steps.all { it.completedAtEpochMillis == null || it.completedAtEpochMillis >= startedAtEpochMillis }) {
            "Operation step completion timestamp cannot precede operation start timestamp."
        }
    }
}

fun OperationJournalEntry.resumableCommands(): List<PlannedSdkmanCommand> {
    if (status == OperationStatus.Running || status == OperationStatus.Succeeded) return emptyList()
    val unverifiedInstallTargets =
        steps
            .asSequence()
            .filter { it.status.blocksDependentDefault() }
            .mapNotNull { step ->
                when (val typed = step.command.toTypedCommand()) {
                    is TypedSdkmanCommand.Install -> typed.candidate to typed.version

                    is TypedSdkmanCommand.Uninstall,
                    is TypedSdkmanCommand.SetDefault,
                    TypedSdkmanCommand.UpdateMetadata,
                    TypedSdkmanCommand.SelfUpdate,
                    -> null
                }
            }.toSet()
    return steps
        .filter { it.status.isResumable() }
        .filterNot { step ->
            when (val typed = step.command.toTypedCommand()) {
                is TypedSdkmanCommand.SetDefault -> (typed.candidate to typed.version) in unverifiedInstallTargets

                is TypedSdkmanCommand.Install,
                is TypedSdkmanCommand.Uninstall,
                TypedSdkmanCommand.UpdateMetadata,
                TypedSdkmanCommand.SelfUpdate,
                -> false
            }
        }.sortedBy(OperationStep::index)
        .map(OperationStep::command)
}

private fun OperationStepStatus.blocksDependentDefault(): Boolean =
    when (this) {
        OperationStepStatus.Running,
        OperationStepStatus.Indeterminate,
        -> true

        OperationStepStatus.Pending,
        OperationStepStatus.Succeeded,
        OperationStepStatus.Failed,
        OperationStepStatus.Interrupted,
        OperationStepStatus.Skipped,
        -> false
    }

private fun OperationStepStatus.isResumable(): Boolean =
    when (this) {
        OperationStepStatus.Pending,
        OperationStepStatus.Failed,
        OperationStepStatus.Interrupted,
        OperationStepStatus.Skipped,
        -> true

        OperationStepStatus.Running,
        OperationStepStatus.Succeeded,
        OperationStepStatus.Indeterminate,
        -> false
    }

fun OperationJournalEntry.hasIndeterminateSteps(): Boolean = steps.any { it.status == OperationStepStatus.Indeterminate }

fun OperationJournalEntry.resumeTransaction(): SdkmanTransaction? = transaction.withCommands(resumableCommands())

fun SdkmanTransaction.withCommands(commands: List<PlannedSdkmanCommand>): SdkmanTransaction? {
    if (commands.isEmpty()) return null
    val typedCommands = commands.map(PlannedSdkmanCommand::toTypedCommand)
    return when (this) {
        is SdkmanTransaction.Install -> {
            when (val single = typedCommands.singleOrNull()) {
                is TypedSdkmanCommand.Install -> SdkmanTransaction.Install(single.candidate, single.version)

                is TypedSdkmanCommand.Uninstall,
                is TypedSdkmanCommand.SetDefault,
                TypedSdkmanCommand.UpdateMetadata,
                TypedSdkmanCommand.SelfUpdate,
                null,
                -> null
            }
        }

        is SdkmanTransaction.BatchInstall -> {
            val targets =
                typedCommands.map { command ->
                    when (command) {
                        is TypedSdkmanCommand.Install -> InstallTarget(command.candidate, command.version)

                        is TypedSdkmanCommand.Uninstall,
                        is TypedSdkmanCommand.SetDefault,
                        TypedSdkmanCommand.UpdateMetadata,
                        TypedSdkmanCommand.SelfUpdate,
                        -> return null
                    }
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
            val installCommands = typedCommands.filterIsInstance<TypedSdkmanCommand.Install>()
            val defaultCommands = typedCommands.filterIsInstance<TypedSdkmanCommand.SetDefault>()
            if (defaultCommands.isEmpty()) {
                return if (installCommands.size == 1) {
                    val install = installCommands.single()
                    SdkmanTransaction.Install(install.candidate, install.version)
                } else {
                    SdkmanTransaction.BatchInstall(
                        installCommands.map { InstallTarget(it.candidate, it.version) },
                    )
                }
            }
            val defaultPairs = defaultCommands.mapTo(linkedSetOf()) { it.candidate to it.version }
            val installPairs = installCommands.mapTo(linkedSetOf()) { it.candidate to it.version }
            if (!installPairs.all { it in defaultPairs }) return null
            SdkmanTransaction
                .UpdateActivation(
                    defaultCommands.map { command ->
                        UpdateActivationTarget(
                            candidate = command.candidate,
                            version = command.version,
                            requiresInstall = (command.candidate to command.version) in installPairs,
                        )
                    },
                ).takeIf { it.commands == commands }
        }

        is SdkmanTransaction.Uninstall -> {
            when (val single = typedCommands.singleOrNull()) {
                is TypedSdkmanCommand.Uninstall -> SdkmanTransaction.Uninstall(single.candidate, single.version)

                is TypedSdkmanCommand.Install,
                is TypedSdkmanCommand.SetDefault,
                TypedSdkmanCommand.UpdateMetadata,
                TypedSdkmanCommand.SelfUpdate,
                null,
                -> null
            }
        }

        is SdkmanTransaction.BatchUninstall -> {
            val targets =
                typedCommands.map { command ->
                    when (command) {
                        is TypedSdkmanCommand.Uninstall -> UninstallTarget(command.candidate, command.version)

                        is TypedSdkmanCommand.Install,
                        is TypedSdkmanCommand.SetDefault,
                        TypedSdkmanCommand.UpdateMetadata,
                        TypedSdkmanCommand.SelfUpdate,
                        -> return null
                    }
                }
            if (targets.distinct().size != targets.size) return null
            SdkmanTransaction.BatchUninstall(targets)
        }

        is SdkmanTransaction.SetDefault -> {
            when (val single = typedCommands.singleOrNull()) {
                is TypedSdkmanCommand.SetDefault -> SdkmanTransaction.SetDefault(single.candidate, single.version)

                is TypedSdkmanCommand.Install,
                is TypedSdkmanCommand.Uninstall,
                TypedSdkmanCommand.UpdateMetadata,
                TypedSdkmanCommand.SelfUpdate,
                null,
                -> null
            }
        }

        is SdkmanTransaction.CleanLocalOnly -> {
            val uninstalls =
                typedCommands.map { command ->
                    when (command) {
                        is TypedSdkmanCommand.Uninstall -> command

                        is TypedSdkmanCommand.Install,
                        is TypedSdkmanCommand.SetDefault,
                        TypedSdkmanCommand.UpdateMetadata,
                        TypedSdkmanCommand.SelfUpdate,
                        -> return null
                    }
                }
            val candidate = uninstalls.map(TypedSdkmanCommand.Uninstall::candidate).distinct().singleOrNull() ?: return null
            val versions = uninstalls.map(TypedSdkmanCommand.Uninstall::version)
            if (versions.distinct().size != versions.size) return null
            SdkmanTransaction.CleanLocalOnly(
                candidate = candidate,
                versions = versions,
            )
        }

        SdkmanTransaction.RefreshMetadata -> {
            if (typedCommands.singleOrNull() == TypedSdkmanCommand.UpdateMetadata) this else null
        }

        SdkmanTransaction.SelfUpdate -> {
            if (typedCommands.singleOrNull() == TypedSdkmanCommand.SelfUpdate) this else null
        }
    }
}

data class JournalExportResult(
    val path: String,
    val exportedEntries: Int,
) {
    init {
        require(path.isNotBlank()) { "Journal export path must not be blank." }
        require(exportedEntries >= 0) { "Exported journal entry count cannot be negative." }
    }
}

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
