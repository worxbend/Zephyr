package com.worxbend.zephyr.domain

enum class DesiredStateSourceKind(
    val label: String,
) {
    Profile("Profile"),
    Snapshot("Snapshot"),
}

data class DesiredCandidateState(
    val candidate: String,
    val defaultVersion: String?,
    val installedVersions: List<String>,
) {
    init {
        require(isValidSdkmanCandidateName(candidate)) { "Invalid desired-state candidate." }
        require(defaultVersion == null || isValidSdkmanVersion(defaultVersion)) {
            "Invalid desired-state default version."
        }
        require(installedVersions.isNotEmpty()) { "A desired candidate requires at least one installed version." }
        require(installedVersions.all(::isValidSdkmanVersion)) { "Invalid desired-state version." }
        require(installedVersions.distinct().size == installedVersions.size) {
            "Desired-state versions must be unique."
        }
        require(defaultVersion == null || defaultVersion in installedVersions) {
            "The desired default must also be a desired installed version."
        }
    }
}

data class DesiredToolchainState(
    val schemaVersion: Int = CURRENT_DESIRED_STATE_SCHEMA,
    val sourceKind: DesiredStateSourceKind,
    val sourceLabel: String,
    val candidates: List<DesiredCandidateState>,
) {
    init {
        require(schemaVersion == CURRENT_DESIRED_STATE_SCHEMA) { "Unsupported desired-state schema." }
        require(sourceLabel.isNotBlank()) { "A desired-state source label is required." }
        require(sourceLabel.length <= MAX_TOOLCHAIN_PROFILE_NAME_LENGTH) {
            "Desired-state source label cannot exceed $MAX_TOOLCHAIN_PROFILE_NAME_LENGTH characters."
        }
        require(!sourceLabel.containsControlCharacters()) {
            "Desired-state source labels cannot contain control characters."
        }
        require(candidates.isNotEmpty()) { "A desired state requires at least one candidate." }
        require(candidates.distinctBy(DesiredCandidateState::candidate).size == candidates.size) {
            "Desired-state candidates must be unique."
        }
    }

    fun repairActivationOrNull(drift: DesiredStateDrift): SdkmanTransaction.ToolchainActivation? {
        val commands = drift.remediationCommands
        if (commands.isEmpty()) return null
        val profileName =
            "Desired state · $sourceLabel"
                .take(MAX_TOOLCHAIN_PROFILE_NAME_LENGTH)
                .trimEnd()
        return SdkmanTransaction.ToolchainActivation(
            profileName = profileName,
            commands = commands,
        )
    }
}

data class DesiredStateDrift(
    val missingVersions: List<InstallTarget>,
    val defaultChanges: List<InstallTarget>,
    val extraInstalledVersions: List<InstallTarget>,
    val localOnlyDesiredVersions: List<InstallTarget>,
) {
    init {
        require(missingVersions.all(InstallTarget::hasValidIdentifiers)) {
            "Invalid missing desired-state target."
        }
        require(missingVersions.distinct().size == missingVersions.size) {
            "Missing desired-state versions must be unique."
        }
        require(defaultChanges.all(InstallTarget::hasValidIdentifiers)) {
            "Invalid default-change target."
        }
        require(defaultChanges.distinctBy(InstallTarget::candidate).size == defaultChanges.size) {
            "Default changes must target unique candidates."
        }
        require(extraInstalledVersions.all(InstallTarget::hasValidIdentifiers)) {
            "Invalid extra installed target."
        }
        require(extraInstalledVersions.distinct().size == extraInstalledVersions.size) {
            "Extra installed versions must be unique."
        }
        require(localOnlyDesiredVersions.all(InstallTarget::hasValidIdentifiers)) {
            "Invalid local-only desired target."
        }
        require(localOnlyDesiredVersions.distinct().size == localOnlyDesiredVersions.size) {
            "Local-only desired versions must be unique."
        }
    }

    val isAligned: Boolean
        get() =
            missingVersions.isEmpty() &&
                defaultChanges.isEmpty() &&
                extraInstalledVersions.isEmpty()

    val remediationCommands: List<PlannedSdkmanCommand>
        get() = buildInstallThenDefaultCommands(missingVersions, defaultChanges)
}

