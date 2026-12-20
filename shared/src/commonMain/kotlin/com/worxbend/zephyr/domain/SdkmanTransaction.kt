package com.worxbend.zephyr.domain

enum class SdkmanCommandAction(
    val label: String,
) {
    Install("Install"),
    Uninstall("Uninstall"),
    SetDefault("Set default"),
    UpdateMetadata("Update metadata"),
    SelfUpdate("Verify & refresh metadata"),
}

data class PlannedSdkmanCommand(
    val action: SdkmanCommandAction,
    val candidate: String? = null,
    val version: String? = null,
) {
    init {
        when (action) {
            SdkmanCommandAction.Install,
            SdkmanCommandAction.Uninstall,
            SdkmanCommandAction.SetDefault,
            -> requireValidTarget(requireNotNull(candidate), requireNotNull(version))

            SdkmanCommandAction.UpdateMetadata,
            SdkmanCommandAction.SelfUpdate,
            -> require(candidate == null && version == null) { "This command does not accept a candidate or version." }
        }
    }
}

internal sealed interface TypedSdkmanCommand {
    data class Install(
        val candidate: String,
        val version: String,
    ) : TypedSdkmanCommand

    data class Uninstall(
        val candidate: String,
        val version: String,
    ) : TypedSdkmanCommand

    data class SetDefault(
        val candidate: String,
        val version: String,
    ) : TypedSdkmanCommand

    data object UpdateMetadata : TypedSdkmanCommand

    data object SelfUpdate : TypedSdkmanCommand
}

internal fun PlannedSdkmanCommand.toTypedCommand(): TypedSdkmanCommand =
    when (action) {
        SdkmanCommandAction.Install -> {
            TypedSdkmanCommand.Install(
                candidate = requireNotNull(candidate) { "Install command is missing a candidate." },
                version = requireNotNull(version) { "Install command is missing a version." },
            )
        }

        SdkmanCommandAction.Uninstall -> {
            TypedSdkmanCommand.Uninstall(
                candidate = requireNotNull(candidate) { "Uninstall command is missing a candidate." },
                version = requireNotNull(version) { "Uninstall command is missing a version." },
            )
        }

        SdkmanCommandAction.SetDefault -> {
            TypedSdkmanCommand.SetDefault(
                candidate = requireNotNull(candidate) { "SetDefault command is missing a candidate." },
                version = requireNotNull(version) { "SetDefault command is missing a version." },
            )
        }

        SdkmanCommandAction.UpdateMetadata -> {
            TypedSdkmanCommand.UpdateMetadata
        }

        SdkmanCommandAction.SelfUpdate -> {
            TypedSdkmanCommand.SelfUpdate
        }
    }

sealed interface SdkmanTransaction {
    val title: String
    val description: String
    val confirmationLabel: String
    val destructive: Boolean
    val commands: List<PlannedSdkmanCommand>

    data class Install(
        val candidate: String,
        val version: String,
    ) : SdkmanTransaction {
        init {
            requireValidTarget(candidate, version)
        }

        override val title = "Install $version?"
        override val description =
            "Zephyr will download $version from SDKMAN API v2 and install it for ${displayNameFor(candidate)} in \$SDKMAN_DIR."
        override val confirmationLabel = "Install"
        override val destructive = false
        override val commands = listOf(PlannedSdkmanCommand(SdkmanCommandAction.Install, candidate, version))
    }

    data class BatchInstall(
        val targets: List<InstallTarget>,
    ) : SdkmanTransaction {
        init {
            require(targets.isNotEmpty()) { "A batch install requires at least one target." }
            targets.forEach { requireValidTarget(it.candidate, it.version) }
            require(targets.distinct().size == targets.size) { "Batch install targets must be unique." }
        }

        override val title = "Install ${targets.size} toolchain items?"
        override val description =
            "Zephyr will install the selected SDKMAN targets sequentially and report each result independently."
        override val confirmationLabel = "Install selected"
        override val destructive = false
        override val commands =
            targets.map {
                PlannedSdkmanCommand(SdkmanCommandAction.Install, it.candidate, it.version)
            }
    }

