package com.worxbend.zephyr.domain

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalOnlyAuditContractTest {
    @Test
    fun candidateProgressEnforcesFindingAndFailureCandidateIdentity() {
        val failedWithoutDetail =
            LocalOnlyCandidateScanProgress(
                candidate = "gradle",
                status = LocalOnlyCandidateScanStatus.Failed,
                failure = null,
            )
        assertTrue(LocalOnlyScanProgress(listOf(failedWithoutDetail), running = false).failures.isEmpty())

        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress(
                candidate = "gradle",
                status = LocalOnlyCandidateScanStatus.Completed,
                finding = candidate("java"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress(
                candidate = "gradle",
                status = LocalOnlyCandidateScanStatus.Failed,
                failure = LocalOnlyScanFailure("java", "wrong candidate"),
            )
        }
    }

    @Test
    fun scanNormalizesStaleActiveCarryOverEntriesToPending() =
        runTest {
            val snapshot = listOf(candidate("java"), candidate("gradle"))
            val staleInitial =
                LocalOnlyScanProgress(
                    candidates =
                        listOf(
                            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Active),
                            LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Pending),
                        ),
                    running = true,
                )

            val result =
                LocalOnlyAudit(concurrencyLimit = 1).scan(
                    installedSnapshot = snapshot,
                    initialProgress = staleInitial,
                    targetCandidates = setOf("gradle"),
                    readCandidate = { name -> candidate(name).copy(remoteEvidence = RemoteEvidenceState.LiveComplete) },
                    publish = {},
                )

            assertFalse(result.running)
            assertTrue(result.activeCandidates.isEmpty())
            assertEquals(
                LocalOnlyCandidateScanStatus.Pending,
                result.candidates.first { it.candidate == "java" }.status,
            )
            assertEquals(
                LocalOnlyCandidateScanStatus.Completed,
                result.candidates.first { it.candidate == "gradle" }.status,
            )
        }

    @Test
    fun scanRecordsCandidateNameMismatchAsFailureWithoutAborting() =
        runTest {
            val snapshot = listOf(candidate("java"), candidate("gradle"))

            val result =
                LocalOnlyAudit(concurrencyLimit = 1).scan(
                    installedSnapshot = snapshot,
                    readCandidate = { name ->
                        if (name == "java") {
                            candidate("kotlin").copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
                        } else {
                            candidate(name).copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
                        }
                    },
                    publish = {},
                )

            assertFalse(result.running)
            assertEquals(listOf("java"), result.failures.map(LocalOnlyScanFailure::candidate))
            assertEquals(listOf("gradle"), result.trustedFindings.map(Candidate::name))
            assertEquals(
                LocalOnlyCandidateScanStatus.Failed,
                result.candidates.first { it.candidate == "java" }.status,
            )
        }

    @Test
    fun scanReplacesBlankExceptionMessagesWithFallbackFailureText() =
        runTest {
            val snapshot = listOf(candidate("java"), candidate("gradle"))

            val result =
                LocalOnlyAudit(concurrencyLimit = 1).scan(
                    installedSnapshot = snapshot,
                    readCandidate = { name ->
                        when (name) {
                            "java" -> throw IllegalStateException("   ")
                            else -> throw object : Exception(" \t\n ") {}
                        }
                    },
                    publish = {},
                )

            assertFalse(result.running)
            val failuresByCandidate = result.failures.associateBy(LocalOnlyScanFailure::candidate)
            assertEquals(setOf("java", "gradle"), failuresByCandidate.keys)
            val javaMessage = failuresByCandidate.getValue("java").message
            assertTrue(javaMessage.isNotBlank())
            assertEquals("IllegalStateException", javaMessage)
            assertEquals("Candidate read failed.", failuresByCandidate.getValue("gradle").message)
        }

    private fun candidate(name: String) =
        Candidate(
            name = name,
            displayName = name,
            kind = if (name == "java") CandidateKind.Jdk else CandidateKind.Sdk,
            installedVersions = emptyList(),
            defaultVersion = null,
            hasLocalOnlyVersions = false,
            localOnlyVersionCount = 0,
            localOnlyVersions = emptyList(),
        )
}
