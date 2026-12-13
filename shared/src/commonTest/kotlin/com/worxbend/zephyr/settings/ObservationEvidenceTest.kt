package com.worxbend.zephyr.settings

import com.worxbend.zephyr.domain.ProtectedVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ObservationEvidenceTest {
    @Test
    fun emptyUnauditedInventoryPreservesFirstSeenHistory() {
        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1_000L)),
            )

        assertEquals(settings, settings.reconcileLocalOnlyObservations(emptySet(), 2_000L))
    }

    @Test
    fun verifiedResolutionClearsOnlyTheAuditedCandidate() {
        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations =
                    listOf(
                        LocalOnlyObservation("gradle", "7.6", 1_000L),
                        LocalOnlyObservation("java", "17-tem", 1_000L),
                    ),
            )
        val next = settings.reconcileLocalOnlyObservations(emptySet(), 2_000L, setOf("java"))
        assertEquals(listOf(LocalOnlyObservation("gradle", "7.6", 1_000L)), next.localOnlyObservations)
    }

    @Test
    fun observationOfAnotherCandidateDoesNotEraseUnknownCandidateHistory() {
        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations = listOf(LocalOnlyObservation("gradle", "7.6", 1_000L)),
            )

        val next = settings.reconcileLocalOnlyObservations(setOf(ProtectedVersion("java", "17-tem")), 2_000L)
        assertEquals(
            listOf(LocalOnlyObservation("gradle", "7.6", 1_000L), LocalOnlyObservation("java", "17-tem", 2_000L)),
            next.localOnlyObservations,
        )
    }

    @Test
    fun reviewDueLocalOnlyFiltersInvalidObservationTargetsWithoutThrowing() {
        val graceMillis = CleanupGracePeriod.SevenDays.graceMillis!!
        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations =
                    listOf(
                        LocalOnlyObservation("gradle", "7.6", 1_000L),
                        LocalOnlyObservation("../java", "17-tem", 1_000L),
                        LocalOnlyObservation("java", "17;bad", 1_000L),
                    ),
            )

        assertEquals(
            setOf(ProtectedVersion("gradle", "7.6")),
            settings.reviewDueLocalOnly(1_000L + graceMillis),
        )
    }

    @Test
    fun observationInitAndReviewDueRejectNegativeTimestampsAndPreventUnderflow() {
        assertFailsWith<IllegalArgumentException> { LocalOnlyObservation(" ", "7.6", 1L) }
        assertFailsWith<IllegalArgumentException> { LocalOnlyObservation("gradle", " ", 1L) }
        assertFailsWith<IllegalArgumentException> { LocalOnlyObservation("gradle", "7.6", -1L) }

        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations =
                    listOf(
                        LocalOnlyObservation("gradle", "7.6", Long.MAX_VALUE),
                        LocalOnlyObservation("java", "17-tem", 5_000L),
                    ),
            )
        assertFailsWith<IllegalArgumentException> { settings.reviewDueLocalOnly(-1L) }
        assertFailsWith<IllegalArgumentException> { AppSettings().reviewDueLocalOnly(-1L) }
        assertEquals(emptySet(), settings.reviewDueLocalOnly(0L))
        assertEquals(emptySet(), settings.reviewDueLocalOnly(1_000L))
    }

    @Test
    fun reconcileDeduplicatesPreservedAndObservedEntriesKeepingEarliestFirstSeen() {
        val settings =
            AppSettings(
                cleanupGracePeriod = CleanupGracePeriod.SevenDays,
                localOnlyObservations =
                    listOf(
                        LocalOnlyObservation("gradle", "7.6", 5_000L),
                        LocalOnlyObservation("gradle", "7.6", 1_000L),
                        LocalOnlyObservation("java", "17-tem", 4_000L),
                        LocalOnlyObservation("java", "17-tem", 2_000L),
                    ),
            )

        val next =
            settings.reconcileLocalOnlyObservations(
                current = setOf(ProtectedVersion("java", "17-tem")),
                nowEpochMillis = 9_000L,
                verifiedCandidates = setOf("java"),
            )

        assertEquals(
            listOf(
                LocalOnlyObservation("gradle", "7.6", 1_000L),
                LocalOnlyObservation("java", "17-tem", 2_000L),
            ),
            next.localOnlyObservations,
        )
    }
}