    data class SnapshotRestore(
        override val commands: List<PlannedSdkmanCommand>,
    ) : SdkmanTransaction {
        init {
            requireValidInstallThenDefaultPlan(commands, "Snapshot restore")
        }

        override val title = "Restore ${commands.size} snapshot step(s)?"
        override val description =
            "Zephyr will run missing installs first, then restore persisted defaults. Completed steps remain applied if a later step fails."
        override val confirmationLabel = "Restore snapshot"
        override val destructive = false
    }

    data class ToolchainActivation(
        val profileName: String,
        override val commands: List<PlannedSdkmanCommand>,
    ) : SdkmanTransaction {
        init {
            require(profileName.isNotBlank()) { "A toolchain activation requires a profile name." }
            require(profileName.length <= MAX_TOOLCHAIN_PROFILE_NAME_LENGTH) {
                "Toolchain activation profile name cannot exceed $MAX_TOOLCHAIN_PROFILE_NAME_LENGTH characters."
            }
            require(!profileName.containsControlCharacters()) {
                "Toolchain activation profile names cannot contain control characters."
            }
            requireValidInstallThenDefaultPlan(commands, "Toolchain activation")
        }

        override val title = "Activate “${profileName.trim()}”?"
        override val description =
            "Zephyr will install missing targets first, then align persisted defaults. No installed version will be removed."
        override val confirmationLabel = "Activate profile"
        override val destructive = false
    }

    data class UpdateActivation(
        val targets: List<UpdateActivationTarget>,
    ) : SdkmanTransaction {
        init {
            require(targets.isNotEmpty()) { "An update activation requires at least one target." }
            targets.forEach { requireValidTarget(it.candidate, it.version) }
            require(targets.distinctBy(UpdateActivationTarget::candidate).size == targets.size) {
                "Update activation candidates must be unique."
            }
        }

        override val title = "Activate ${targets.size} stable update(s)?"
        override val description =
            if (targets.any(UpdateActivationTarget::requiresInstall)) {
                "Zephyr will install missing stable targets first, then make every selected target the persisted SDKMAN default."
            } else {
                "Zephyr will make every selected installed stable target the persisted SDKMAN default. No download is required."
            }
        override val confirmationLabel =
            if (targets.any(UpdateActivationTarget::requiresInstall)) "Install and activate" else "Activate selected"
        override val destructive = false
        override val commands =
            buildInstallThenDefaultCommands(
                missingVersions =
                    targets
                        .filter(UpdateActivationTarget::requiresInstall)
                        .map { InstallTarget(it.candidate, it.version) },
                defaultChanges = targets.map { InstallTarget(it.candidate, it.version) },
            )
    }

