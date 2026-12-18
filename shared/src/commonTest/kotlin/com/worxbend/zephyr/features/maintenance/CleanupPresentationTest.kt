package com.worxbend.zephyr.features.maintenance

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanProgress
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanFailure
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageCleanupDisposition
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.VersionStorage
import com.worxbend.zephyr.viewmodel.ZephyrRoute
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CleanupPresentationTest {
    @Test
    fun detailReadWithoutCompletedAuditNeverAdmitsCleanupTargets() {
        val gradle = candidate("gradle", listOf("7.6", "8.0"), defaultVersion = "8.0")
        val state = readyState(candidates = listOf(gradle), scanProgress = null)

        assertTrue(trustedCleanupVersions(state, gradle).isEmpty())
        assertTrue(trustedCleanupVersionsByCandidate(state, listOf(gradle)).isEmpty())
    }

    @Test
    fun pendingActiveFailedAndUnverifiedFindingsAreNotAdmitted() {
        val pending = candidate("gradle", listOf("7.6"))
        val active = candidate("maven", listOf("3.8"))
        val failed = candidate("scala", listOf("3.3"))
        val partial = candidate("kotlin", listOf("1.9"), evidence = RemoteEvidenceState.LivePartial)
        val unknown = candidate("groovy", listOf("4.0"), evidence = RemoteEvidenceState.Unknown)
        val all = listOf(pending, active, failed, partial, unknown)
        val scanProgress =
            LocalOnlyScanProgress(
                candidates =
                    listOf(
                        LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Pending),
                        LocalOnlyCandidateScanProgress("maven", LocalOnlyCandidateScanStatus.Active),
                        LocalOnlyCandidateScanProgress(
                            candidate = "scala",
                            status = LocalOnlyCandidateScanStatus.Failed,
                            failure = LocalOnlyScanFailure("scala", "timeout"),
                        ),
                        LocalOnlyCandidateScanProgress("kotlin", LocalOnlyCandidateScanStatus.Completed, finding = partial),
                        LocalOnlyCandidateScanProgress("groovy", LocalOnlyCandidateScanStatus.Completed, finding = unknown),
                    ),
                running = true,
            )
        val state = readyState(candidates = all, scanProgress = scanProgress)

        all.forEach { assertTrue(trustedCleanupVersions(state, it).isEmpty(), "Expected no admission for ${it.name}") }
        assertTrue(trustedCleanupVersionsByCandidate(state, all).isEmpty())
    }

    @Test
    fun completedLiveAuditAdmitsOnlyIntersectingUnprotectedNonDefaultVersions() {
        val auditedGradle =
            candidate(
                name = "gradle",
                localOnlyVersions = listOf("7.5", "7.6", "8.0", "8.1"),
                defaultVersion = "8.1",
            )
        // Current state changed since audit: 7.5 is no longer local-only, 8.2 appeared outside the audit, 8.0 is protected.
        val currentGradle =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion("7.5", isInstalled = true, isDefault = false, remoteAvailability = RemoteAvailability.Available),
                        CandidateVersion("7.6", isInstalled = true, isDefault = false, remoteAvailability = RemoteAvailability.LocalOnly),
                        CandidateVersion("8.0", isInstalled = true, isDefault = false, remoteAvailability = RemoteAvailability.LocalOnly),
                        CandidateVersion("8.1", isInstalled = true, isDefault = true, remoteAvailability = RemoteAvailability.LocalOnly),
                        CandidateVersion("8.2", isInstalled = true, isDefault = false, remoteAvailability = RemoteAvailability.LocalOnly),
                    ),
                defaultVersion = "8.1",
                hasLocalOnlyVersions = true,
                localOnlyVersionCount = 4,
                localOnlyVersions = listOf("7.6", "8.0", "8.1", "8.2"),
                remoteEvidence = RemoteEvidenceState.LiveComplete,
            )
        val auditedMaven = candidate("maven", listOf("3.9.0"), defaultVersion = "3.9.0")
        val unauditedKotlin = candidate("kotlin", listOf("1.9.25"))
        val scanProgress =
            LocalOnlyScanProgress(
                candidates =
                    listOf(
                        LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, finding = auditedGradle),
                        LocalOnlyCandidateScanProgress("maven", LocalOnlyCandidateScanStatus.Completed, finding = auditedMaven),
                    ),
                running = false,
            )
        val state =
            readyState(
                candidates = listOf(currentGradle, auditedMaven, unauditedKotlin),
                scanProgress = scanProgress,
                protectedVersions = setOf(ProtectedVersion("gradle", "8.0")),
            )

        assertEquals(listOf("7.6"), trustedCleanupVersions(state, currentGradle))
        assertEquals(emptyList(), trustedCleanupVersions(state, auditedMaven))
        assertEquals(emptyList(), trustedCleanupVersions(state, unauditedKotlin))
        assertEquals(
            mapOf(
                "gradle" to listOf("7.6"),
                "maven" to emptyList(),
            ),
            trustedCleanupVersionsByCandidate(state, listOf(currentGradle, auditedMaven, unauditedKotlin)),
        )
    }

    @Test
    fun invalidatedCandidateEvidenceRevokesPreviouslyAuditedVersions() {
        val audited = candidate("gradle", listOf("7.6"), evidence = RemoteEvidenceState.LiveComplete)
        val invalidated = audited.copy(remoteEvidence = RemoteEvidenceState.Unknown)
        val scanProgress =
            LocalOnlyScanProgress(
                candidates = listOf(LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Completed, finding = audited)),
                running = false,
            )
        val state = readyState(candidates = listOf(invalidated), scanProgress = scanProgress)

        assertTrue(trustedCleanupVersions(state, invalidated).isEmpty())
        assertEquals(mapOf("gradle" to emptyList()), trustedCleanupVersionsByCandidate(state, listOf(invalidated)))
    }

    @Test
    fun storageLocalOnlyCleanupIsReviewableOnlyForVersionsTheTrustedAuditAdmitted() {
        val gradle = candidate("gradle", listOf("7.6", "8.0"))
        val scanProgress =
            LocalOnlyScanProgress(
                candidates =
                    listOf(
                        LocalOnlyCandidateScanProgress(
                            candidate = "gradle",
                            status = LocalOnlyCandidateScanStatus.Completed,
                            finding = candidate("gradle", listOf("7.6")),
                        ),
                    ),
                running = false,
            )
        val admitted = trustedCleanupVersionsByCandidate(readyState(listOf(gradle), scanProgress), listOf(gradle))
        val audited = storage("gradle", "7.6", RemoteAvailability.LocalOnly)
        val unaudited = storage("gradle", "8.0", RemoteAvailability.LocalOnly)
        assertEquals(StorageCleanupDisposition.VerifiedLocalOnly, audited.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.VerifiedLocalOnly, unaudited.cleanupDisposition)

        assertEquals(
            StorageCleanupAction.Review(SdkmanTransaction.CleanLocalOnly("gradle", listOf("7.6"))),
            storageCleanupAction(audited, admitted),
        )
        assertEquals(StorageCleanupAction.RequiresAudit, storageCleanupAction(unaudited, admitted))
        assertEquals(StorageCleanupAction.RequiresAudit, storageCleanupAction(audited, emptyMap()))
        assertEquals(StorageCleanupAction.RequiresAudit, storageCleanupAction(audited, mapOf("maven" to listOf("7.6"))))
    }

    @Test
    fun storageCleanupUninstallsOptionalVersionsAndOffersNothingForBlockedOnes() {
        val optional = storage("gradle", "8.0", RemoteAvailability.Available)
        val default = storage("gradle", "7.6", RemoteAvailability.LocalOnly, isDefault = true)
        val protected = storage("gradle", "7.5", RemoteAvailability.LocalOnly, isProtected = true)
        assertEquals(StorageCleanupDisposition.OptionalNonDefault, optional.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.BlockedDefault, default.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.BlockedProtected, protected.cleanupDisposition)
        // Even an admission for the same versions cannot unblock the current default or a protected version.
        val admitted = mapOf("gradle" to listOf("7.5", "7.6", "8.0"))

        assertEquals(
            StorageCleanupAction.Review(SdkmanTransaction.Uninstall("gradle", "8.0")),
            storageCleanupAction(optional, emptyMap()),
        )
        assertEquals(
            StorageCleanupAction.Review(SdkmanTransaction.Uninstall("gradle", "8.0")),
            storageCleanupAction(optional, admitted),
        )
        assertEquals(StorageCleanupAction.Unavailable, storageCleanupAction(default, admitted))
        assertEquals(StorageCleanupAction.Unavailable, storageCleanupAction(protected, admitted))
    }

    private fun storage(
        candidate: String,
        version: String,
        remoteAvailability: RemoteAvailability,
        isDefault: Boolean = false,
        isProtected: Boolean = false,
    ): VersionStorage =
        VersionStorage(
            candidate = candidate,
            candidateDisplayName = candidate.replaceFirstChar(Char::titlecase),
            version = version,
            measurement = StorageMeasurement.Exact(1_024),
            isDefault = isDefault,
            isProtected = isProtected,
            remoteAvailability = remoteAvailability,
        )

    private fun candidate(
        name: String,
        localOnlyVersions: List<String>,
        defaultVersion: String? = null,
        evidence: RemoteEvidenceState = RemoteEvidenceState.LiveComplete,
    ): Candidate =
        Candidate(
            name = name,
            displayName = name.replaceFirstChar(Char::titlecase),
            kind = CandidateKind.Sdk,
            installedVersions =
                localOnlyVersions.map { version ->
                    CandidateVersion(
                        version = version,
                        isInstalled = true,
                        isDefault = version == defaultVersion,
                        remoteAvailability = RemoteAvailability.LocalOnly,
                    )
                },
            defaultVersion = defaultVersion,
            hasLocalOnlyVersions = localOnlyVersions.isNotEmpty(),
            localOnlyVersionCount = localOnlyVersions.size,
            localOnlyVersions = localOnlyVersions,
            remoteEvidence = evidence,
        )

    private fun readyState(
        candidates: List<Candidate>,
        scanProgress: LocalOnlyScanProgress?,
        protectedVersions: Set<ProtectedVersion> = emptySet(),
    ): ZephyrUiState.Ready =
        ZephyrUiState.Ready(
            sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/sdkman"),
            route = ZephyrRoute.LocalOnly,
            previousRoute = null,
            candidates = candidates,
            catalog = emptyList(),
            selectedCandidate = null,
            isRefreshing = false,
            isCatalogLoading = false,
            localOnlyScanInProgress = scanProgress?.running == true,
            localOnlyScanProgress = scanProgress,
            errorMessage = null,
            lastOutcome = null,
            protectedVersions = protectedVersions,
        )
}
