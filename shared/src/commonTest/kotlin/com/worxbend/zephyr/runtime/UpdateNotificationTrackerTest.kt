package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.settings.UpdateNotificationPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class UpdateNotificationTrackerTest {
    private val outdatedCandidate =
        Candidate(
            name = "gradle",
            displayName = "Gradle",
            kind = CandidateKind.Sdk,
            installedVersions = listOf(CandidateVersion("8.10", true, true, true)),
            defaultVersion = "8.10",
            hasLocalOnlyVersions = false,
            localOnlyVersionCount = 0,
            localOnlyVersions = emptyList(),
        )

    private val currentCandidate =
        outdatedCandidate.copy(
            installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
            defaultVersion = "8.14",
        )

    private val catalog =
        listOf(
            CandidateCatalogItem(
                name = "gradle",
                displayName = "Gradle",
                stableVersion = "8.14",
                description = null,
                websiteUrl = "https://gradle.org",
                kind = CandidateKind.Sdk,
                isInstalled = true,
            ),
        )

    @Test
    fun deduplicatesIdenticalUpdatesAndReEmitsAfterPolicyOffOrChange() {
        val tracker = UpdateNotificationTracker()
        val evidence = UpdateEvidence(listOf(outdatedCandidate), catalog, loading = false)

        val first = tracker.observe(evidence, UpdateNotificationPolicy.UpdatesOnly)
        assertNotNull(first)
        assertEquals("1 toolchain update available", first.title)

        assertNull(tracker.observe(evidence, UpdateNotificationPolicy.UpdatesOnly))

        assertNull(tracker.observe(evidence, UpdateNotificationPolicy.Off))
        assertNotNull(tracker.observe(evidence, UpdateNotificationPolicy.UpdatesOnly))
        assertNotNull(tracker.observe(evidence, UpdateNotificationPolicy.AllChecks))
    }

    @Test
    fun loadingResetsAllChecksBaselineButPreservesUpdatesOnlyDeduplication() {
        val tracker = UpdateNotificationTracker()
        val outdated = UpdateEvidence(listOf(outdatedCandidate), catalog, loading = false)
        val loading = UpdateEvidence(listOf(outdatedCandidate), catalog, loading = true)

        assertNotNull(tracker.observe(outdated, UpdateNotificationPolicy.UpdatesOnly))
        assertNull(tracker.observe(loading, UpdateNotificationPolicy.UpdatesOnly))
        assertNull(tracker.observe(outdated, UpdateNotificationPolicy.UpdatesOnly))

        val current = UpdateEvidence(listOf(currentCandidate), catalog, loading = false)
        val firstCheck = tracker.observe(current, UpdateNotificationPolicy.AllChecks)
        assertNotNull(firstCheck)
        assertEquals("Zephyr update check", firstCheck.title)
        assertNull(tracker.observe(current, UpdateNotificationPolicy.AllChecks))

        assertNull(tracker.observe(current.copy(loading = true), UpdateNotificationPolicy.AllChecks))
        assertNotNull(tracker.observe(current, UpdateNotificationPolicy.AllChecks))
    }

    @Test
    fun nullEvidenceAndEmptyCatalogReturnNullWithoutResettingDeduplication() {
        val tracker = UpdateNotificationTracker()
        val evidence = UpdateEvidence(listOf(outdatedCandidate), catalog, loading = false)

        assertNotNull(tracker.observe(evidence, UpdateNotificationPolicy.UpdatesOnly))
        assertNull(tracker.observe(null, UpdateNotificationPolicy.UpdatesOnly))
        assertNull(tracker.observe(evidence.copy(catalog = emptyList()), UpdateNotificationPolicy.UpdatesOnly))
        assertNull(tracker.observe(evidence, UpdateNotificationPolicy.UpdatesOnly))
    }

    @Test
    fun cachedCatalogNeverNotifiesOrMutatesDeduplicationState() {
        val updatesTracker = UpdateNotificationTracker()
        val warmCachedStartup =
            UpdateEvidence(
                candidates = listOf(outdatedCandidate),
                catalog = catalog,
                loading = false,
                catalogIsCached = true,
                catalogRefreshGeneration = 0L,
            )

        assertNull(updatesTracker.observe(warmCachedStartup, UpdateNotificationPolicy.UpdatesOnly))

        val firstLive = warmCachedStartup.copy(catalogIsCached = false, catalogRefreshGeneration = 1L)
        val notified = updatesTracker.observe(firstLive, UpdateNotificationPolicy.UpdatesOnly)
        assertNotNull(notified)
        assertEquals("1 toolchain update available", notified.title)

        assertNull(updatesTracker.observe(firstLive.copy(catalogIsCached = true), UpdateNotificationPolicy.UpdatesOnly))
        assertNull(updatesTracker.observe(firstLive.copy(catalogIsCached = true, loading = true), UpdateNotificationPolicy.UpdatesOnly))
        assertNull(
            updatesTracker.observe(
                firstLive.copy(catalogIsCached = false, catalogRefreshGeneration = 2L),
                UpdateNotificationPolicy.UpdatesOnly,
            ),
        )

        val allChecksTracker = UpdateNotificationTracker()
        val cachedCurrent =
            UpdateEvidence(
                candidates = listOf(currentCandidate),
                catalog = catalog,
                loading = false,
                catalogIsCached = true,
                catalogRefreshGeneration = 0L,
            )
        assertNull(allChecksTracker.observe(cachedCurrent, UpdateNotificationPolicy.AllChecks))

        val liveCurrent = cachedCurrent.copy(catalogIsCached = false, catalogRefreshGeneration = 1L)
        val firstAllChecks = allChecksTracker.observe(liveCurrent, UpdateNotificationPolicy.AllChecks)
        assertNotNull(firstAllChecks)
        assertEquals("Zephyr update check", firstAllChecks.title)

        assertNull(allChecksTracker.observe(liveCurrent.copy(catalogIsCached = true), UpdateNotificationPolicy.AllChecks))
        assertNull(allChecksTracker.observe(liveCurrent.copy(catalogIsCached = true, loading = true), UpdateNotificationPolicy.AllChecks))
        assertNull(allChecksTracker.observe(liveCurrent, UpdateNotificationPolicy.AllChecks))
    }

    @Test
    fun allChecksNotifiesAcrossRefreshMetadataGenerationIncrementsWithoutLoadingPulse() {
        val tracker = UpdateNotificationTracker()
        val generationOne =
            UpdateEvidence(
                candidates = listOf(currentCandidate),
                catalog = catalog,
                loading = false,
                catalogIsCached = false,
                catalogRefreshGeneration = 1L,
            )

        val first = tracker.observe(generationOne, UpdateNotificationPolicy.AllChecks)
        assertNotNull(first)
        assertEquals("Zephyr update check", first.title)
        assertNull(tracker.observe(generationOne, UpdateNotificationPolicy.AllChecks))

        val second = tracker.observe(generationOne.copy(catalogRefreshGeneration = 2L), UpdateNotificationPolicy.AllChecks)
        assertNotNull(second)
        assertEquals("Zephyr update check", second.title)

        val third = tracker.observe(generationOne.copy(catalogRefreshGeneration = 3L), UpdateNotificationPolicy.AllChecks)
        assertNotNull(third)
        assertEquals("Zephyr update check", third.title)

        val updatesOnlyTracker = UpdateNotificationTracker()
        val outdatedGenOne =
            UpdateEvidence(
                candidates = listOf(outdatedCandidate),
                catalog = catalog,
                loading = false,
                catalogIsCached = false,
                catalogRefreshGeneration = 1L,
            )
        assertNotNull(updatesOnlyTracker.observe(outdatedGenOne, UpdateNotificationPolicy.UpdatesOnly))
        assertNull(updatesOnlyTracker.observe(outdatedGenOne.copy(catalogRefreshGeneration = 2L), UpdateNotificationPolicy.UpdatesOnly))
        assertNull(updatesOnlyTracker.observe(outdatedGenOne.copy(catalogRefreshGeneration = 3L), UpdateNotificationPolicy.UpdatesOnly))
    }
}
