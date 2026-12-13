package com.worxbend.zephyr.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalOnlyAuditTest {
    @Test
    fun boundsConcurrentReadsAndPublishesDeterministicPartialProgress() =
        runTest {
            val active = AtomicInteger()
            val maximumActive = AtomicInteger()
            val publications = mutableListOf<LocalOnlyScanProgress>()
            val snapshot = listOf("java", "gradle", "kotlin", "maven", "ant").map(::candidate)
            val started = snapshot.associate { it.name to CompletableDeferred<Unit>() }
            val release = snapshot.associate { it.name to CompletableDeferred<Unit>() }

            val scan =
                async {
                    LocalOnlyAudit(concurrencyLimit = 2).scan(
                        installedSnapshot = snapshot,
                        readCandidate = { name ->
                            val current = active.incrementAndGet()
                            maximumActive.accumulateAndGet(current, ::maxOf)
                            started.getValue(name).complete(Unit)
                            try {
                                release.getValue(name).await()
                            } finally {
                                active.decrementAndGet()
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
                assertEquals(2, active.get())
                assertEquals(2, maximumActive.get())

                release.getValue("java").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("kotlin").isCompleted)
                assertFalse(started.getValue("maven").isCompleted)
                assertEquals(2, active.get())
                assertEquals(2, maximumActive.get())
                assertTrue(publications.any { it.running && it.completed == 1 && it.activeCandidates.size == 2 })

                release.getValue("gradle").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("maven").isCompleted)
                assertFalse(started.getValue("ant").isCompleted)
                assertEquals(2, active.get())

                release.getValue("kotlin").complete(Unit)
                runCurrent()
                assertTrue(started.getValue("ant").isCompleted)
                assertEquals(2, active.get())

                release.getValue("maven").complete(Unit)
                release.getValue("ant").complete(Unit)
                runCurrent()

                val complete = scan.await()
                assertEquals(2, maximumActive.get())
                assertEquals(0, active.get())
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
    fun candidateProgressEnforcesStatusPayloadInvariantsAndSupportsFailedWithoutDetail() {
        val failedWithoutDetail =
            LocalOnlyCandidateScanProgress(
                candidate = "gradle",
                status = LocalOnlyCandidateScanStatus.Failed,
                failure = null,
            )
        assertTrue(LocalOnlyScanProgress(listOf(failedWithoutDetail), running = false).failures.isEmpty())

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
