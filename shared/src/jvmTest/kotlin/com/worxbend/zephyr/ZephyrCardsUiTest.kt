package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.settings.TextScale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ZephyrCardsUiTest {
    @Test
    fun candidateAndPackageCardDescriptionsKeepNonZeroHeightAt200PercentTextScale() =
        runDesktopComposeUiTest(width = 360, height = 900) {
            val ports = MemoryRouteServices()
            val candidateDescription = "Gradle build automation toolkit for JVM projects."
            val packageDescription = "Kotlin compiler and command-line runtime distribution."
            val candidate =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    description = candidateDescription,
                    installedVersions =
                        listOf(
                            CandidateVersion(
                                version = "8.14",
                                isInstalled = true,
                                isDefault = true,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                            CandidateVersion(
                                version = "7.6",
                                isInstalled = true,
                                isDefault = false,
                                remoteAvailability = RemoteAvailability.LocalOnly,
                            ),
                        ),
                    defaultVersion = "8.14",
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("7.6"),
                )
            val catalogItem =
                CandidateCatalogItem(
                    name = "kotlin",
                    displayName = "Kotlin",
                    kind = CandidateKind.Sdk,
                    description = packageDescription,
                    stableVersion = "2.1.0",
                    websiteUrl = null,
                    isInstalled = true,
                )

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, textScale = TextScale.Percent200, reducedMotion = true) {
                        Column(
                            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CandidateCard(
                                candidate = candidate,
                                protectedLocalOnlyCount = 1,
                                reviewDueCount = 1,
                                cleanupEvidenceTrusted = true,
                                cleanableVersions = listOf("7.6"),
                                onClick = {},
                                onClean = {},
                            )
                            PackageCard(
                                item = catalogItem,
                                isFavorite = true,
                                onToggleFavorite = {},
                                onClick = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            val candidateDescNode = onNodeWithText(candidateDescription)
            candidateDescNode.performScrollTo().assertIsDisplayed()
            assertTrue(
                candidateDescNode.getBoundsInRoot().height > 0.dp,
                "CandidateCard description must not collapse to 0px at 200% text scale",
            )
            assertTrue(
                candidateDescNode.getUnclippedBoundsInRoot().height > 0.dp,
                "CandidateCard description unclipped height must be > 0dp at 200% text scale",
            )

            val packageDescNode = onNodeWithText(packageDescription)
            packageDescNode.performScrollTo().assertIsDisplayed()
            assertTrue(
                packageDescNode.getBoundsInRoot().height > 0.dp,
                "PackageCard description must not collapse to 0px at 200% text scale",
            )
            assertTrue(
                packageDescNode.getUnclippedBoundsInRoot().height > 0.dp,
                "PackageCard description unclipped height must be > 0dp at 200% text scale",
            )
        }

    @Test
    fun candidateGridRendersDescriptionsAndComputesCleanableVersionsAt200PercentScale() =
        runDesktopComposeUiTest(width = 360, height = 700) {
            val ports = MemoryRouteServices()
            val cleaned = mutableListOf<Pair<String, List<String>>>()
            val description = "Maven project management and comprehension tool."
            val maven =
                Candidate(
                    name = "maven",
                    displayName = "Maven",
                    kind = CandidateKind.Sdk,
                    description = description,
                    installedVersions =
                        listOf(
                            CandidateVersion(
                                version = "3.9.9",
                                isInstalled = true,
                                isDefault = true,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                            CandidateVersion(
                                version = "3.8.1",
                                isInstalled = true,
                                isDefault = false,
                                remoteAvailability = RemoteAvailability.LocalOnly,
                            ),
                            CandidateVersion(
                                version = "3.6.3",
                                isInstalled = true,
                                isDefault = false,
                                remoteAvailability = RemoteAvailability.LocalOnly,
                            ),
                        ),
                    defaultVersion = "3.9.9",
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 2,
                    localOnlyVersions = listOf("3.8.1", "3.6.3"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )

            setContent {
                CompositionLocalProvider(LocalAppServices provides ports.services) {
                    ZephyrTheme(darkTheme = false, textScale = TextScale.Percent200, reducedMotion = true) {
                        CandidateGrid(
                            candidates = listOf(maven),
                            protectedVersions = setOf(ProtectedVersion("maven", "3.6.3")),
                            cleanupVersionsByCandidate = mapOf("maven" to listOf("3.8.1", "3.6.3")),
                            onOpen = {},
                            onClean = { name, versions -> cleaned += name to versions },
                        )
                    }
                }
            }
            waitForIdle()

            val descNode = onNodeWithText(description)
            descNode.assertIsDisplayed()
            assertTrue(
                descNode.getBoundsInRoot().height > 0.dp,
                "CandidateGrid card description must have non-zero height at 200% text scale",
            )

            onNodeWithText("Clean unprotected").performClick()
            runOnIdle {
                assertEquals(listOf("maven" to listOf("3.8.1")), cleaned)
            }
        }
}
