package com.worxbend.zephyr.domain

data class DiagnosticsSnapshot(
    val generatedAtEpochMillis: Long,
    val sdkmanStatus: SdkmanStatus,
    val connectivityStatus: ConnectivityStatus,
    val integrityChecks: List<IntegrityCheck>,
    val installedCandidates: Int,
    val installedVersions: Int,
    val localOnlyVersions: Int,
    val protectedVersions: Int,
    val journal: List<OperationJournalEntry>,
) {
    init {
        require(generatedAtEpochMillis >= 0L) { "Diagnostics snapshot timestamp cannot be negative." }
        require(installedCandidates >= 0) { "Installed candidate count cannot be negative." }
        require(installedVersions >= 0) { "Installed version count cannot be negative." }
        require(localOnlyVersions >= 0) { "Local-only version count cannot be negative." }
        require(protectedVersions >= 0) { "Protected version count cannot be negative." }
    }
}

data class SupportBundleExportResult(
    val path: String,
) {
    init {
        require(path.isNotBlank()) { "Support bundle export path must not be blank." }
    }
}
