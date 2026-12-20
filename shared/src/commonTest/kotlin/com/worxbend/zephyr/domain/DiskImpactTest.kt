package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DiskImpactTest {
    @Test
    fun formatsBinaryDiskSizesForDesktopPresentation() {
        assertEquals("0 B", formatByteSize(0))
        assertEquals("1.0 KiB", formatByteSize(1_024))
        assertEquals("1.5 MiB", formatByteSize(1_572_864))
        assertEquals("2.0 GiB", formatByteSize(2_147_483_648))
    }

    @Test
    fun formatByteSizeRejectsNegativeValues() {
        assertFailsWith<IllegalArgumentException> { formatByteSize(-1) }
        assertFailsWith<IllegalArgumentException> { formatByteSize(Long.MIN_VALUE) }
    }

    @Test
    fun rejectsNegativeDiskMeasurements() {
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.Reclaimable,
                bytes = -1,
                confidence = EstimateConfidence.Exact,
                explanation = "invalid",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.None,
                bytes = 0,
                availableBytes = -1,
                confidence = EstimateConfidence.Exact,
                explanation = "invalid",
            )
        }
    }

    @Test
    fun enforcesKindBytesAndConfidenceConsistency() {
        assertEquals(
            DiskImpactKind.None,
            DiskImpactEstimate(
                kind = DiskImpactKind.None,
                bytes = null,
                confidence = EstimateConfidence.Exact,
                explanation = "none",
            ).kind,
        )
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.Unknown,
                bytes = 128,
                confidence = EstimateConfidence.Unknown,
                explanation = "unknown with bytes",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.Unknown,
                bytes = null,
                confidence = EstimateConfidence.Exact,
                explanation = "unknown with exact confidence",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.None,
                bytes = 64,
                confidence = EstimateConfidence.Exact,
                explanation = "none with bytes",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.None,
                bytes = 0,
                confidence = EstimateConfidence.Unknown,
                explanation = "none with unknown confidence",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.Required,
                bytes = null,
                confidence = EstimateConfidence.Estimated,
                explanation = "required without bytes",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            DiskImpactEstimate(
                kind = DiskImpactKind.Reclaimable,
                bytes = 1_024,
                confidence = EstimateConfidence.Unknown,
                explanation = "reclaimable with unknown confidence",
            )
        }
    }
}
