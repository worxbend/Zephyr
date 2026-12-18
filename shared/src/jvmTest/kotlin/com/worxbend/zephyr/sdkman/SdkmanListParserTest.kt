package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdkmanListParserTest {
    @Test
    fun ignoresCatalogAndVersionIdentifiersOutsideTheCommandBoundary() {
        val invalidCandidateCatalog =
            """
            Bad Candidate (1.0)                                      https://example.invalid/
            ${'$'} sdk install BAD_CANDIDATE
            --------------------------------------------------------------------------------
            Valid Candidate (1.0)                                    https://example.invalid/
            ${'$'} sdk install valid-candidate
            """.trimIndent()
        val oversizedVersion = "1" + "a".repeat(256)

        assertEquals(listOf("valid-candidate"), SdkmanListParser.parseCatalog(invalidCandidateCatalog, emptySet()).map { it.name })
        assertEquals(listOf("21.0.5-tem"), SdkmanListParser.parseVersions("$oversizedVersion 21.0.5-tem").map { it.version })
    }

    @Test
    fun parsesCatalogBlocksFromSdkmanListOutput() {
        val output =
            """
            ================================================================================
            Available Candidates
            ================================================================================
            q-quit                                  /-search down
            --------------------------------------------------------------------------------
            Ant (1.10.17)                                            https://ant.apache.org/

            Apache Ant is a Java library and command-line tool.

                                                                   ${'$'} sdk install ant
            --------------------------------------------------------------------------------
            Java (25.0.1-tem)                                            https://sdkman.io/jdks

            Java Development Kits from multiple providers.

                                                                  ${'$'} sdk install java
            """.trimIndent()

        val catalog = SdkmanListParser.parseCatalog(output, installedNames = setOf("java"))

        assertEquals(2, catalog.size)
        assertEquals("ant", catalog[1].name)
        assertEquals("Ant", catalog[1].displayName)
        assertEquals("1.10.17", catalog[1].stableVersion)
        assertEquals(CandidateKind.Jdk, catalog[0].kind)
        assertEquals("JDK", catalog[0].displayName)
        assertTrue(catalog[0].isInstalled)
    }

    @Test
    fun parsesMultiColumnVersionRowsWithoutMarkingRemoteVersionsLocalOnly() {
        val output =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             > * 3.8.3               3.3.1               2.13.6              2.12.4
                 3.8.2               3.3.0               2.13.5              2.12.3

            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()

        val versions = SdkmanListParser.parseVersions(output)
        val latest = versions.first { it.version == "3.8.3" }
        val remote = versions.first { it.version == "3.3.1" }

        assertEquals(8, versions.size)
        assertTrue(latest.isInstalled)
        assertTrue(latest.isDefault)
        assertTrue(latest.isRemoteAvailable)
        assertFalse(remote.isInstalled)
        assertTrue(remote.isRemoteAvailable)
    }

    @Test
    fun skipsJavaListHeadingsAndInstructions() {
        val output =
            """
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             Oracle        |     | 24.0.2       | oracle  |            | 24.0.2-oracle
            ================================================================================
            Omit Identifier to install default version 25.0.3-tem:
                ${'$'} sdk install java
            Use TAB completion to discover available versions
                ${'$'} sdk install java [TAB]
            Or install a specific version by Identifier:
                ${'$'} sdk install java 25.0.3-tem
            Hit Q to exit this list view
            ================================================================================
            """.trimIndent()

        val versions = SdkmanListParser.parseVersions(output)

        assertEquals(listOf("25.0.3-tem", "24.0.2-oracle"), versions.map { it.version })
    }

    @Test
    fun marksPartialTablesAsDegradedEvenWhenSomeRowsParse() {
        val output =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             Unknown row   | data that changed upstream 2027
            ================================================================================
            """.trimIndent()

        val report = SdkmanListParser.parseVersionsReport(output)

        assertEquals(listOf("25.0.3-tem"), report.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, report.confidence)
        assertEquals(1, report.rejectedRows.size)
        assertTrue(report.issues.any { "not recognized" in it })
    }

    @Test
    fun requiresCompleteNonTruncatedEvidenceForTrustedReports() {
        val complete =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
            ================================================================================
            """.trimIndent()

        assertEquals(VersionParseConfidence.Trusted, SdkmanListParser.parseVersionsReport(complete).confidence)
        assertEquals(
            VersionParseConfidence.Degraded,
            SdkmanListParser.parseVersionsReport(complete, outputTruncated = true).confidence,
        )
    }

    @Test
    fun looseRowResetsMarkersOnInvalidTokensAndDegradesConfidence() {
        val markerBleedOutput =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             > * invalid-token       3.3.1               2.13.6
             + invalid-local         2.12.4
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()

        val bleedReport = SdkmanListParser.parseVersionsReport(markerBleedOutput)
        val scala331 = bleedReport.versions.first { it.version == "3.3.1" }
        val scala2124 = bleedReport.versions.first { it.version == "2.12.4" }

        assertEquals(VersionParseConfidence.Degraded, bleedReport.confidence)
        assertEquals(2, bleedReport.rejectedRows.size)
        assertFalse(scala331.isInstalled, "Marker before invalid token must not bleed to next version")
        assertFalse(scala331.isDefault, "Default marker before invalid token must not bleed to next version")
        assertFalse(scala2124.isInstalled, "Local marker before invalid token must not bleed to next version")
        assertEquals(RemoteAvailability.Available, scala2124.remoteAvailability)

        val unrecognizedDigitOutput =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             3.8.3               v3.3.1              2.13.6
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()
        val digitReport = SdkmanListParser.parseVersionsReport(unrecognizedDigitOutput)
        assertEquals(VersionParseConfidence.Degraded, digitReport.confidence)
        assertEquals(1, digitReport.rejectedRows.size)
        assertEquals(listOf("3.8.3", "2.13.6"), digitReport.versions.map { it.version })

        val trailingMarkerOutput =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             3.8.3               3.3.1               *
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()
        val trailingReport = SdkmanListParser.parseVersionsReport(trailingMarkerOutput)
        assertEquals(VersionParseConfidence.Degraded, trailingReport.confidence)
        assertEquals(1, trailingReport.rejectedRows.size)
        assertEquals(listOf("3.8.3", "3.3.1"), trailingReport.versions.map { it.version })
    }

    @Test
    fun pipeRowValidatesIdentifierPositionallyWithoutFallingBackToVersionColumn() {
        val malformedIdentifierOutput =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             Temurin       |     | 21.0.5       | tem     |            | invalid identifier!
             Temurin       |     | 17.0.9       | tem     |            |
            ================================================================================
            """.trimIndent()

        val report = SdkmanListParser.parseVersionsReport(malformedIdentifierOutput)

        assertEquals(listOf("25.0.3-tem"), report.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, report.confidence)
        assertEquals(2, report.rejectedRows.size)

        val reorderedHeaderOutput =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Identifier   | Version      | Status
            --------------------------------------------------------------------------------
             Temurin       | 21.0.5-tem   | 21.0.5       | installed
            ================================================================================
            """.trimIndent()

        val reorderedReport = SdkmanListParser.parseVersionsReport(reorderedHeaderOutput)
        assertEquals(VersionParseConfidence.Trusted, reorderedReport.confidence)
        assertEquals(listOf("21.0.5-tem"), reorderedReport.versions.map { it.version })
        assertTrue(reorderedReport.versions.single().isInstalled)
    }

    @Test
    fun pipeRowDoesNotForgeStatusFlagsFromIdentifierText() {
        val output =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 21.0.5       | tem     |            | 21.0.5-local
             Temurin       |     | 21.0.4       | tem     |            | 21.0.4-current
             Temurin       | >>> | 21.0.3       | tem     | installed  | 21.0.3-tem
             Temurin       |     | 17.0.1       | tem     | local only | 17.0.1-tem
            ================================================================================
            """.trimIndent()

        val report = SdkmanListParser.parseVersionsReport(output)
        val localNamed = report.versions.first { it.version == "21.0.5-local" }
        val currentNamed = report.versions.first { it.version == "21.0.4-current" }
        val installedDefault = report.versions.first { it.version == "21.0.3-tem" }
        val localOnly = report.versions.first { it.version == "17.0.1-tem" }

        assertEquals(VersionParseConfidence.Trusted, report.confidence)
        assertFalse(localNamed.isInstalled, "Identifier containing 'local' must not forge installed flag")
        assertFalse(localNamed.isDefault)
        assertEquals(RemoteAvailability.Available, localNamed.remoteAvailability)
        assertFalse(currentNamed.isInstalled)
        assertFalse(currentNamed.isDefault, "Identifier containing 'current' must not forge default flag")
        assertTrue(installedDefault.isInstalled)
        assertTrue(installedDefault.isDefault)
        assertTrue(localOnly.isInstalled)
        assertEquals(RemoteAvailability.LocalOnly, localOnly.remoteAvailability)
    }

    @Test
    fun requiresStructuralBoundaryAfterLastParsedVersionRowForTrustedConfidence() {
        val midTableTruncatedPipe =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             Temurin       |     | 21.0.5       | tem     | installed  | 21.0.5-tem
            """.trimIndent()

        val pipeReport = SdkmanListParser.parseVersionsReport(midTableTruncatedPipe)
        assertEquals(VersionParseConfidence.Degraded, pipeReport.confidence)
        assertTrue(pipeReport.issues.any { "boundary was incomplete" in it })

        val midTableTruncatedLoose =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             + - local version
             * - installed
             > - currently in use
             3.8.3               3.3.1
            """.trimIndent()

        val looseReport = SdkmanListParser.parseVersionsReport(midTableTruncatedLoose)
        assertEquals(VersionParseConfidence.Degraded, looseReport.confidence)
        assertTrue(looseReport.issues.any { "boundary was incomplete" in it })
    }

    @Test
    fun rejectsPipeRowColumnCountMismatchAndPreventsNonStatusColumnForgery() {
        val forgedColumns =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version          | Dist        | Status        | Identifier
            --------------------------------------------------------------------------------
             local only    |     | 21.0.5-installed | >>> current |               | 21.0.5-tem
             Temurin       |     | 21.0.4           | tem         | uninstalled   | 21.0.4-tem
             Temurin       |     | 21.0.3           | tem         | not installed | 21.0.3-tem
             Temurin       | >>> | 17.0.1           | tem         | local only    | 17.0.1-tem
            ================================================================================
            """.trimIndent()

        val forgedReport = SdkmanListParser.parseVersionsReport(forgedColumns)
        assertEquals(VersionParseConfidence.Trusted, forgedReport.confidence)

        val forged = forgedReport.versions.first { it.version == "21.0.5-tem" }
        assertFalse(forged.isInstalled, "Vendor/Version/Dist must not forge installed status")
        assertFalse(forged.isDefault, "Vendor/Version/Dist must not forge default status")
        assertEquals(RemoteAvailability.Available, forged.remoteAvailability)

        val uninstalled = forgedReport.versions.first { it.version == "21.0.4-tem" }
        assertFalse(uninstalled.isInstalled, "'uninstalled' must not match installed")
        assertEquals(RemoteAvailability.Available, uninstalled.remoteAvailability)

        val notInstalled = forgedReport.versions.first { it.version == "21.0.3-tem" }
        assertFalse(notInstalled.isInstalled, "'not installed' must not match installed")
        assertEquals(RemoteAvailability.Available, notInstalled.remoteAvailability)

        val genuineLocalOnly = forgedReport.versions.first { it.version == "17.0.1-tem" }
        assertTrue(genuineLocalOnly.isInstalled)
        assertTrue(genuineLocalOnly.isDefault)
        assertEquals(RemoteAvailability.LocalOnly, genuineLocalOnly.remoteAvailability)

        val shiftedColumns =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             Bad | Vendor  | >>> | 21.0.5       | tem     | installed  | 21.0.5-tem
             Short         |     | 17.0.9-tem
            ================================================================================
            """.trimIndent()

        val shiftedReport = SdkmanListParser.parseVersionsReport(shiftedColumns)
        assertEquals(VersionParseConfidence.Degraded, shiftedReport.confidence)
        assertEquals(listOf("25.0.3-tem"), shiftedReport.versions.map { it.version })
        assertEquals(2, shiftedReport.rejectedRows.size)
    }

    @Test
    fun parsesAdversarialCatalogHeadersAndVersionTokensInLinearTime() {
        val adversarialHeader = "a  ".repeat(20_000) + "not-a-url"
        val catalogOutput =
            """
            --------------------------------------------------------------------------------
            $adversarialHeader
            Description text   with   extra    spaces.
            ${'$'} sdk install ant
            """.trimIndent()
        val adversarialVersion = "a" + "-".repeat(20_000) + "!"
        val versionsOutput =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | $adversarialVersion
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
            ================================================================================
            """.trimIndent()

        val startedNanos = System.nanoTime()
        val catalog = SdkmanListParser.parseCatalog(catalogOutput, emptySet())
        val versionReport = SdkmanListParser.parseVersionsReport(versionsOutput)
        val looseReport = SdkmanListParser.parseVersionsReport("$adversarialVersion 3.3.1")
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L

        assertEquals(listOf("ant"), catalog.map { it.name })
        assertEquals("Description text with extra spaces.", catalog.single().description)
        assertEquals(listOf("25.0.3-tem"), versionReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, versionReport.confidence)
        assertEquals(listOf("3.3.1"), looseReport.versions.map { it.version })
        assertTrue(elapsedMillis < 10_000L, "Linear-time parsing took unexpectedly long: $elapsedMillis ms")
    }

    @Test
    fun ignoresSdkInstallMentionsInsideCatalogDescriptions() {
        val output =
            """
            --------------------------------------------------------------------------------
            Ant (1.10.17)                                            https://ant.apache.org/

            Apache Ant can be installed via sdk install fake-ant or after sdk install java.
            Documentation also references ${'$'} sdk install inline-fake in prose.
            ${'$'} sdk install java 25.0.3-tem

                                                                   ${'$'} sdk install ant
            """.trimIndent()

        val catalog = SdkmanListParser.parseCatalog(output, emptySet())

        assertEquals(listOf("ant"), catalog.map { it.name })
        assertEquals("Ant", catalog.single().displayName)
        assertEquals("1.10.17", catalog.single().stableVersion)
        assertEquals(
            "Apache Ant can be installed via sdk install fake-ant or after sdk install java. " +
                "Documentation also references ${'$'} sdk install inline-fake in prose.",
            catalog.single().description?.trim(),
        )
    }

    @Test
    fun parsesLargeSeparatorLessCatalogInLinearTimeWithoutBlockBleed() {
        val count = 2_500
        val output =
            buildString {
                appendLine("Bad Candidate (0.1)                                      https://example.invalid/bad")
                appendLine("Stale description for invalid candidate.")
                appendLine("                                                      \$ sdk install BAD_CANDIDATE")
                repeat(count) { index ->
                    appendLine("Tool$index (1.0.$index)                                  https://example.invalid/tool$index")
                    appendLine("Description for tool $index without separators.")
                    appendLine("                                                      \$ sdk install tool-$index")
                }
            }

        val startedNanos = System.nanoTime()
        val catalog = SdkmanListParser.parseCatalog(output, emptySet())
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L

        assertEquals(count, catalog.size)
        val first = catalog.first { it.name == "tool-0" }
        val last = catalog.first { it.name == "tool-${count - 1}" }
        assertEquals("Tool0", first.displayName)
        assertEquals("1.0.0", first.stableVersion)
        assertEquals("Description for tool 0 without separators.", first.description)
        assertEquals("https://example.invalid/tool0", first.websiteUrl)
        assertEquals("Tool${count - 1}", last.displayName)
        assertEquals("1.0.${count - 1}", last.stableVersion)
        assertEquals("Description for tool ${count - 1} without separators.", last.description)
        assertTrue(elapsedMillis < 10_000L, "Separator-less catalog parsing took unexpectedly long: $elapsedMillis ms")
    }

    @Test
    fun ordersFiveDigitAndLargeNumericVersionsWithoutInversionOrOverflow() {
        val candidates =
            listOf(
                "9999",
                "00009999",
                "10000",
                "20250101",
                "2147483647",
                "2147483648",
                "20250101123455",
                "20250101123456",
                "1.9999",
                "1.10000",
                "1.20250101",
                "21.0.5-tem",
                "21.0.5-amzn",
                "21.0",
            ).map { version ->
                CandidateVersion(
                    version = version,
                    isInstalled = false,
                    isDefault = false,
                    remoteAvailability = RemoteAvailability.Available,
                )
            }

        val sorted = candidates.sortedWith(versionComparator()).map { it.version }

        assertEquals(
            listOf(
                "20250101123456",
                "20250101123455",
                "2147483648",
                "2147483647",
                "20250101",
                "10000",
                "00009999",
                "9999",
                "21.0.5-amzn",
                "21.0.5-tem",
                "21.0",
                "1.20250101",
                "1.10000",
                "1.9999",
            ),
            sorted,
        )

        val prioritized =
            listOf(
                CandidateVersion(
                    version = "20250101",
                    isInstalled = false,
                    isDefault = false,
                    remoteAvailability = RemoteAvailability.Available,
                ),
                CandidateVersion(
                    version = "9999",
                    isInstalled = true,
                    isDefault = false,
                    remoteAvailability = RemoteAvailability.Available,
                ),
                CandidateVersion(
                    version = "1.0",
                    isInstalled = true,
                    isDefault = true,
                    remoteAvailability = RemoteAvailability.Available,
                ),
            ).sortedWith(versionComparator()).map { it.version }

        assertEquals(listOf("1.0", "9999", "20250101"), prioritized)
    }

    @Test
    fun degradesConfidenceOnOfflineBannersAndUnrecognizedProseLines() {
        val offlinePipeOutput =
            """
            Available Java Versions for Linux 64bit
            ================================================================================
            OFFLINE: only showing installed java versions
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       | >>> | 21.0.5       | tem     | installed  | 21.0.5-tem
            ================================================================================
            """.trimIndent()
        val offlinePipeReport = SdkmanListParser.parseVersionsReport(offlinePipeOutput)

        assertEquals(listOf("21.0.5-tem"), offlinePipeReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, offlinePipeReport.confidence)
        assertTrue(offlinePipeReport.issues.any { "offline" in it.lowercase() })

        val unreachableLooseOutput =
            """
            ================================================================================
            INTERNET NOT REACHABLE!
            Available Scala Versions
            ================================================================================
             > * 3.8.3
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()
        val unreachableLooseReport = SdkmanListParser.parseVersionsReport(unreachableLooseOutput)

        assertEquals(listOf("3.8.3"), unreachableLooseReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, unreachableLooseReport.confidence)
        assertTrue(unreachableLooseReport.issues.any { "offline" in it.lowercase() })

        val unrecognizedProseOutput =
            """
            Available Java Versions for Linux 64bit
            ================================================================================
            Showing cached remote catalog after partial sync.
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
            ================================================================================
            """.trimIndent()
        val proseReport = SdkmanListParser.parseVersionsReport(unrecognizedProseOutput)

        assertEquals(listOf("25.0.3-tem"), proseReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, proseReport.confidence)
        assertTrue(proseReport.issues.any { "unrecognized" in it.lowercase() })
    }

    @Test
    fun degradesConfidenceWhenPipeHeaderOmitsStatusColumnWhileStillParsingRows() {
        val missingStatusHeaderOutput =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     | 25.0.3-tem
             Temurin       | >>> | 21.0.5       | tem     | 21.0.5-tem
            ================================================================================
            """.trimIndent()

        val report = SdkmanListParser.parseVersionsReport(missingStatusHeaderOutput)

        assertEquals(listOf("21.0.5-tem", "25.0.3-tem"), report.versions.map { it.version })
        assertTrue(report.versions.first { it.version == "21.0.5-tem" }.isDefault)
        assertEquals(VersionParseConfidence.Degraded, report.confidence)
        assertTrue(report.issues.any { "status" in it.lowercase() })
    }

    @Test
    fun rejectsTrailingSpaceVersionSectionHeadersInLinearTime() {
        val adversarialHeaders =
            listOf(
                "Available Java Versions for " + " ".repeat(20_000) + "!",
                "Available Java Versions for Linux " + " ".repeat(20_000) + "!",
            )
        // Warm up regex once before measuring.
        SdkmanListParser.parseVersionsReport("Available Java Versions for Linux 64bit")
        adversarialHeaders.forEach { header ->
            val startedNanos = System.nanoTime()
            val report = SdkmanListParser.parseVersionsReport(header)
            val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L
            assertEquals(VersionParseConfidence.Degraded, report.confidence)
            assertTrue(elapsedMillis < 10_000L, "Header parsing took unexpectedly long: $elapsedMillis ms")
        }
    }

    @Test
    fun keepsPipeAndLooseParsingMutuallyExclusiveAndDegradesHeaderlessOrDuplicateVersions() {
        val mixedPipeThenLoose =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       |     | 25.0.3       | tem     |            | 25.0.3-tem
             > * 21.0.5-tem
             Unexpected summary line
            ================================================================================
            """.trimIndent()
        val mixedReport = SdkmanListParser.parseVersionsReport(mixedPipeThenLoose)
        assertEquals(listOf("25.0.3-tem"), mixedReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, mixedReport.confidence)
        assertEquals(listOf("> * 21.0.5-tem"), mixedReport.rejectedRows)
        assertTrue(mixedReport.issues.any { "unrecognized" in it.lowercase() })

        val headerlessPipeWithLooseLegend =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             Temurin       | >>> | 21.0.5       | tem     | installed  | 21.0.5-tem
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()
        val headerlessReport = SdkmanListParser.parseVersionsReport(headerlessPipeWithLooseLegend)
        assertEquals(listOf("21.0.5-tem"), headerlessReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, headerlessReport.confidence)
        assertTrue(headerlessReport.issues.any { "without a recognized table header" in it.lowercase() })

        val duplicatePipeOutput =
            """
            ================================================================================
            Available Java Versions for Linux 64bit
            ================================================================================
             Vendor        | Use | Version      | Dist    | Status     | Identifier
            --------------------------------------------------------------------------------
             Temurin       | >>> | 21.0.5       | tem     | installed  | 21.0.5-tem
             Temurin       |     | 21.0.5       | tem     |            | 21.0.5-tem
            ================================================================================
            """.trimIndent()
        val duplicatePipeReport = SdkmanListParser.parseVersionsReport(duplicatePipeOutput)
        assertEquals(listOf("21.0.5-tem"), duplicatePipeReport.versions.map { it.version })
        assertEquals(VersionParseConfidence.Degraded, duplicatePipeReport.confidence)
        assertTrue(duplicatePipeReport.issues.any { "duplicate" in it.lowercase() })

        val duplicateLooseOutput =
            """
            ================================================================================
            Available Scala Versions
            ================================================================================
             > * 3.8.3               3.3.1
                 3.8.3               2.13.6
            ================================================================================
            + - local version
            * - installed
            > - currently in use
            ================================================================================
            """.trimIndent()
        val duplicateLooseReport = SdkmanListParser.parseVersionsReport(duplicateLooseOutput)
        assertEquals(VersionParseConfidence.Degraded, duplicateLooseReport.confidence)
        assertTrue(duplicateLooseReport.issues.any { "duplicate" in it.lowercase() })
    }

    @Test
    fun sanitizesCatalogFieldsForCacheRoundTripParity() {
        val oversizedUrl = "https://example.org/" + "a".repeat(2_050)
        val output =
            """
            --------------------------------------------------------------------------------
             Ant   (1.10.17) (https://ant.apache.org/docs).
            ${'$'} sdk install ant
            --------------------------------------------------------------------------------
            Bad${'\u0007'}Display (1.0${'\u0007'})                               https://user:pass@example.org/secret
            ${'$'} sdk install maven
            --------------------------------------------------------------------------------
            Gradle (8.14) https://gradle.org/releases,
            ${'$'} sdk install gradle
            --------------------------------------------------------------------------------
            Kotlin (2.1.0) https://kotlinlang.org/docs;
            ${'$'} sdk install kotlin
            --------------------------------------------------------------------------------
            A  (1.0)                                                 $oversizedUrl
            ${'$'} sdk install sbt
            """.trimIndent()

        val catalog = SdkmanListParser.parseCatalog(output, emptySet())
        val byName = catalog.associateBy { it.name }

        assertEquals("Ant", byName.getValue("ant").displayName)
        assertEquals("1.10.17", byName.getValue("ant").stableVersion)
        assertEquals("https://ant.apache.org/docs", byName.getValue("ant").websiteUrl)

        assertEquals("Maven", byName.getValue("maven").displayName)
        assertNull(byName.getValue("maven").stableVersion)
        assertNull(byName.getValue("maven").websiteUrl)

        assertEquals("Gradle", byName.getValue("gradle").displayName)
        assertEquals("https://gradle.org/releases", byName.getValue("gradle").websiteUrl)

        assertEquals("Kotlin", byName.getValue("kotlin").displayName)
        assertEquals("https://kotlinlang.org/docs", byName.getValue("kotlin").websiteUrl)

        assertEquals("Sbt", byName.getValue("sbt").displayName)
        assertNull(byName.getValue("sbt").websiteUrl)

        val roundTripped = parseCandidateCache(renderCandidateCache(CandidateMetadataCache(42L, catalog)))
        assertEquals(catalog.sortedBy { it.name }, roundTripped.items)
    }

    @Test
    fun recognizesVersionSectionHeaderGrammarUpToLengthCap() {
        val validAtLengthCap = "Available " + "j".repeat(256 - "Available  Versions".length) + " Versions"
        val recognized =
            listOf(
                "Available Java Versions for Linux 64bit",
                "Available Gradle Versions",
                "available kotlin versions for darwin arm64",
                "AVAILABLE Spring-Boot VERSIONS FOR linux/x86_64",
                "Available\tJava \t Versions\tfor\tLinux",
                "Available Java Versions Versions",
                "Available Java versions for versions",
                validAtLengthCap,
            )
        val rejected =
            listOf(
                "available versions",
                "Available Java Versions.",
                "Available Java Versions for Linux 64bit!",
                "Available Java Versions for",
                "Available Java Versions Linux",
                "Available Java/Corretto Versions",
                "Available Java Versions for Linux 64bit" + " x".repeat(110),
                "Available " + "j".repeat(257 - "Available  Versions".length) + " Versions",
            )

        assertEquals(256, validAtLengthCap.length)
        recognized.forEach { header -> assertTrue(recognizesVersionSectionHeader(header), "Expected header: $header") }
        rejected.forEach { header -> assertFalse(recognizesVersionSectionHeader(header), "Unexpected header: $header") }
    }

    @Test
    fun parsesLongVersionSectionHeaderCandidateOnSmallStackWithoutOverflow() {
        val output = "available java" + " x".repeat(5_000) + " versions\n"

        val report = runParserOnBoundedWorker(SMALL_STACK_BYTES) { SdkmanListParser.parseVersionsReport(output) }

        assertEquals(VersionParseConfidence.Degraded, report.confidence)
        assertTrue(SECTION_HEADER_NOT_RECOGNIZED in report.issues)
    }

    @Test
    fun parsesCatalogTitleWithUnclosedParenthesesInLinearTime() {
        val output = "(".repeat(200_000) + "\n${'$'} sdk install foo"

        val catalog = runParserOnBoundedWorker { SdkmanListParser.parseCatalog(output, emptySet()) }

        assertEquals(listOf("foo"), catalog.map { it.name })
        assertNull(catalog.single().stableVersion)
        assertEquals("Foo", catalog.single().displayName)
    }

    @Test
    fun extractsStableVersionFromFirstNumericParenthesizedTitleValue() {
        val expectedStableByName =
            linkedMapOf(
                "gradle" to ("Gradle (8.14) https://gradle.org" to "8.14"),
                "empties" to ("() (x) (1.2.3)" to "1.2.3"),
                "links" to ("Links (http://1.example) (2.0)" to "2.0"),
                "nested" to ("Nested ((1.0) (2.0)" to "(1.0"),
                "padded" to ("Padded ( 3.1 )" to "3.1"),
                "unclosed" to ("Unclosed (1.0" to null),
                "wordy" to ("Wordy (beta) (alpha)" to null),
            )
        val output =
            expectedStableByName.entries.joinToString("\n---\n") { (name, headerAndStable) ->
                "${headerAndStable.first}\n${'$'} sdk install $name"
            }

        val stableByName = SdkmanListParser.parseCatalog(output, emptySet()).associate { it.name to it.stableVersion }

        assertEquals(expectedStableByName.mapValues { (_, headerAndStable) -> headerAndStable.second }, stableByName)
    }

    private fun recognizesVersionSectionHeader(line: String): Boolean =
        SECTION_HEADER_NOT_RECOGNIZED !in SdkmanListParser.parseVersionsReport(line).issues

    private fun <T : Any> runParserOnBoundedWorker(
        stackSizeBytes: Long = 0L,
        parse: () -> T,
    ): T {
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable>()
        val worker = Thread(null, { result.set(parse()) }, "sdkman-parser-test", stackSizeBytes)
        worker.isDaemon = true
        worker.setUncaughtExceptionHandler { _, error -> failure.set(error) }
        worker.start()
        worker.join(PARSE_TIME_BOUND_MILLIS)
        assertFalse(worker.isAlive, "Parsing did not finish within $PARSE_TIME_BOUND_MILLIS ms")
        assertNull(failure.get(), "Parsing failed with ${failure.get()}")
        return assertNotNull(result.get())
    }

    private companion object {
        const val PARSE_TIME_BOUND_MILLIS = 10_000L
        const val SMALL_STACK_BYTES = 512L * 1024L
        const val SECTION_HEADER_NOT_RECOGNIZED = "Version section header was not recognized."
    }
}
