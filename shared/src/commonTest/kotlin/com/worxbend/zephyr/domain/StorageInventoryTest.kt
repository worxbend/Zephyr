package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorageInventoryTest {
    @Test
    fun reportsKnownAndUnknownTotalsWithoutInventingBytes() {
        val inventory =
            StorageInventory(
                versions =
                    listOf(
                        entry("java", "21-tem", StorageMeasurement.Exact(4_096)),
                        entry("java", "17-tem", StorageMeasurement.Unknown(StorageUnknownReason.SymbolicLink)),
                        entry("gradle", "9.0", StorageMeasurement.Exact(1_024)),
                    ),
                scannedAtEpochMillis = 42,
            )

        assertEquals(5_120, inventory.total.knownBytes)
        assertEquals(1, inventory.total.unknownEntries)
        assertNull(inventory.total.exactBytes)
        assertEquals(listOf("java", "gradle"), inventory.candidates.map { it.candidate })
        assertEquals(
            4_096,
            inventory.candidates
                .first()
                .total.knownBytes,
        )
    }

    @Test
    fun exposesOnlyExplicitSafeCleanupOpportunities() {
        val protected =
            entry(
                candidate = "java",
                version = "11-tem",
                measurement = StorageMeasurement.Exact(1),
                isProtected = true,
                availability = RemoteAvailability.LocalOnly,
            )
        val default =
            entry(
                candidate = "java",
                version = "21-tem",
                measurement = StorageMeasurement.Exact(1),
                isDefault = true,
            )
        val localOnly =
            entry(
                candidate = "java",
                version = "17-tem",
                measurement = StorageMeasurement.Exact(1),
                availability = RemoteAvailability.LocalOnly,
            )
        val optional =
            entry(
                candidate = "gradle",
                version = "8.0",
                measurement = StorageMeasurement.Exact(1),
            )

        assertEquals(StorageCleanupDisposition.BlockedProtected, protected.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.BlockedDefault, default.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.VerifiedLocalOnly, localOnly.cleanupDisposition)
        assertEquals(StorageCleanupDisposition.OptionalNonDefault, optional.cleanupDisposition)
        assertFalse(protected.cleanupDisposition.eligible)
        assertFalse(default.cleanupDisposition.eligible)
        assertTrue(localOnly.cleanupDisposition.eligible)
        assertTrue(optional.cleanupDisposition.eligible)

        val defaultAndProtected =
            entry(
                candidate = "java",
                version = "21-tem",
                measurement = StorageMeasurement.Exact(1),
                isDefault = true,
                isProtected = true,
            )
        assertEquals(StorageCleanupDisposition.BlockedDefault, defaultAndProtected.cleanupDisposition)
    }

    @Test
    fun rejectsNegativeStorageTotals() {
        assertFailsWith<IllegalArgumentException> { StorageTotal(knownBytes = -1, unknownEntries = 0) }
        assertFailsWith<IllegalArgumentException> { StorageTotal(knownBytes = 0, unknownEntries = -1) }
    }

    @Test
    fun rejectsNegativeInventoryTimestampOrAvailableBytesAndPreservesDataClassSemantics() {
        assertFailsWith<IllegalArgumentException> {
            StorageInventory(versions = emptyList(), scannedAtEpochMillis = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            StorageInventory(versions = emptyList(), scannedAtEpochMillis = 0, availableBytes = -1)
        }

        val first =
            StorageInventory(
                versions = listOf(entry("java", "21-tem", StorageMeasurement.Exact(2_048))),
                scannedAtEpochMillis = 100,
                availableBytes = 8_192,
            )
        val second = first.copy()
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals(first.total, second.total)
        assertEquals(first.candidates, second.candidates)
    }

    @Test
    fun storageTotalMarksLongOverflowAsNonExactWhilePreservingZeroAtMaxBoundary() {
        val exactBoundary =
            listOf(
                entry("java", "21-tem", StorageMeasurement.Exact(Long.MAX_VALUE)),
                entry("gradle", "8.14", StorageMeasurement.Exact(0)),
            ).storageTotal()
        assertEquals(Long.MAX_VALUE, exactBoundary.knownBytes)
        assertEquals(0, exactBoundary.unknownEntries)
        assertTrue(exactBoundary.isExact)
        assertEquals(Long.MAX_VALUE, exactBoundary.exactBytes)

        val overflowed =
            listOf(
                entry("java", "21-tem", StorageMeasurement.Exact(Long.MAX_VALUE)),
                entry("gradle", "8.14", StorageMeasurement.Exact(1)),
                entry("kotlin", "2.2", StorageMeasurement.Unknown(StorageUnknownReason.Unreadable)),
            ).storageTotal()
        assertEquals(Long.MAX_VALUE, overflowed.knownBytes)
        assertEquals(2, overflowed.unknownEntries)
        assertFalse(overflowed.isExact)
        assertNull(overflowed.exactBytes)
    }

    @Test
    fun rejectsInvalidCandidateAndVersionIdentifiersInVersionStorage() {
        for (badCandidate in listOf("", " ", "../java", "java/21", "Java", "java;rm")) {
            assertFailsWith<IllegalArgumentException>("candidate=$badCandidate") {
                entry(badCandidate, "21-tem", StorageMeasurement.Exact(1_024))
            }
        }
        for (badVersion in listOf("", " ", "current", "../21", "21;rm", "21\n0")) {
            assertFailsWith<IllegalArgumentException>("version=$badVersion") {
                entry("java", badVersion, StorageMeasurement.Exact(1_024))
            }
        }
    }

    @Test
    fun breaksDisplayNameTiesDeterministicallyByCandidateKey() {
        val alpha =
            VersionStorage(
                candidate = "alpha-tool",
                candidateDisplayName = "Tool",
                version = "2.0",
                measurement = StorageMeasurement.Exact(4_096),
                isDefault = false,
                isProtected = false,
                remoteAvailability = RemoteAvailability.Available,
            )
        val beta =
            VersionStorage(
                candidate = "beta-tool",
                candidateDisplayName = "tool",
                version = "1.0",
                measurement = StorageMeasurement.Exact(4_096),
                isDefault = false,
                isProtected = false,
                remoteAvailability = RemoteAvailability.Available,
            )

        val forwardInventory = StorageInventory(listOf(alpha, beta), scannedAtEpochMillis = 100)
        val reversedInventory = StorageInventory(listOf(beta, alpha), scannedAtEpochMillis = 100)
        assertEquals(listOf("alpha-tool", "beta-tool"), forwardInventory.candidates.map(CandidateStorage::candidate))
        assertEquals(forwardInventory.candidates, reversedInventory.candidates)

        val forwardSorted = listOf(alpha, beta).sortedWith(storageSizeComparator)
        val reversedSorted = listOf(beta, alpha).sortedWith(storageSizeComparator)
        assertEquals(listOf("alpha-tool", "beta-tool"), forwardSorted.map(VersionStorage::candidate))
        assertEquals(forwardSorted, reversedSorted)
    }

    @Test
    fun rejectsDuplicateCandidateVersionRowsInStorageInventory() {
        val duplicate =
            listOf(
                entry("java", "21-tem", StorageMeasurement.Exact(1_024)),
                entry("java", "21-tem", StorageMeasurement.Exact(2_048)),
            )
        assertFailsWith<IllegalArgumentException> {
            StorageInventory(versions = duplicate, scannedAtEpochMillis = 100)
        }

        val sameVersionDifferentCandidates =
            StorageInventory(
                versions =
                    listOf(
                        entry("gradle", "2.0", StorageMeasurement.Exact(1_024)),
                        entry("maven", "2.0", StorageMeasurement.Exact(2_048)),
                    ),
                scannedAtEpochMillis = 100,
            )
        assertEquals(2, sameVersionDifferentCandidates.versions.size)
        assertEquals(2, sameVersionDifferentCandidates.candidates.size)
    }

    @Test
    fun enforcesCandidateStorageIdentityMembershipAndVersionUniqueness() {
        val java21 = entry("java", "21-tem", StorageMeasurement.Exact(1_024))
        val java17 = entry("java", "17-tem", StorageMeasurement.Exact(2_048))
        val gradle9 = entry("gradle", "9.0", StorageMeasurement.Exact(512))

        val valid = CandidateStorage("java", "Java", listOf(java21, java17))
        assertEquals(3_072, valid.total.knownBytes)
        assertEquals(0, CandidateStorage("java", "Java", emptyList()).total.knownBytes)

        for (badCandidate in listOf("", " ", "../java", "java/21", "Java", "java;rm")) {
            assertFailsWith<IllegalArgumentException>("candidate=$badCandidate") {
                CandidateStorage(badCandidate, "Bad", emptyList())
            }
        }
        assertFailsWith<IllegalArgumentException> {
            CandidateStorage("java", "Java", listOf(java21, gradle9))
        }
        assertFailsWith<IllegalArgumentException> {
            CandidateStorage(
                "java",
                "Java",
                listOf(
                    java21,
                    entry("java", "21-tem", StorageMeasurement.Exact(4_096)),
                ),
            )
        }
    }

    private fun entry(
        candidate: String,
        version: String,
        measurement: StorageMeasurement,
        isDefault: Boolean = false,
        isProtected: Boolean = false,
        availability: RemoteAvailability = RemoteAvailability.Available,
    ) = VersionStorage(
        candidate = candidate,
        candidateDisplayName = candidate.replaceFirstChar(Char::titlecase),
        version = version,
        measurement = measurement,
        isDefault = isDefault,
        isProtected = isProtected,
        remoteAvailability = availability,
    )
}
