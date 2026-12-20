package com.worxbend.zephyr.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalOnlyAuditContractTest {
    @Test
    fun boundsConcurrentReadsAndPublishesDeterministicPartialProgress() =
        runTest {
            // The audit reads on the single-threaded test dispatcher, so plain counters are exact.
            var active = 0
            var maximumActive = 0
            val publications = mutableListOf<LocalOnlyScanProgress>()
            val snapshot = listOf("java", "gradle", "kotlin", "maven", "ant").map(::candidate)
            val started = snapshot.associate { it.name to CompletableDeferred<Unit>() }
            val release = snapshot.associate { it.name to CompletableDeferred<Unit>() }

            val scan =
                async {
                    LocalOnlyAudit(concurrencyLimit = 2).scan(
                        installedSnapshot = snapshot,
                        readCandidate = { name ->
                            active++
                            maximumActive = maxOf(maximumActive, active)
                            started.getValue(name).complete(Unit)
                            try {
                                release.getValue(name).await()
                            } finally {
                                active--
                            }
                            candidate(name).copy(
                                hasLocalOnlyVersions = true,
                                localOnlyVersionCount = 1,
                                localOnlyVersions = listOf("$name-local"),
                                remoteEvidence = RemoteEvidenceState.LiveComplete,
                            )
                        },
                        publish = publications::add,
                    )
                }

            try {
                runCurrent()
                assertTrue(started.getValue("java").isCompleted)
                assertTrue(started.getValue("gradle").isCompleted)
                assertFalse(started.getValue("kotlin").isCompleted)
                assertFalse(started.getValue("maven").isCompleted)
                assertFalse(started.getValue("ant").isCompleted)
                assertEquals(2, active)
                assertEquals(2, maximumActive)

                release.getValue("java").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("kotlin").isCompleted)
                assertFalse(started.getValue("maven").isCompleted)
                assertEquals(2, active)
                assertEquals(2, maximumActive)
                assertTrue(publications.any { it.running && it.completed == 1 && it.activeCandidates.size == 2 })

                release.getValue("gradle").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("maven").isCompleted)
                assertFalse(started.getValue("ant").isCompleted)
                assertEquals(2, active)

                release.getValue("kotlin").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("ant").isCompleted)
                assertEquals(2, active)

                release.getValue("maven").complete(Unit)
                release.getValue("ant").complete(Unit)
                runCurrent()

                val complete = scan.await()
                assertEquals(2, maximumActive)
                assertEquals(0, active)
                assertTrue(publications.any { it.running && it.completed in 1 until snapshot.size })
                assertEquals(snapshot.map(Candidate::name), complete.candidates.map { it.candidate })
                assertEquals(snapshot.map(Candidate::name), complete.trustedFindings.map(Candidate::name))
                assertEquals(snapshot.size, complete.completed)
                assertFalse(complete.running)
            } finally {
                release.values.forEach { it.complete(Unit) }
            }
        }

    @Test
    fun failureDoesNotDiscardSuccessAndRetryTargetsOnlyFailedCandidate() =
        runTest {
            val snapshot = listOf(candidate("java"), candidate("gradle"), candidate("kotlin"))
            val firstReads = mutableListOf<String>()
            val first =
                LocalOnlyAudit(concurrencyLimit = 2).scan(
                    installedSnapshot = snapshot,
                    readCandidate = { name ->
                        firstReads += name
                        if (name == "gradle") error("temporary read failure")
                        candidate(name).copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
                    },
                    publish = {},
                )

            assertEquals(listOf("gradle"), first.failures.map(LocalOnlyScanFailure::candidate))
            assertEquals(listOf("java", "kotlin"), first.trustedFindings.map(Candidate::name))
            assertEquals(snapshot.map(Candidate::name).toSet(), firstReads.toSet())

            val retryReads = mutableListOf<String>()
            val retried =
                LocalOnlyAudit(concurrencyLimit = 2).scan(
                    installedSnapshot = snapshot,
                    initialProgress = first,
                    targetCandidates = setOf("gradle"),
                    readCandidate = { name ->
                        retryReads += name
                        candidate(name).copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
                    },
                    publish = {},
                )

            assertEquals(listOf("gradle"), retryReads)
            assertTrue(retried.failures.isEmpty())
            assertEquals(snapshot.map(Candidate::name), retried.trustedFindings.map(Candidate::name))
        }

    @Test
    fun cancellationStopsTheAuditInsteadOfPublishingAFalseCompletion() =
        runTest {
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val publications = mutableListOf<LocalOnlyScanProgress>()
            val audit =
                async {
                    LocalOnlyAudit(concurrencyLimit = 1).scan(
                        installedSnapshot = listOf(candidate("java")),
                        readCandidate = {
                            readStarted.complete(Unit)
                            releaseRead.await()
                            candidate(it).copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
                        },
                        publish = publications::add,
                    )
                }
            try {
                runCurrent()
                readStarted.await()

                audit.cancelAndJoin()

                assertTrue(audit.isCancelled)
                assertFailsWith<CancellationException> { audit.await() }
                assertTrue(publications.none { !it.running && it.completed == it.total })
            } finally {
                releaseRead.complete(Unit)
            }
        }

    @Test
    fun candidateProgressEnforcesStatusPayloadInvariants() {
        val finding = candidate("java")
        val failure = LocalOnlyScanFailure("java", "boom")
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Pending, finding = finding)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Active, finding = finding)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Failed, finding = finding)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Pending, failure = failure)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Active, failure = failure)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Completed, finding = finding, failure = failure)
        }
    }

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

    @Test
    fun scanWithEmptyTargetsPublishesTerminalProgressOnceWithoutReading() =
        runTest {
            val snapshot = listOf(candidate("java"), candidate("gradle"), candidate("kotlin"))
            val completedJava = candidate("java").copy(remoteEvidence = RemoteEvidenceState.LiveComplete)
            val gradleFailure = LocalOnlyScanFailure("gradle", "previous error")
            val initial =
                LocalOnlyScanProgress(
                    candidates =
                        listOf(
                            LocalOnlyCandidateScanProgress(
                                "java",
                                LocalOnlyCandidateScanStatus.Completed,
                                finding = completedJava,
                            ),
                            LocalOnlyCandidateScanProgress(
                                "gradle",
                                LocalOnlyCandidateScanStatus.Failed,
                                failure = gradleFailure,
                            ),
                            LocalOnlyCandidateScanProgress("kotlin", LocalOnlyCandidateScanStatus.Active),
                        ),
                    running = true,
                )
            val publications = mutableListOf<LocalOnlyScanProgress>()
            var readCount = 0

            val result =
                LocalOnlyAudit(concurrencyLimit = 2).scan(
                    installedSnapshot = snapshot,
                    initialProgress = initial,
                    targetCandidates = emptySet(),
                    readCandidate = {
                        readCount++
                        error("readCandidate should not be called when targetCandidates is empty")
                    },
                    publish = publications::add,
                )

            assertEquals(0, readCount)
            assertEquals(1, publications.size)
            assertEquals(result, publications.single())
            assertFalse(result.running)
            assertEquals(listOf("java"), result.trustedFindings.map(Candidate::name))
            assertEquals(listOf(gradleFailure), result.failures)
            assertEquals(
                LocalOnlyCandidateScanStatus.Pending,
                result.candidates.first { it.candidate == "kotlin" }.status,
            )

            val emptyPublications = mutableListOf<LocalOnlyScanProgress>()
            val emptyResult =
                LocalOnlyAudit(concurrencyLimit = 1).scan(
                    installedSnapshot = emptyList(),
                    targetCandidates = emptySet(),
                    readCandidate = { error("readCandidate should not be called for empty snapshot") },
                    publish = emptyPublications::add,
                )
            assertEquals(1, emptyPublications.size)
            assertEquals(emptyResult, emptyPublications.single())
            assertFalse(emptyResult.running)
            assertTrue(emptyResult.candidates.isEmpty())
        }

    @Test
    fun scanFailureAndProgressEnforceNonBlankIdentityUniquenessAndActiveRunningInvariant() {
        val validFailure = LocalOnlyScanFailure("java", "network timeout")
        assertEquals("java", validFailure.candidate)
        assertEquals("network timeout", validFailure.message)

        assertFailsWith<IllegalArgumentException> { LocalOnlyScanFailure("", "timeout") }
        assertFailsWith<IllegalArgumentException> { LocalOnlyScanFailure("   ", "timeout") }
        assertFailsWith<IllegalArgumentException> { LocalOnlyScanFailure("java", "") }
        assertFailsWith<IllegalArgumentException> { LocalOnlyScanFailure("java", " \t\n ") }

        val activeJava = LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Active)
        val pendingJava = LocalOnlyCandidateScanProgress("java", LocalOnlyCandidateScanStatus.Pending)
        val pendingGradle = LocalOnlyCandidateScanProgress("gradle", LocalOnlyCandidateScanStatus.Pending)
        val failedGradle =
            LocalOnlyCandidateScanProgress(
                candidate = "gradle",
                status = LocalOnlyCandidateScanStatus.Failed,
                failure = LocalOnlyScanFailure("gradle", "boom"),
            )

        assertTrue(LocalOnlyScanProgress(emptyList(), running = false).candidates.isEmpty())
        assertTrue(LocalOnlyScanProgress(emptyList(), running = true).running)
        assertEquals(listOf("java"), LocalOnlyScanProgress(listOf(activeJava, pendingGradle), running = true).activeCandidates)
        assertFalse(LocalOnlyScanProgress(listOf(pendingJava, failedGradle), running = false).running)

        assertFailsWith<IllegalArgumentException> {
            LocalOnlyScanProgress(listOf(pendingJava, activeJava), running = true)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyScanProgress(listOf(pendingJava, pendingJava), running = false)
        }
        assertFailsWith<IllegalArgumentException> {
            LocalOnlyScanProgress(listOf(activeJava, pendingGradle), running = false)
        }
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
