package com.worxbend.zephyr

import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.settings.UpdateNotificationPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateCenterTest {
    @Test
    fun findsCatalogStableVersionsThatAreNotInstalled() {
        val installed = candidate("gradle", "8.10")
        val catalog = catalog("gradle", "8.14")

        val update = availableCandidateUpdates(listOf(installed), listOf(catalog)).single()

        assertEquals("8.10", update.currentVersion)
        assertEquals("8.14", update.targetVersion)
        assertEquals(StableTargetState.Missing, update.state)
    }

    @Test
    fun classifiesInstalledStableVersionThatIsNotDefaultAsInactiveAndSelectable() {
        val installed =
            candidate(
                name = "gradle",
                defaultVersion = "8.10",
                installedVersions = listOf("8.10", "8.14"),
            )
        val catalog = catalog("gradle", "8.14")

        assertEquals(
            StableTargetState.InstalledInactive,
            availableCandidateUpdates(listOf(installed), listOf(catalog)).single().state,
        )
    }

    @Test
    fun classifiesActiveStableVersionAndExcludesItFromActions() {
        val installed = candidate("gradle", "8.14")
        val catalog = catalog("gradle", "8.14")

        assertEquals(
            StableTargetState.Active,
            stableCandidateTargets(listOf(installed), listOf(catalog)).single().state,
        )
        assertTrue(availableCandidateUpdates(listOf(installed), listOf(catalog)).isEmpty())
    }

    @Test
    fun updateOnlyPolicyNotifiesWithoutOpeningBrowse() {
        val notification =
            updateNotification(
                policy = UpdateNotificationPolicy.UpdatesOnly,
                candidates = listOf(candidate("gradle", "8.10")),
                catalog = listOf(catalog("gradle", "8.14")),
            )

        assertEquals("1 toolchain update available", notification?.title)
        assertEquals("Gradle 8.14 (install and activate)", notification?.message)
        assertEquals("gradle:8.14:Missing", notification?.signature)
    }

    @Test
    fun notificationDistinguishesInstalledActivationFromMissingDownload() {
        val notification =
            updateNotification(
                policy = UpdateNotificationPolicy.UpdatesOnly,
                candidates =
                    listOf(
                        candidate("gradle", "8.10", listOf("8.10", "8.14")),
                    ),
                catalog = listOf(catalog("gradle", "8.14")),
            )

        assertEquals("1 stable update ready to activate", notification?.title)
        assertEquals("Gradle 8.14 (activate installed)", notification?.message)
        assertEquals("gradle:8.14:InstalledInactive", notification?.signature)
    }

    @Test
    fun notificationPolicyControlsCurrentAndDisabledChecks() {
        val candidates = listOf(candidate("gradle", "8.14"))
        val catalog = listOf(catalog("gradle", "8.14"))

        assertEquals(
            null,
            updateNotification(UpdateNotificationPolicy.Off, candidates, catalog),
        )
        assertEquals(
            null,
            updateNotification(UpdateNotificationPolicy.UpdatesOnly, candidates, catalog),
        )
        assertEquals(
            "Your loaded SDKMAN toolchain is current.",
            updateNotification(UpdateNotificationPolicy.AllChecks, candidates, catalog)?.message,
        )
    }

    @Test
    fun danglingDefaultIsClassifiedAsMissingRatherThanActive() {
        val dangling =
            candidate(
                name = "gradle",
                defaultVersion = "8.14",
                installedVersions = listOf("8.10"),
            )
        val catalog = catalog("gradle", "8.14")

        val update = availableCandidateUpdates(listOf(dangling), listOf(catalog)).single()
        assertEquals(StableTargetState.Missing, update.state)
    }

    @Test
    fun candidateWithoutDefaultReportsNoCurrentVersionInsteadOfAnArbitraryInstall() {
        val noDefault =
            candidate(
                name = "gradle",
                defaultVersion = null,
                installedVersions = listOf("8.10", "8.9"),
            )

        val update = stableCandidateTargets(listOf(noDefault), listOf(catalog("gradle", "8.14"))).single()

        assertEquals(null, update.currentVersion)
        assertEquals(StableTargetState.Missing, update.state)
    }

    @Test
    fun malformedCandidateNamesAndStableVersionsAreIgnored() {
        val invalidCandidate = candidate("../gradle", "8.10")
        val validCandidate = candidate("gradle", "8.10")
        val catalog =
            listOf(
                catalog("../gradle", "8.14"),
                catalog("gradle", "current"),
            )

        assertTrue(stableCandidateTargets(listOf(invalidCandidate, validCandidate), catalog).isEmpty())
        assertTrue(
            stableCandidateTargets(
                listOf(validCandidate),
                listOf(catalog("gradle", "8.14;rm -rf /")),
            ).isEmpty(),
        )
    }

    @Test
    fun duplicateCandidatesAreDeduplicatedSoUpdateActivationRemainsValid() {
        val first = candidate("gradle", "8.10")
        val duplicate = candidate("gradle", "8.12")
        val updates = availableCandidateUpdates(listOf(first, duplicate), listOf(catalog("gradle", "8.14")))

        assertEquals(1, updates.size)
        val transaction =
            SdkmanTransaction.UpdateActivation(
                updates.map {
                    UpdateActivationTarget(
                        candidate = it.candidate,
                        version = it.targetVersion,
                        requiresInstall = it.state == StableTargetState.Missing,
                    )
                },
            )
        assertEquals("gradle", transaction.targets.single().candidate)
    }

    @Test
    fun duplicateCandidatesMergeInstalledVersionsAndRetainFirstSeenMetadata() {
        val first =
            candidate(
                name = "gradle",
                defaultVersion = "8.10",
                installedVersions = listOf("8.10"),
            ).copy(displayName = "Gradle Primary")
        val duplicate =
            candidate(
                name = "gradle",
                defaultVersion = "8.10",
                installedVersions = listOf("8.14"),
            ).copy(displayName = "Gradle Secondary")

        val update = stableCandidateTargets(listOf(first, duplicate), listOf(catalog("gradle", "8.14"))).single()

        assertEquals("Gradle Primary", update.displayName)
        assertEquals("8.10", update.currentVersion)
        assertEquals(StableTargetState.InstalledInactive, update.state)
    }

    @Test
    fun stableCandidateTargetsBreaksDisplayNameTiesDeterministicallyByCandidateKey() {
        val alpha = candidate("alpha-tool", "1.0").copy(displayName = "Tool")
        val beta = candidate("beta-tool", "1.0").copy(displayName = "tool")
        val catalog =
            listOf(
                catalog("beta-tool", "2.0"),
                catalog("alpha-tool", "2.0"),
            )

        val forward = stableCandidateTargets(listOf(alpha, beta), catalog).map(CandidateUpdate::candidate)
        val reversed = stableCandidateTargets(listOf(beta, alpha), catalog).map(CandidateUpdate::candidate)

        assertEquals(listOf("alpha-tool", "beta-tool"), forward)
        assertEquals(forward, reversed)
    }

    @Test
    fun ignoresCandidatesWithZeroInstalledVersions() {
        val emptyVersions =
            candidate(
                name = "gradle",
                defaultVersion = null,
                installedVersions = emptyList(),
            )
        val onlyUninstalledVersion =
            Candidate(
                name = "kotlin",
                displayName = "Kotlin",
                kind = CandidateKind.Sdk,
                installedVersions =
                    listOf(
                        CandidateVersion(
                            version = "2.1.0",
                            isInstalled = false,
                            isDefault = true,
                            isRemoteAvailable = true,
                        ),
                    ),
                defaultVersion = "2.1.0",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val catalog =
            listOf(
                catalog("gradle", "8.14"),
                catalog("kotlin", "2.2.0"),
                catalog("maven", "3.9.9"),
            )

        assertTrue(stableCandidateTargets(listOf(emptyVersions, onlyUninstalledVersion), catalog).isEmpty())
        assertTrue(availableCandidateUpdates(listOf(emptyVersions, onlyUninstalledVersion), catalog).isEmpty())
        assertEquals(
            null,
            updateNotification(
                policy = UpdateNotificationPolicy.UpdatesOnly,
                candidates = listOf(emptyVersions, onlyUninstalledVersion),
                catalog = catalog,
            ),
        )

        val installedMaven = candidate("maven", "3.9.8")
        val updates = availableCandidateUpdates(listOf(emptyVersions, onlyUninstalledVersion, installedMaven), catalog)
        assertEquals(listOf("maven"), updates.map(CandidateUpdate::candidate))
        assertEquals(
            "maven:3.9.9:Missing",
            updateNotification(
                policy = UpdateNotificationPolicy.UpdatesOnly,
                candidates = listOf(emptyVersions, onlyUninstalledVersion, installedMaven),
                catalog = catalog,
            )?.signature,
        )
    }

    @Test
    fun excludesCandidatesWithOnlyInvalidInstalledVersionsAndSanitizesInvalidDefaults() {
        val onlyInvalidInstalled =
            candidate(
                name = "gradle",
                defaultVersion = "current",
                installedVersions = listOf("current", "../evil", "8.10;rm"),
            )
        val validWithInvalidDefault =
            candidate(
                name = "kotlin",
                defaultVersion = "../evil",
                installedVersions = listOf("../evil", "2.1.0"),
            )
        val validWithInvalidExtraAndActiveStable =
            candidate(
                name = "maven",
                defaultVersion = "3.9.9",
                installedVersions = listOf("current", "3.9.9"),
            )
        val catalog =
            listOf(
                catalog("gradle", "8.14"),
                catalog("kotlin", "2.2.0"),
                catalog("maven", "3.9.9"),
            )

        val targets =
            stableCandidateTargets(
                listOf(onlyInvalidInstalled, validWithInvalidDefault, validWithInvalidExtraAndActiveStable),
                catalog,
            )
        assertEquals(listOf("kotlin", "maven"), targets.map(CandidateUpdate::candidate))

        val kotlinTarget = targets.first { it.candidate == "kotlin" }
        assertEquals(null, kotlinTarget.currentVersion)
        assertEquals("2.2.0", kotlinTarget.targetVersion)
        assertEquals(StableTargetState.Missing, kotlinTarget.state)

        val mavenTarget = targets.first { it.candidate == "maven" }
        assertEquals("3.9.9", mavenTarget.currentVersion)
        assertEquals(StableTargetState.Active, mavenTarget.state)

        val available =
            availableCandidateUpdates(
                listOf(onlyInvalidInstalled, validWithInvalidDefault, validWithInvalidExtraAndActiveStable),
                catalog,
            )
        assertEquals(listOf(kotlinTarget), available)
    }

    private fun candidate(
        name: String,
        defaultVersion: String?,
        installedVersions: List<String> = listOfNotNull(defaultVersion),
    ) = Candidate(
        name = name,
        displayName = name.replaceFirstChar { it.titlecase() },
        kind = CandidateKind.Sdk,
        installedVersions =
            installedVersions.map {
                CandidateVersion(it, true, it == defaultVersion, true)
            },
        defaultVersion = defaultVersion,
        hasLocalOnlyVersions = false,
        localOnlyVersionCount = 0,
        localOnlyVersions = emptyList(),
    )

    private fun catalog(
        name: String,
        stableVersion: String,
    ) = CandidateCatalogItem(
        name = name,
        displayName = name.replaceFirstChar { it.titlecase() },
        stableVersion = stableVersion,
        description = null,
        websiteUrl = null,
        kind = CandidateKind.Sdk,
        isInstalled = true,
    )
}