private fun InstallTarget.hasValidIdentifiers(): Boolean = isValidSdkmanCandidateName(candidate) && isValidSdkmanVersion(version)

private data class InstallAndDefaultPlan(
    val missingVersions: List<InstallTarget>,
    val defaultChanges: List<InstallTarget>,
)

internal fun buildInstallThenDefaultCommands(
    missingVersions: List<InstallTarget>,
    defaultChanges: List<InstallTarget>,
): List<PlannedSdkmanCommand> =
    missingVersions.map {
        PlannedSdkmanCommand(SdkmanCommandAction.Install, it.candidate, it.version)
    } +
        defaultChanges.map {
            PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, it.candidate, it.version)
        }

private fun planInstallAndDefaultTargets(
    desired: List<DesiredCandidateState>,
    currentByName: Map<String, CandidateInstalledState>,
): InstallAndDefaultPlan {
    val sortedDesired = desired.sortedBy(DesiredCandidateState::candidate)
    val missing =
        sortedDesired.flatMap { target ->
            val installed = currentByName[target.candidate]?.installedVersions.orEmpty()
            target.installedVersions
                .filterNot { it in installed }
                .sorted()
                .map { InstallTarget(target.candidate, it) }
        }
    val defaults =
        sortedDesired.mapNotNull { target ->
            val current = currentByName[target.candidate]
            target.defaultVersion
                ?.takeIf { current?.isActiveDefault(it) != true }
                ?.let { InstallTarget(target.candidate, it) }
        }
    return InstallAndDefaultPlan(
        missingVersions = missing,
        defaultChanges = defaults,
    )
}

internal fun planInstallThenDefault(
    desired: List<DesiredCandidateState>,
    currentCandidates: List<Candidate>,
): List<PlannedSdkmanCommand> = planInstallThenDefaultByState(desired, currentCandidates.installedStateByName())

internal fun planInstallThenDefaultByState(
    desired: List<DesiredCandidateState>,
    currentByName: Map<String, CandidateInstalledState>,
): List<PlannedSdkmanCommand> {
    require(desired.distinctBy(DesiredCandidateState::candidate).size == desired.size) {
        "Desired-state candidates must be unique."
    }
    val plan = planInstallAndDefaultTargets(desired, currentByName)
    return buildInstallThenDefaultCommands(plan.missingVersions, plan.defaultChanges)
}

fun calculateDesiredStateDrift(
    desired: DesiredToolchainState,
    currentCandidates: List<Candidate>,
): DesiredStateDrift {
    val currentByName = currentCandidates.installedStateByName()
    val plan = planInstallAndDefaultTargets(desired.candidates, currentByName)
    val desiredByName = desired.candidates.associateBy(DesiredCandidateState::candidate)
    val sortedDesired = desired.candidates.sortedBy(DesiredCandidateState::candidate)
    val extras =
        currentByName.values
            .asSequence()
            .filter { isValidSdkmanCandidateName(it.candidate) }
            .flatMap { current ->
                val desiredVersions = desiredByName[current.candidate]?.installedVersions.orEmpty().toSet()
                current.installedVersions
                    .asSequence()
                    .filter { isValidSdkmanVersion(it) && it !in desiredVersions }
                    .map { InstallTarget(current.candidate, it) }
            }.sortedWith(compareBy(InstallTarget::candidate, InstallTarget::version))
            .toList()
    val localOnlyDesired =
        sortedDesired.flatMap { target ->
            val installedLocalOnly = currentByName[target.candidate]?.installedLocalOnlyVersions.orEmpty()
            target.installedVersions
                .filter { it in installedLocalOnly }
                .sorted()
                .map { InstallTarget(target.candidate, it) }
        }
    return DesiredStateDrift(
        missingVersions = plan.missingVersions,
        defaultChanges = plan.defaultChanges,
        extraInstalledVersions = extras,
        localOnlyDesiredVersions = localOnlyDesired,
    )
}

const val CURRENT_DESIRED_STATE_SCHEMA = 1
const val MAX_TOOLCHAIN_PROFILE_NAME_LENGTH = 120
