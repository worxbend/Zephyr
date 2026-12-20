package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.containsControlCharacters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdkmanApiResponseParserTest {
    @Test
    fun versionComparatorIsTransitiveAcrossLongOverflowingNumericSegments() {
        val comparator = SdkmanApiResponseParser.versionComparator()
        val v10 = candidateVersion("10")
        val v2 = candidateVersion("2")
        val vHuge = candidateVersion("100000000000000000000")

        // Descending numeric order: 100000000000000000000 < 10 < 2 (largest comes first).
        assertTrue(comparator.compare(vHuge, v10) < 0, "Expected 100000000000000000000 to sort before 10")
        assertTrue(comparator.compare(v10, v2) < 0, "Expected 10 to sort before 2")
        assertTrue(comparator.compare(vHuge, v2) < 0, "Expected 100000000000000000000 to sort before 2 (transitivity)")

        // Antisymmetry checks.
        assertTrue(comparator.compare(v10, vHuge) > 0)
        assertTrue(comparator.compare(v2, v10) > 0)
        assertTrue(comparator.compare(v2, vHuge) > 0)

        val sorted = listOf(v2, vHuge, v10).sortedWith(comparator).map { it.version }
        assertEquals(listOf("100000000000000000000", "10", "2"), sorted)
    }

    @Test
    fun versionComparatorSortsAtLeast64VersionsWithTwentyPlusDigitSegmentsWithoutContractViolations() {
        val rawVersions =
            buildList {
                add("10")
                add("2")
                add("02")
                add("002")
                add("0")
                add("000")
                add("100000000000000000000")
                add("100000000000000000001")
                add("0000100000000000000000000")
                add("99999999999999999999999999")
                add("18446744073709551616.0.1-tem")
                add("18446744073709551615.9.9-tem")
                for (i in 1..25) {
                    add("${i}00000000000000000000.$i-tem")
                    add("21.0.$i+${i}00000000000000000000-tem")
                    add("21.0.$i-ea")
                }
            }
        assertTrue(rawVersions.size >= 64, "Expected at least 64 versions to exercise TimSort merge paths")

        val versions = rawVersions.map(::candidateVersion)
        val comparator = SdkmanApiResponseParser.versionComparator()

        // Verify sorting in multiple initial orders (original, reversed, interleaved) succeeds without TimSort failure.
        val sortedOriginal = versions.sortedWith(comparator)
        val sortedReversed = versions.reversed().sortedWith(comparator)
        val sortedInterleaved =
            (
                versions.filterIndexed {
                    i,
                    _,
                    ->
                    i % 2 == 0
                } + versions.filterIndexed { i, _ -> i % 2 == 1 }
            ).sortedWith(comparator)
        assertEquals(sortedOriginal, sortedReversed)
        assertEquals(sortedOriginal, sortedInterleaved)

        // Verify antisymmetry and transitivity on the full sorted sequence.
        for (i in sortedOriginal.indices) {
            assertEquals(0, comparator.compare(sortedOriginal[i], sortedOriginal[i]))
            for (j in i + 1 until sortedOriginal.size) {
                val a = sortedOriginal[i]
                val b = sortedOriginal[j]
                val forward = comparator.compare(a, b)
                val backward = comparator.compare(b, a)
                assertTrue(forward < 0, "Expected ${a.version} < ${b.version} in sorted order, got $forward")
                assertTrue(backward > 0, "Expected ${b.version} > ${a.version} (antisymmetry), got $backward")
            }
        }

        val report =
            SdkmanApiResponseParser.buildStructuredVersionReport(
                remoteVersions = rawVersions,
                localInstalledVersions = setOf("100000000000000000000"),
                defaultVersion = "100000000000000000000",
            )
        assertTrue(report.isTrusted)
        assertEquals(rawVersions.distinct().size, report.versions.size)
    }

    @Test
    fun rejectsCredentialBearingWebsiteUrlsInValidationAndCatalogParsing() {
        assertTrue(SdkmanApiResponseParser.isValidWebsiteUrl("https://kotlinlang.org/"))
        assertTrue(SdkmanApiResponseParser.isValidWebsiteUrl("http://adoptium.net/temurin"))

        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("https://alice:s3cr3t@example.com/"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("http://alice:s3cr3t@example.com/docs"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("https://alice@example.com/"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("https://@example.com/"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("ftp://example.com/"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("javascript:alert(1)"))
        assertFalse(SdkmanApiResponseParser.isValidWebsiteUrl("https://example.com/\nheader"))

        val catalogWithCredUrl =
            """
            ================================================================================
            Available Candidates
            ================================================================================
            --------------------------------------------------------------------------------
            Kotlin (2.5.0)                          https://alice:s3cr3t@kotlinlang.org/

            Concise multiplatform language.

                                                                    ${'$'} sdk install kotlin
            --------------------------------------------------------------------------------
            Gradle (9.0)                                               https://gradle.org/

            Build automation tool.

                                                                    ${'$'} sdk install gradle
            --------------------------------------------------------------------------------
            """.trimIndent()
        val parsed = SdkmanApiResponseParser.parseCatalog(catalogWithCredUrl, emptySet())
        val kotlinItem = parsed.firstOrNull { it.name == "kotlin" }
        val gradleItem = parsed.firstOrNull { it.name == "gradle" }
        assertNotNull(kotlinItem)
        assertNotNull(gradleItem)
        assertNull(kotlinItem.websiteUrl, "Credential-bearing website URL must be rejected")
        assertEquals("https://gradle.org/", gradleItem.websiteUrl)
    }

    @Test
    fun parsesJavaVersionsListDefaultMarkersAsInstalledEvenWithoutStatusColumn() {
        val tableWithoutStatus =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor         | Use | Version            | Identifier
            --------------------------------------------------------------------------------
             Corretto       |     | 26.0.2.0+11.1      | 26.0.2.0+11.1-amzn
             Temurin        | >>> | 25.0.5.1+2         | 25.0.5.1+2-tem
             Zulu           | current | 21.0.5         | 21.0.5-zulu
            ================================================================================
            """.trimIndent()

        val report = SdkmanApiResponseParser.parseJavaVersionsList(tableWithoutStatus)
        assertTrue(report.isTrusted, report.issues.toString())

        val corretto = report.versions.first { it.version == "26.0.2.0+11.1-amzn" }
        val temurin = report.versions.first { it.version == "25.0.5.1+2-tem" }
        val zulu = report.versions.first { it.version == "21.0.5-zulu" }

        assertFalse(corretto.isDefault)
        assertFalse(corretto.isInstalled)
        assertTrue(temurin.isDefault)
        assertTrue(temurin.isInstalled, "Default row marked with '>>>' must report isInstalled = true")
        assertTrue(zulu.isDefault)
        assertTrue(zulu.isInstalled, "Default row marked with 'current' must report isInstalled = true")
    }

    @Test
    fun catalogParserSanitizesControlCharactersPreservesShortDashLinesAndExtractsLastValidVersionToken() {
        val catalog =
            """
            ================================================================================
            Available Candidates
            ================================================================================
            --------------------------------------------------------------------------------
            Scala (JVM) (3.6.2)                                  https://www.scala-lang.org/

            Object-oriented meets functional programming.
            --- note: supports JVM\u0007 and native\u001b[31m targets\u0000\u007f\u0085.

                                                                    ${'$'} sdk install scala
            --------------------------------------------------------------------------------
            Tool (2.0.0) (beta preview)                                https://example.org/

            \u0000\u0007\u001b

                                                                    ${'$'} sdk install tool
            --------------------------------------------------------------------------------
            """.trimIndent()
                .replace("\\u0007", "\u0007")
                .replace("\\u001b", "\u001b")
                .replace("\\u0000", "\u0000")
                .replace("\\u007f", "\u007f")
                .replace("\\u0085", "\u0085")

        val items = SdkmanApiResponseParser.parseCatalog(catalog, emptySet())
        val scala = items.firstOrNull { it.name == "scala" }
        val tool = items.firstOrNull { it.name == "tool" }
        assertNotNull(scala)
        assertNotNull(tool)

        assertEquals("Scala", scala.displayName)
        assertEquals("3.6.2", scala.stableVersion)
        assertEquals("https://www.scala-lang.org/", scala.websiteUrl)
        val scalaDesc = scala.description
        assertNotNull(scalaDesc)
        assertFalse(scalaDesc.containsControlCharacters(), "Description must not contain control characters: $scalaDesc")
        assertTrue("--- note: supports JVM" in scalaDesc, "Short '---' line in description must not split candidate block")

        assertEquals("2.0.0", tool.stableVersion)
        assertNull(tool.description, "Control-character-only description must collapse to null")
    }

    private fun candidateVersion(version: String): CandidateVersion =
        CandidateVersion(
            version = version,
            isInstalled = false,
            isDefault = false,
            remoteAvailability = RemoteAvailability.Available,
        )
}