    data class Uninstall(
        val candidate: String,
        val version: String,
    ) : SdkmanTransaction {
        init {
            requireValidTarget(candidate, version)
        }

        override val title = "Uninstall $version?"
        override val description =
            "Zephyr will remove $version for ${displayNameFor(candidate)} from \$SDKMAN_DIR. " +
                "Reinstalling it may require another download."
        override val confirmationLabel = "Uninstall"
        override val destructive = true
        override val commands = listOf(PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, candidate, version))
    }

    data class BatchUninstall(
        val targets: List<UninstallTarget>,
    ) : SdkmanTransaction {
        init {
            require(targets.isNotEmpty()) { "A batch uninstall requires at least one target." }
            targets.forEach { requireValidTarget(it.candidate, it.version) }
            require(targets.distinct().size == targets.size) { "Batch uninstall targets must be unique." }
        }

        override val title = "Uninstall ${targets.size} versions?"
        override val description =
            "Zephyr will remove the selected non-default, unprotected versions sequentially and report every result."
        override val confirmationLabel = "Uninstall selected"
        override val destructive = true
        override val commands =
            targets.map {
                PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, it.candidate, it.version)
            }
    }

    data class SetDefault(
        val candidate: String,
        val version: String,
    ) : SdkmanTransaction {
        init {
            requireValidTarget(candidate, version)
        }

        override val title = "Change the default version?"
        override val description = "$version will become the persisted SDKMAN default for ${displayNameFor(candidate)}."
        override val confirmationLabel = "Make default"
        override val destructive = false
        override val commands = listOf(PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, candidate, version))
    }

    data class CleanLocalOnly(
        val candidate: String,
        val versions: List<String>,
    ) : SdkmanTransaction {
        init {
            require(versions.isNotEmpty()) { "A cleanup transaction requires at least one version." }
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            require(versions.all(::isValidSdkmanVersion)) { "Invalid SDKMAN version identifier." }
            require(versions.distinct().size == versions.size) { "Cleanup versions must be unique." }
        }

        override val title = "Clean local-only versions?"
        override val description =
            "Zephyr will re-verify and remove ${versions.size} local-only version(s) from ${displayNameFor(candidate)}. " +
                "If every installed version is removed, the package may disappear from Installed."
        override val confirmationLabel = "Clean"
        override val destructive = true
        override val commands =
            versions.map {
                PlannedSdkmanCommand(SdkmanCommandAction.Uninstall, candidate, it)
            }
    }

    data object RefreshMetadata : SdkmanTransaction {
        override val title = "Refresh SDKMAN metadata?"
        override val description =
            "Zephyr will refresh SDKMAN API v2 candidate metadata in \$SDKMAN_DIR before reloading the catalog."
        override val confirmationLabel = "Refresh metadata"
        override val destructive = false
        override val commands = listOf(PlannedSdkmanCommand(SdkmanCommandAction.UpdateMetadata))
    }

    data object SelfUpdate : SdkmanTransaction {
        override val title = "Verify SDKMAN home and refresh metadata?"
        override val description =
            "Zephyr will verify \$SDKMAN_DIR and refresh SDKMAN API v2 metadata with its built-in pure-Kotlin core " +
                "without modifying external CLI files or executing remote shell scripts."
        override val confirmationLabel = "Verify and refresh"
        override val destructive = false
        override val commands = listOf(PlannedSdkmanCommand(SdkmanCommandAction.SelfUpdate))
    }
}

data class InstallTarget(
    val candidate: String,
    val version: String,
)

data class UpdateActivationTarget(
    val candidate: String,
    val version: String,
    val requiresInstall: Boolean,
)

data class UninstallTarget(
    val candidate: String,
    val version: String,
)

internal fun hasInstallBeforeDefaultOrder(commands: List<PlannedSdkmanCommand>): Boolean {
    val firstDefault = commands.indexOfFirst { it.action == SdkmanCommandAction.SetDefault }
    return firstDefault < 0 || commands.drop(firstDefault).all { it.action == SdkmanCommandAction.SetDefault }
}

internal fun hasUniqueDefaultCandidates(commands: List<PlannedSdkmanCommand>): Boolean {
    val defaultCommands = commands.filter { it.action == SdkmanCommandAction.SetDefault }
    return defaultCommands.distinctBy(PlannedSdkmanCommand::candidate).size == defaultCommands.size
}

internal fun installThenDefaultPlanViolation(
    commands: List<PlannedSdkmanCommand>,
    label: String = "Plan",
): String? =
    when {
        commands.isEmpty() -> {
            "$label requires at least one step."
        }

        !commands.all {
            it.action == SdkmanCommandAction.Install || it.action == SdkmanCommandAction.SetDefault
        } -> {
            "$label supports only install and default steps."
        }

        commands.distinct().size != commands.size -> {
            "$label steps must be unique."
        }

        !hasInstallBeforeDefaultOrder(commands) -> {
            "$label must run every install before changing defaults."
        }

        !hasUniqueDefaultCandidates(commands) -> {
            "$label default steps must target unique candidates."
        }

        else -> {
            null
        }
    }

internal fun isValidInstallThenDefaultPlan(commands: List<PlannedSdkmanCommand>): Boolean =
    installThenDefaultPlanViolation(commands) == null

internal fun requireValidInstallThenDefaultPlan(
    commands: List<PlannedSdkmanCommand>,
    label: String,
) {
    installThenDefaultPlanViolation(commands, label)?.let { violation ->
        throw IllegalArgumentException(violation)
    }
}

private fun requireValidTarget(
    candidate: String,
    version: String,
) {
    require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
    require(isValidSdkmanVersion(version)) { "Invalid SDKMAN version identifier." }
}
