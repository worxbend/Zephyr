package com.worxbend.zephyr.viewmodel

import com.worxbend.zephyr.application.operation.OperationAdmission
import com.worxbend.zephyr.application.operation.OperationCoordinator
import com.worxbend.zephyr.application.operation.OperationCoordinatorState
import com.worxbend.zephyr.application.operation.OperationReview
import com.worxbend.zephyr.busyLabel
import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.CandidateMetadataCache
import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateMetadataStatus
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.IntegrityCheckId
import com.worxbend.zephyr.domain.IntegrityStatus
import com.worxbend.zephyr.domain.JournalExportResult
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanProgress
import com.worxbend.zephyr.domain.LocalOnlyCandidateScanStatus
import com.worxbend.zephyr.domain.LocalOnlyScanProgress
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.RemoteEvidenceState
import com.worxbend.zephyr.domain.SdkmanCommandAction
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import com.worxbend.zephyr.domain.StorageInventory
import com.worxbend.zephyr.domain.StorageMeasurement
import com.worxbend.zephyr.domain.SupportBundleExportResult
import com.worxbend.zephyr.domain.UninstallTarget
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.domain.VersionStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ZephyrViewModelTest {
    @Test
    fun activityInboxLoadsAndPersistsAcknowledgementAcrossRestarts() {
        val stored =
            ActivityEvent(
                id = 19,
                timestampEpochMillis = 500,
                severity = ActivitySeverity.Warning,
                message = "Interrupted task",
                action = ActivityAction.OpenTaskCenter,
            )
        val activityStore = InMemoryActivityStore(listOf(stored))
        val first =
            ZephyrViewModel(
                repository = FakeSdkmanRepository(),
                dispatcher = testScope(),
                activityStore = activityStore,
            )
        try {
            assertEquals(listOf(stored), assertIs<ZephyrUiState.Ready>(first.state.value).activityEvents)
            first.dismissActivity(stored.id)
            assertTrue(activityStore.events.single().acknowledged)
        } finally {
            first.close()
        }

        val second =
            ZephyrViewModel(
                repository = FakeSdkmanRepository(),
                dispatcher = testScope(),
                activityStore = activityStore,
            )
        try {
            assertTrue(assertIs<ZephyrUiState.Ready>(second.state.value).activityEvents.single().acknowledged)
        } finally {
            second.close()
        }
    }

    @Test
    fun openingStorageCenterLoadsSafeInventoryForCurrentCandidates() {
        val candidate =
            Candidate(
                name = "gradle",
                displayName = "Gradle",
                kind = CandidateKind.Sdk,
                installedVersions = listOf(CandidateVersion("9.0", true, true, true)),
                defaultVersion = "9.0",
                hasLocalOnlyVersions = false,
                localOnlyVersionCount = 0,
                localOnlyVersions = emptyList(),
            )
        val inventory =
            StorageInventory(
                versions =
                    listOf(
                        VersionStorage(
                            candidate = "gradle",
                            candidateDisplayName = "Gradle",
                            version = "9.0",
                            measurement = StorageMeasurement.Exact(42),
                            isDefault = true,
                            isProtected = false,
                            remoteAvailability = RemoteAvailability.Available,
                        ),
                    ),
                scannedAtEpochMillis = 10,
            )
        val repository =
            FakeSdkmanRepository(
                installedCandidate = candidate,
                storageInventory = inventory,
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.navigate(ZephyrRoute.Storage)

            val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(ZephyrRoute.Storage, state.route)
            assertEquals(inventory, state.storageInventory)
            assertEquals(1, repository.storageInventoryCalls)
            assertFalse(state.storageScanInProgress)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun initialLoadDoesNotRefreshRemoteMetadata() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            assertEquals(0, repository.catalogCalls)
            assertEquals(0, repository.metadataRefreshCalls)
            assertEquals(
                IntegrityStatus.Passed,
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).integrityChecks.single().status,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun openingBrowseLoadsTheCatalogWithMetadataRefresh() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.navigate(ZephyrRoute.BrowseSdks)

            assertEquals(listOf(true), repository.catalogRefreshRequests)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun cachedCatalogRemainsBrowsableOfflineWithItsTimestamp() {
        val cachedItem =
            CandidateCatalogItem(
                name = "gradle",
                displayName = "Gradle",
                stableVersion = "8.14",
                description = null,
                websiteUrl = "https://gradle.org",
                kind = CandidateKind.Sdk,
                isInstalled = false,
            )
        val repository =
            FakeSdkmanRepository(
                cachedCatalog = CandidateMetadataCache(123_456L, listOf(cachedItem)),
                connectivity = testConnectivity(ConnectivityOutcome.Service),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            val loaded = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(listOf(cachedItem), loaded.catalog)
            assertTrue(loaded.catalogIsCached)
            assertEquals(123_456L, loaded.catalogCachedAtEpochMillis)

            viewModel.navigate(ZephyrRoute.BrowseSdks)

            val offline = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(listOf(cachedItem), offline.catalog)
            assertFalse(offline.isCatalogLoading)
            assertEquals(0, repository.catalogCalls)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun transientCatalogReadIsRetriedUntilItSucceeds() {
        val repository = FakeSdkmanRepository(catalogFailuresBeforeSuccess = 2)
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                readRetryDelaysMillis = listOf(0, 0),
            )
        try {
            viewModel.navigate(ZephyrRoute.BrowseSdks)

            assertEquals(3, repository.catalogCalls)
            assertEquals(null, assertIs<ZephyrUiState.Ready>(viewModel.state.value).readRetryStatus)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun catalogReadRetriesNeverRepeatTheMetadataRefresh() {
        val repository = FakeSdkmanRepository(catalogFailuresBeforeSuccess = 1)
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                readRetryDelaysMillis = listOf(0, 0),
            )
        try {
            viewModel.navigate(ZephyrRoute.BrowseSdks)

            assertEquals(listOf(true, false), repository.catalogRefreshRequests)
            assertFalse(assertIs<ZephyrUiState.Ready>(viewModel.state.value).catalogIsCached)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun navigationDuringALiveTaskKeepsTheCachedCatalogWithoutMetadataRefresh() =
        runTest {
            val installGate = CompletableDeferred<Unit>()
            val cachedItem = catalogItem("gradle")
            val repository =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(123_456L, listOf(cachedItem)),
                    installGate = installGate,
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.install("java", "21-tem")
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds.isNotEmpty())

                vm.navigate(ZephyrRoute.UpdateCenter)
                runCurrent()

                val duringTask = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(0, repository.catalogCalls, "A live task must not share SDKMAN with an unreviewed sdk update")
                assertEquals(listOf(cachedItem), duringTask.catalog)
                assertTrue(duringTask.catalogIsCached)
                assertEquals(123_456L, duringTask.catalogCachedAtEpochMillis)
                assertEquals("Showing cached candidate metadata until the running task finishes.", duringTask.lastOutcome)

                installGate.complete(Unit)
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds.isEmpty())
                vm.navigate(ZephyrRoute.UpdateCenter)
                runCurrent()

                assertEquals(listOf(true), repository.catalogRefreshRequests)
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).catalogIsCached)
            } finally {
                installGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun navigationDuringALiveTaskDefersTheMetadataRefreshOfAnEmptyCatalog() =
        runTest {
            val installGate = CompletableDeferred<Unit>()
            val listedItem = catalogItem("kotlin")
            val repository = FakeSdkmanRepository(catalogItems = listOf(listedItem), installGate = installGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.install("java", "21-tem")
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds.isNotEmpty())

                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()

                val duringTask = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(listOf(false), repository.catalogRefreshRequests)
                assertEquals(listOf(listedItem), duringTask.catalog)
                assertTrue(duringTask.catalogIsCached, "A deferred refresh must leave the catalog eligible for the next idle load")
                assertFalse(duringTask.isCatalogLoading)

                installGate.complete(Unit)
                runCurrent()
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()

                assertEquals(listOf(false, true), repository.catalogRefreshRequests)
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).catalogIsCached)
            } finally {
                installGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun navigationDuringATransactionReviewDoesNotRefreshMetadata() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21-tem"))
            assertIs<SdkmanTransaction.Install>(assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction)

            viewModel.navigate(ZephyrRoute.BrowseSdks)

            assertEquals(listOf(false), repository.catalogRefreshRequests)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun mutatingInstallIsNeverAutomaticallyRetried() {
        val repository = FakeSdkmanRepository(installFailure = IllegalStateException("connection reset"))
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                readRetryDelaysMillis = listOf(0, 0),
            )
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21-tem"))
            viewModel.confirmTransaction()

            assertEquals(listOf("install:java:21-tem"), repository.mutationCalls)
            assertEquals(
                OperationStatus.Indeterminate,
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).operationJournal.single().status,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun metadataFailureLeavesTheUiInteractiveAndReportsTheError() {
        val repository = FakeSdkmanRepository(catalogFailure = IllegalStateException("network unavailable"))
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.refreshMetadata()

            val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertFalse(state.isCatalogLoading)
            assertEquals("Candidate metadata refresh failed: network unavailable", state.errorMessage)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun scheduledMetadataRefreshRunsOnlyWhenOnlineAndIdle() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.refreshMetadataIfIdle()

            assertEquals(1, repository.metadataRefreshCalls)
            assertEquals(
                "Scheduled metadata refresh completed. Loaded 0 packages.",
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).lastOutcome,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun scheduledMetadataRefreshSkipsOfflineState() {
        val repository =
            FakeSdkmanRepository(
                connectivity = testConnectivity(ConnectivityOutcome.Service),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.refreshMetadataIfIdle()

            assertEquals(0, repository.metadataRefreshCalls)
            assertEquals(
                ConnectivityState.Offline,
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).connectivityStatus.state,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun scheduledMetadataRefreshDoesNotInterruptPendingConfirmation() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21.0.5-tem"))

            viewModel.refreshMetadataIfIdle()

            assertEquals(0, repository.metadataRefreshCalls)
            assertIs<SdkmanTransaction.Install>(
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun selfUpdateExceptionLeavesTheUiInteractiveAndReportsTheError() {
        val repository = FakeSdkmanRepository(selfUpdateFailure = IllegalStateException("connection reset"))
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.checkSdkmanUpdates()

            val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertFalse(state.isRefreshing)
            assertEquals(
                "SDKMAN home verification and metadata refresh outcome could not be verified: connection reset",
                state.errorMessage,
            )
            val selfUpdateStatus = assertIs<SdkmanSelfUpdateStatus.Failed>(state.sdkmanStatus.selfUpdateStatus)
            assertTrue(selfUpdateStatus.indeterminate)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun refreshPreservesTheCurrentRouteInsteadOfWritingAStaleSnapshot() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.navigate(ZephyrRoute.BrowseSdks)
            viewModel.refreshInstalled()

            val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertIs<ZephyrRoute.BrowseSdks>(state.route)
            assertTrue(state.candidates.isEmpty())
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun openingAnUninstalledPackageDoesNotAddItToInstalledCandidates() {
        val repository = FakeSdkmanRepository(remoteDetail = remoteCandidate("gradle"))
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.navigate(ZephyrRoute.SdkDetail("gradle"))

            val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals("gradle", state.selectedCandidate?.name)
            assertTrue(state.candidates.isEmpty())
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun ignoresRepeatedOperationsWhileAnotherOperationIsRunning() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(refreshStarted = refreshStarted, refreshGate = refreshGate)
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                viewModel.refreshInstalled()
                runCurrent()
                refreshStarted.await()
                viewModel.refreshInstalled()
                runCurrent()
                refreshGate.complete(Unit)
                runCurrent()

                assertFalse(assertIs<ZephyrUiState.Ready>(viewModel.state.value).isRefreshing)
                assertEquals(2, repository.installedCandidatesCalls)
            } finally {
                refreshGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun loadsARequestedDetailAfterAnActiveScanFinishes() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            val java = remoteCandidate("java", CandidateKind.Jdk)
            val repository =
                FakeSdkmanRepository(
                    remoteDetail = java,
                    installedCandidate = java,
                    refreshStarted = refreshStarted,
                    refreshGate = refreshGate,
                )
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                viewModel.scanLocalOnly()
                runCurrent()
                refreshStarted.await()
                viewModel.navigate(ZephyrRoute.JdkDetail())
                runCurrent()
                refreshGate.complete(Unit)
                runCurrent()

                val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertIs<ZephyrRoute.JdkDetail>(state.route)
                assertEquals("java", state.selectedCandidate?.name)
            } finally {
                refreshGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun activeLocalOnlyAuditRejectsMutationReviewAndPerformsNoMutation() =
        runTest {
            val scanStarted = CompletableDeferred<Unit>()
            val scanGate = CompletableDeferred<Unit>()
            val java = remoteCandidate("java", CandidateKind.Jdk)
            val repository =
                FakeSdkmanRepository(
                    installedCandidate = java,
                    remoteDetail = java,
                    refreshStarted = scanStarted,
                    refreshGate = scanGate,
                )
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                viewModel.scanLocalOnly()
                runCurrent()
                scanStarted.await()
                viewModel.requestTransaction(SdkmanTransaction.SetDefault("java", "21-tem"))
                runCurrent()

                val scanning = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertTrue(scanning.localOnlyScanInProgress)
                assertEquals(null, scanning.pendingTransaction)
                assertTrue(repository.mutationCalls.isEmpty())

                scanGate.complete(Unit)
                runCurrent()

                assertFalse(assertIs<ZephyrUiState.Ready>(viewModel.state.value).localOnlyScanInProgress)
                assertTrue(repository.mutationCalls.isEmpty())
            } finally {
                scanGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun liveMutationPreventsLocalOnlyAuditAndFailedReadRetryFromStarting() =
        runTest {
            val installGate = CompletableDeferred<Unit>()
            val java = remoteCandidate("java", CandidateKind.Jdk)
            val repository = FakeSdkmanRepository(installedCandidate = java, installGate = installGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.scanLocalOnly()
                runCurrent()
                assertEquals(
                    listOf("java"),
                    assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanProgress?.failures?.map { it.candidate },
                )
                vm.install("java", "21-tem")
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds.isNotEmpty())
                val installedReads = repository.installedCandidatesCalls
                val connectivityReads = repository.connectivityCalls

                vm.scanLocalOnly()
                vm.retryFailedLocalOnlyReads()
                runCurrent()

                assertEquals(installedReads, repository.installedCandidatesCalls, "An audit must not read a live mutation's inventory")
                assertEquals(connectivityReads, repository.connectivityCalls)
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanProgress)
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanInProgress)
            } finally {
                installGate.complete(Unit)
                runCurrent()
                vm.close()
            }
        }

    @Test
    fun mutationInvalidatesSuspendedAuditBeforeSnapshotOrFindingCanPublish() =
        runTest {
            listOf(true, false).forEach { suspendSnapshot ->
                val readStarted = CompletableDeferred<Unit>()
                val readGate = CompletableDeferred<Unit>()
                val installed =
                    remoteCandidate("gradle").copy(
                        installedVersions = listOf(CandidateVersion("8.10", true, false, false)),
                    )
                val obsoleteFinding =
                    installed.copy(
                        hasLocalOnlyVersions = true,
                        localOnlyVersionCount = 1,
                        localOnlyVersions = listOf("8.10"),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                val fake = FakeSdkmanRepository()
                var inventoryReads = 0
                var mutated = false
                val repository =
                    object : SdkmanRepository by fake {
                        override suspend fun installedCandidates(): List<Candidate> {
                            inventoryReads += 1
                            val snapshot = listOf(installed.copy(description = if (mutated) "post mutation" else "before mutation"))
                            if (suspendSnapshot && inventoryReads == 2) {
                                readStarted.complete(Unit)
                                readGate.await()
                            }
                            return snapshot
                        }

                        override suspend fun mergedCandidate(candidate: String): Candidate {
                            if (!suspendSnapshot) {
                                readStarted.complete(Unit)
                                readGate.await()
                            }
                            return obsoleteFinding
                        }

                        override suspend fun install(
                            candidate: String,
                            version: String,
                        ): CommandOutcome {
                            mutated = true
                            return fake.install(candidate, version)
                        }
                    }
                val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
                runCurrent()
                val observations = mutableListOf<Candidate>()
                val observer =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        vm.state.collect { state ->
                            observations += (state as? ZephyrUiState.Ready)?.localOnlyScanProgress?.trustedFindings.orEmpty()
                        }
                    }
                try {
                    vm.scanLocalOnly()
                    runCurrent()
                    readStarted.await()
                    vm.install("gradle", "8.14")
                    runCurrent()
                    assertEquals(OperationStatus.Succeeded, assertIs<ZephyrUiState.Ready>(vm.state.value).operationJournal.single().status)
                    assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanProgress)

                    readGate.complete(Unit)
                    runCurrent()

                    assertTrue(
                        observations.isEmpty(),
                        "An obsolete audit must not become observation history (snapshot gate: $suspendSnapshot)",
                    )
                    val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                    assertEquals(null, ready.localOnlyScanProgress)
                    assertFalse(ready.localOnlyScanInProgress)
                    assertEquals("post mutation", ready.candidates.single().description)
                    vm.cleanLocalOnly("gradle", listOf("8.10"))
                    runCurrent()
                    assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).pendingTransaction)
                    assertEquals(listOf("install:gradle:8.14"), fake.mutationCalls)
                    val readsAfterMutation = inventoryReads
                    vm.retryFailedLocalOnlyReads()
                    runCurrent()
                    assertEquals(readsAfterMutation, inventoryReads)
                    vm.scanLocalOnly()
                    runCurrent()
                    assertTrue(observations.isNotEmpty(), "A fresh post-mutation audit must still publish trusted findings")
                    vm.cleanLocalOnly("gradle", listOf("8.10"))
                    runCurrent()
                    assertIs<SdkmanTransaction.CleanLocalOnly>(assertIs<ZephyrUiState.Ready>(vm.state.value).pendingTransaction)
                } finally {
                    observer.cancel()
                    readGate.complete(Unit)
                    vm.close()
                }
            }
        }

    @Test
    fun invalidatedAuditFailureCannotClearLiveMutationStateOrPublishActivity() =
        runTest {
            listOf(true, false).forEach { suspendConnectivity ->
                val readStarted = CompletableDeferred<Unit>()
                val readGate = CompletableDeferred<Unit>()
                val installGate = CompletableDeferred<Unit>()
                val fake = FakeSdkmanRepository(installGate = installGate)
                var connectivityReads = 0
                var inventoryReads = 0
                val repository =
                    object : SdkmanRepository by fake {
                        override suspend fun checkConnectivity(): ConnectivityStatus {
                            connectivityReads += 1
                            if (suspendConnectivity && connectivityReads == 2) {
                                readStarted.complete(Unit)
                                readGate.await()
                                return testConnectivity(ConnectivityOutcome.Service)
                            }
                            return testConnectivity()
                        }

                        override suspend fun installedCandidates(): List<Candidate> {
                            inventoryReads += 1
                            if (!suspendConnectivity && inventoryReads == 2) {
                                readStarted.complete(Unit)
                                readGate.await()
                                error("obsolete inventory failure")
                            }
                            return emptyList()
                        }
                    }
                val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
                runCurrent()
                try {
                    vm.scanLocalOnly()
                    runCurrent()
                    readStarted.await()
                    vm.install("gradle", "8.14")
                    runCurrent()
                    readGate.complete(Unit)
                    runCurrent()

                    val live = assertIs<ZephyrUiState.Ready>(vm.state.value)
                    assertTrue(live.liveOperationIds.isNotEmpty())
                    assertTrue(live.isRefreshing, "A stale audit failure must not clear mutation busy state")
                    assertEquals(ConnectivityState.Online, live.connectivityStatus.state)
                    assertEquals(null, live.localOnlyScanProgress)
                    assertFalse(live.localOnlyScanInProgress)
                    assertEquals(null, live.errorMessage)
                    assertTrue(live.activityEvents.isEmpty())
                    installGate.complete(Unit)
                    runCurrent()
                    val completed = assertIs<ZephyrUiState.Ready>(vm.state.value)
                    assertEquals(OperationStatus.Succeeded, completed.operationJournal.single().status)
                    assertEquals(listOf("Installed"), completed.activityEvents.map { it.message })
                } finally {
                    readGate.complete(Unit)
                    installGate.complete(Unit)
                    vm.close()
                }
            }
        }

    @Test
    fun pendingTransactionReviewPreventsLocalOnlyAuditFromStarting() {
        val java = remoteCandidate("java", CandidateKind.Jdk)
        val repository = FakeSdkmanRepository(installedCandidate = java, remoteDetail = java)
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction = SdkmanTransaction.SetDefault("java", "21-tem")
        try {
            viewModel.requestTransaction(transaction)
            viewModel.scanLocalOnly()

            val reviewing = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(transaction, reviewing.pendingTransaction)
            assertEquals(1, repository.installedCandidatesCalls)
            assertTrue(repository.mutationCalls.isEmpty())

            viewModel.confirmTransaction()
            assertEquals(listOf("default:java:21-tem"), repository.mutationCalls)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun loadsBrowseCatalogRequestedDuringAnActiveScan() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(refreshStarted = refreshStarted, refreshGate = refreshGate)
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                viewModel.scanLocalOnly()
                runCurrent()
                refreshStarted.await()
                viewModel.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                refreshGate.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertIs<ZephyrRoute.BrowseSdks>(ready.route)
                assertEquals(listOf(true), repository.catalogRefreshRequests)
            } finally {
                refreshGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun leavingASlowDetailRequestClearsOnlyTheDetailLoadingState() =
        runTest {
            val detailStarted = CompletableDeferred<Unit>()
            val detailGate = CompletableDeferred<Unit>()
            val detailCompleted = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    remoteDetail = remoteCandidate("gradle"),
                    detailStarted = detailStarted,
                    detailGate = detailGate,
                    detailCompleted = detailCompleted,
                )
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)

                viewModel.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                detailStarted.await()
                viewModel.navigate(ZephyrRoute.InstalledSdks)
                runCurrent()
                detailGate.complete(Unit)
                runCurrent()
                detailCompleted.await()

                val state = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertIs<ZephyrRoute.InstalledSdks>(state.route)
                assertEquals(null, state.detailLoadingCandidate)
                assertFalse(state.isRefreshing)
            } finally {
                detailGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun mutationRunsOnlyAfterItsTypedTransactionIsConfirmed() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
        try {
            viewModel.requestTransaction(transaction)

            val pending = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(transaction, pending.pendingTransaction)
            assertEquals(DiskImpactKind.None, pending.pendingTransactionDiskImpact?.kind)
            assertTrue(repository.mutationCalls.isEmpty())

            viewModel.confirmTransaction()

            assertEquals(listOf("install:java:21.0.5-tem"), repository.mutationCalls)
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(null, ready.pendingTransaction)
            assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
            assertEquals("Installed", ready.operationJournal.single().outcome)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun batchInstallRunsTargetsSequentiallyAndRetainsPerItemResults() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.BatchInstall(
                listOf(
                    InstallTarget("gradle", "8.14"),
                    InstallTarget("kotlin", "2.2.0"),
                ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            assertEquals(
                listOf("install:gradle:8.14", "install:kotlin:2.2.0"),
                repository.mutationCalls,
            )
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(
                listOf(BatchItemStatus.Succeeded, BatchItemStatus.Succeeded),
                ready.batchInstallProgress.map { it.status },
            )
            assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun batchProgressKeepsUnverifiedStepsDistinctFromFailures() {
        val repository =
            FakeSdkmanRepository(
                installOutcomes =
                    mapOf(
                        ("gradle" to "8.14") to
                            CommandOutcome(false, "Install could not be verified", CommandOutcomeStatus.Indeterminate),
                    ),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.BatchInstall(
                listOf(
                    InstallTarget("gradle", "8.14"),
                    InstallTarget("kotlin", "2.2.0"),
                ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(
                listOf(OperationStepStatus.Indeterminate, OperationStepStatus.Succeeded),
                ready.operationJournal
                    .single()
                    .steps
                    .map { it.status },
            )
            assertEquals(
                listOf(BatchItemStatus.Indeterminate, BatchItemStatus.Succeeded),
                ready.batchInstallProgress.map { it.status },
            )
            assertEquals(
                "Could not verify",
                ready.batchInstallProgress
                    .first()
                    .status.label,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun snapshotRestoreRunsInstallsBeforeDefaultsAndRetainsProgress() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.SnapshotRestore(
                listOf(
                    PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                    PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            assertEquals(
                listOf("install:java:21-tem", "default:java:21-tem"),
                repository.mutationCalls,
            )
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(
                listOf(BatchItemStatus.Succeeded, BatchItemStatus.Succeeded),
                ready.snapshotRestoreProgress.map { it.status },
            )
            assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun profileActivationRunsMissingInstallsThenDefaultsWithoutUninstalls() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.ToolchainActivation(
                profileName = "Backend",
                commands =
                    listOf(
                        PlannedSdkmanCommand(SdkmanCommandAction.Install, "java", "21-tem"),
                        PlannedSdkmanCommand(SdkmanCommandAction.SetDefault, "java", "21-tem"),
                    ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            assertEquals(
                listOf("install:java:21-tem", "default:java:21-tem"),
                repository.mutationCalls,
            )
            assertTrue(repository.mutationCalls.none { it.startsWith("uninstall:") })
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
            assertEquals(
                listOf(BatchItemStatus.Succeeded, BatchItemStatus.Succeeded),
                ready.snapshotRestoreProgress.map { it.status },
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun stableUpdateSkipsOnlyDefaultWhoseInstallFailedAndContinuesUnrelatedTargets() {
        val repository =
            FakeSdkmanRepository(
                installOutcomes =
                    mapOf(
                        ("gradle" to "8.14") to CommandOutcome(false, "Download failed"),
                        ("kotlin" to "2.2.0") to CommandOutcome(true, "Installed"),
                    ),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.UpdateActivation(
                listOf(
                    UpdateActivationTarget("gradle", "8.14", true),
                    UpdateActivationTarget("kotlin", "2.2.0", true),
                ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            assertEquals(
                listOf(
                    "install:gradle:8.14",
                    "install:kotlin:2.2.0",
                    "default:kotlin:2.2.0",
                ),
                repository.mutationCalls,
            )
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(
                listOf(
                    OperationStepStatus.Failed,
                    OperationStepStatus.Succeeded,
                    OperationStepStatus.Skipped,
                    OperationStepStatus.Succeeded,
                ),
                ready.operationJournal
                    .single()
                    .steps
                    .map { it.status },
            )
            assertEquals(
                listOf(
                    BatchItemStatus.Failed,
                    BatchItemStatus.Succeeded,
                    BatchItemStatus.Skipped,
                    BatchItemStatus.Succeeded,
                ),
                ready.updateActivationProgress.map { it.status },
            )
            assertTrue(repository.installedCandidatesCalls >= 2)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun updateActivationStopsAndClearsBusyStateWhenLedgerCannotRecordAResult() {
        val repository =
            FakeSdkmanRepository(
                installedCandidate = remoteCandidate("java", CandidateKind.Jdk),
            )
        val operationStore = FailingOperationStore(failOnSaveCalls = setOf(3))
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                operationStore = operationStore,
            )
        try {
            viewModel.scanLocalOnly()
            assertEquals(
                listOf("java"),
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                    .localOnlyScanProgress
                    ?.failures
                    ?.map { it.candidate },
            )
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", true)),
                )

            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(listOf("install:gradle:8.14"), repository.mutationCalls)
            assertTrue(!ready.isRefreshing)
            assertEquals(OperationStatus.Interrupted, ready.operationJournal.single().status)
            // Persistence uncertainty must not erase a known execution receipt in memory.
            assertEquals(
                OperationStepStatus.Succeeded,
                ready.operationJournal
                    .single()
                    .steps
                    .first()
                    .status,
            )
            assertTrue(ready.errorMessage.orEmpty().contains("execution stopped"))
            assertEquals(null, ready.localOnlyScanProgress)
            val installedCallsAfterAbort = repository.installedCandidatesCalls
            viewModel.retryFailedLocalOnlyReads()
            assertEquals(installedCallsAfterAbort, repository.installedCandidatesCalls)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun batchMutationInvalidatesFailedLocalOnlyRetrySnapshot() {
        val java = remoteCandidate("java", CandidateKind.Jdk)
        val repository = FakeSdkmanRepository(installedCandidate = java)
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.scanLocalOnly()
            val failedAudit = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(listOf("java"), failedAudit.localOnlyScanProgress?.failures?.map { it.candidate })

            viewModel.requestTransaction(
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("java", "21-tem", false)),
                ),
            )
            viewModel.confirmTransaction()
            val callsAfterMutation = repository.installedCandidatesCalls

            val updated = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(null, updated.localOnlyScanProgress)
            viewModel.retryFailedLocalOnlyReads()
            assertEquals(callsAfterMutation, repository.installedCandidatesCalls)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun stableSwitchOnlyPlanWorksOfflineButMissingInstallUsesOnlinePreflight() {
        val repository =
            FakeSdkmanRepository(
                connectivity = testConnectivity(ConnectivityOutcome.Service),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            val connectivityCallsAfterLoad = repository.connectivityCalls
            val switchOnly =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", false)),
                )

            viewModel.requestTransaction(switchOnly)
            assertEquals(switchOnly, assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction)
            assertEquals(connectivityCallsAfterLoad, repository.connectivityCalls)
            viewModel.dismissTransaction()

            viewModel.requestTransaction(
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("kotlin", "2.2.0", true)),
                ),
            )
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(null, ready.pendingTransaction)
            assertTrue(ready.errorMessage.orEmpty().contains("offline"))
            assertEquals(connectivityCallsAfterLoad + 1, repository.connectivityCalls)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun batchUninstallRunsTargetsSequentiallyAndRetainsPerItemResults() {
        val repository = FakeSdkmanRepository()
        val viewModel = ZephyrViewModel(repository, testScope())
        val transaction =
            SdkmanTransaction.BatchUninstall(
                listOf(
                    UninstallTarget("gradle", "8.10"),
                    UninstallTarget("kotlin", "2.1.0"),
                ),
            )
        try {
            viewModel.requestTransaction(transaction)
            viewModel.confirmTransaction()

            assertEquals(
                listOf("uninstall:gradle:8.10", "uninstall:kotlin:2.1.0"),
                repository.mutationCalls,
            )
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(
                listOf(BatchItemStatus.Succeeded, BatchItemStatus.Succeeded),
                ready.batchUninstallProgress.map { it.status },
            )
            assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun exportsTheCompletedSessionJournal() {
        val repository = FakeSdkmanRepository()
        val exporter = FakeOperationJournalExporter()
        var now = 1_000L
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                journalExporter = exporter,
                clock = { now++ },
            )
        try {
            viewModel.requestTransaction(SdkmanTransaction.SetDefault("java", "21.0.5-tem"))
            viewModel.confirmTransaction()
            viewModel.exportJournal()

            val exported = exporter.exported.single()
            assertEquals(OperationStatus.Succeeded, exported.single().status)
            assertEquals(1_000L, exported.single().startedAtEpochMillis)
            assertTrue(requireNotNull(exported.single().completedAtEpochMillis) > exported.single().startedAtEpochMillis)
            assertEquals(
                "Exported 1 journal entries to /tmp/zephyr-journal.csv.",
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).lastOutcome,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun exportsCurrentStateAsADiagnosticsSnapshot() {
        val exporter = FakeDiagnosticsExporter()
        val viewModel =
            ZephyrViewModel(
                repository = FakeSdkmanRepository(),
                dispatcher = testScope(),
                diagnosticsExporter = exporter,
                clock = { 1_234L },
            )
        try {
            viewModel.exportDiagnostics()

            val snapshot = exporter.exported.single()
            assertEquals(1_234L, snapshot.generatedAtEpochMillis)
            assertEquals("SDKMAN 5", snapshot.sdkmanStatus.cliVersion)
            assertEquals(ConnectivityState.Online, snapshot.connectivityStatus.state)
            assertEquals(1, snapshot.integrityChecks.size)
            assertEquals(
                "Exported a redacted support bundle to /tmp/zephyr-support.txt.",
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).lastOutcome,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun failedMutationIsRetainedInTheJournal() {
        val repository =
            FakeSdkmanRepository(
                installOutcome = CommandOutcome(false, "Download unavailable"),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21.0.5-tem"))
            viewModel.confirmTransaction()

            val entry = assertIs<ZephyrUiState.Ready>(viewModel.state.value).operationJournal.single()
            assertEquals(OperationStatus.Failed, entry.status)
            assertEquals("Download unavailable", entry.outcome)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun cleanupRetryIncludesOnlyVersionsStillVerifiedAsLocalOnly() {
        val installed =
            remoteCandidate("java", CandidateKind.Jdk).copy(
                installedVersions =
                    listOf(
                        CandidateVersion("17.0.1-tem", true, false, false),
                    ),
                hasLocalOnlyVersions = true,
                localOnlyVersionCount = 1,
                localOnlyVersions = listOf("17.0.1-tem"),
                remoteEvidence = RemoteEvidenceState.LiveComplete,
            )
        val viewModel =
            ZephyrViewModel(
                FakeSdkmanRepository(
                    installedCandidate = installed,
                    remoteDetail = installed,
                ),
                testScope(),
            )
        try {
            viewModel.scanLocalOnly()

            viewModel.retryTransaction(
                SdkmanTransaction.CleanLocalOnly(
                    "java",
                    listOf("17.0.1-tem", "19.0.2-tem"),
                ),
            )

            val retry =
                assertIs<SdkmanTransaction.CleanLocalOnly>(
                    assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction,
                )
            assertEquals(listOf("17.0.1-tem"), retry.versions)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun reconcilesInterruptedTasksAndReviewsOnlyRemainingSteps() {
        val transaction =
            SdkmanTransaction.BatchInstall(
                listOf(
                    InstallTarget("java", "21.0.5-tem"),
                    InstallTarget("gradle", "9.1.0"),
                ),
            )
        val stored =
            OperationJournalEntry(
                id = 72,
                transaction = transaction,
                startedAtEpochMillis = 100,
                status = OperationStatus.Running,
                steps =
                    transaction.commands.mapIndexed { index, command ->
                        OperationStep(
                            index = index,
                            command = command,
                            status = if (index == 0) OperationStepStatus.Succeeded else OperationStepStatus.Running,
                        )
                    },
            )
        val store = InMemoryOperationStore(listOf(stored))
        val remaining = transaction.commands[1]
        val repository =
            FakeSdkmanRepository(
                commandSatisfaction = mapOf(remaining to CommandSatisfaction.Unsatisfied),
            )
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                operationStore = store,
            )
        try {
            val interrupted = assertIs<ZephyrUiState.Ready>(viewModel.state.value).operationJournal.single()
            assertEquals(OperationStatus.Interrupted, interrupted.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Interrupted),
                interrupted.steps.map { it.status },
            )
            assertEquals(
                listOf(BatchItemStatus.Succeeded, BatchItemStatus.Interrupted),
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).batchInstallProgress.map { it.status },
            )

            viewModel.requestResumeOperation(interrupted.id)

            val pending =
                assertIs<SdkmanTransaction.BatchInstall>(
                    assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction,
                )
            assertEquals(listOf(InstallTarget("gradle", "9.1.0")), pending.targets)
            assertTrue(store.saved.any { entries -> entries.single().status == OperationStatus.Interrupted })
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun indeterminateInterruptedStepsAreNeverAddedToResumePlan() {
        val transaction = SdkmanTransaction.Install("java", "21.0.5-tem")
        val stored =
            OperationJournalEntry(
                id = 73,
                transaction = transaction,
                startedAtEpochMillis = 100,
                status = OperationStatus.Running,
                steps =
                    listOf(
                        OperationStep(0, transaction.commands.single(), OperationStepStatus.Running),
                    ),
            )
        val store = InMemoryOperationStore(listOf(stored))
        val repository =
            FakeSdkmanRepository(
                commandSatisfaction =
                    mapOf(
                        transaction.commands.single() to CommandSatisfaction.Indeterminate,
                    ),
            )
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                operationStore = store,
            )
        try {
            val interrupted = assertIs<ZephyrUiState.Ready>(viewModel.state.value).operationJournal.single()
            assertEquals(OperationStepStatus.Indeterminate, interrupted.steps.single().status)

            viewModel.requestResumeOperation(interrupted.id)

            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(null, ready.pendingTransaction)
            assertTrue(ready.lastOutcome.orEmpty().contains("Could not verify"))
            assertTrue(repository.mutationCalls.isEmpty())
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun verifyingIndeterminateOnlyTaskCanConfirmSuccessWithoutReplayingMutation() =
        runTest {
            val transaction = SdkmanTransaction.Uninstall("gradle", "8.10")
            val stored =
                OperationJournalEntry(
                    id = 74,
                    transaction = transaction,
                    startedAtEpochMillis = 100,
                    status = OperationStatus.Indeterminate,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Indeterminate)),
                )
            val satisfactionStarted = CompletableDeferred<Unit>()
            val satisfactionGate = CompletableDeferred<Unit>()
            val store = InMemoryOperationStore(listOf(stored))
            val repository =
                FakeSdkmanRepository(satisfactionReader = {
                    satisfactionStarted.complete(Unit)
                    satisfactionGate.await()
                    CommandSatisfaction.Satisfied
                })
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            runCurrent()
            try {
                assertEquals(
                    OperationStatus.Indeterminate,
                    assertIs<ZephyrUiState.Ready>(viewModel.state.value).operationJournal.single().status,
                )
                viewModel.requestResumeOperation(stored.id)
                runCurrent()
                satisfactionStarted.await()
                assertTrue(repository.mutationCalls.isEmpty())
                satisfactionGate.complete(Unit)
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
                assertEquals(
                    OperationStepStatus.Succeeded,
                    ready.operationJournal
                        .single()
                        .steps
                        .single()
                        .status,
                )
                assertEquals(OperationStatus.Succeeded, store.load().single().status)
                assertEquals(null, ready.pendingTransaction)
                assertTrue(repository.mutationCalls.isEmpty())
            } finally {
                satisfactionGate.complete(Unit)
                viewModel.close()
                runCurrent()
            }
        }

    @Test
    fun retainsConsecutiveOperationActivityInOrder() {
        val repository = FakeSdkmanRepository()
        var now = 10L
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                clock = { now++ },
            )
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21.0.5-tem"))
            viewModel.confirmTransaction()
            viewModel.requestTransaction(SdkmanTransaction.Uninstall("java", "17.0.1-tem"))
            viewModel.confirmTransaction()

            val events = assertIs<ZephyrUiState.Ready>(viewModel.state.value).activityEvents
            assertEquals(listOf("Uninstalled", "Installed"), events.map { it.message })
            assertTrue(events.zipWithNext().all { (newer, older) -> newer.id > older.id })
            assertTrue(events.none { it.acknowledged })
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun protectionChangesAreReflectedInReadyState() {
        val viewModel = ZephyrViewModel(FakeSdkmanRepository(), testScope())
        val protected = ProtectedVersion("java", "21.0.5-tem")
        try {
            viewModel.setVersionProtected(protected.candidate, protected.version, true)

            assertTrue(protected in assertIs<ZephyrUiState.Ready>(viewModel.state.value).protectedVersions)

            viewModel.setVersionProtected(protected.candidate, protected.version, false)

            assertFalse(protected in assertIs<ZephyrUiState.Ready>(viewModel.state.value).protectedVersions)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun protectionToggleDuringALiveTaskReportsThatNothingChanged() =
        runTest {
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.install("java", "21-tem")
                runCurrent()
                installStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds.isNotEmpty())

                vm.setVersionProtected("java", "17", true)
                runCurrent()

                val refused = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(
                    refused.errorMessage.orEmpty().contains("protection for java 17 was not changed"),
                    "A refused protection toggle must explain itself, got: ${refused.errorMessage}",
                )
                assertEquals(0, repository.setVersionProtectedCalls)
                assertTrue(refused.protectedVersions.isEmpty())
            } finally {
                installGate.complete(Unit)
                runCurrent()
                vm.close()
            }
        }

    @Test
    fun protectionToggleWhileARefreshOwnsTheOperationMutexReportsThatNothingChanged() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(refreshStarted = refreshStarted, refreshGate = refreshGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshInstalled()
                runCurrent()
                refreshStarted.await()

                vm.setVersionProtected("gradle", "8.14", false)
                runCurrent()

                assertTrue(
                    assertIs<ZephyrUiState.Ready>(vm.state.value)
                        .errorMessage
                        .orEmpty()
                        .contains("protection for gradle 8.14 was not changed"),
                )
                assertEquals(0, repository.setVersionProtectedCalls)
            } finally {
                refreshGate.complete(Unit)
                runCurrent()
                vm.close()
            }
        }

    @Test
    fun reviewingAnotherTaskWhileOneRunsIsRefusedImmediatelyWithoutReconciliation() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val interrupted =
                OperationJournalEntry(
                    id = 61L,
                    transaction = transaction,
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Interrupted)),
                )
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    installStarted = installStarted,
                    installGate = installGate,
                    commandSatisfaction = mapOf(transaction.commands.single() to CommandSatisfaction.Unsatisfied),
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                )
            runCurrent()
            try {
                vm.install("java", "21-tem")
                runCurrent()
                installStarted.await()
                val liveIds = assertIs<ZephyrUiState.Ready>(vm.state.value).liveOperationIds
                assertTrue(liveIds.isNotEmpty())
                assertFalse(interrupted.id in liveIds)

                vm.requestResumeOperation(interrupted.id)

                assertEquals(
                    "Wait for the running task to finish before reviewing another task.",
                    assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage,
                    "The refusal must be published synchronously instead of after the live task finishes",
                )
                installGate.complete(Unit)
                runCurrent()

                assertEquals(0, repository.commandSatisfactionCalls)
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).pendingTransaction)
            } finally {
                installGate.complete(Unit)
                runCurrent()
                vm.close()
            }
        }

    @Test
    fun submissionAdmissionIsBusyWithoutClaimingADiskImpactPreview() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                        this.entries = entries
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                val admission = assertNotNull(vm.install("gradle", "8.14"))
                runCurrent()
                saveStarted.await()
                assertFalse(admission.isCompleted, "Admission must still be pending")

                val admitting = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(admitting.transactionPreviewLoading)
                assertTrue(admitting.isRefreshing)
                assertEquals("Refreshing SDKMAN state", admitting.busyLabel())

                vm.scanLocalOnly()
                runCurrent()
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)

                saveGate.complete(Unit)
                runCurrent()
                assertIs<OperationAdmission.Accepted>(admission.await())
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).transactionPreviewLoading)
            } finally {
                saveGate.complete(Unit)
                runCurrent()
                vm.close()
            }
        }

    @Test
    fun offlinePreflightBlocksNetworkTransactionsButAllowsLocalOnes() {
        val repository =
            FakeSdkmanRepository(
                connectivity = testConnectivity(ConnectivityOutcome.Service),
            )
        val viewModel = ZephyrViewModel(repository, testScope())
        try {
            viewModel.requestTransaction(SdkmanTransaction.Install("java", "21.0.5-tem"))

            val offline = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertEquals(null, offline.pendingTransaction)
            assertTrue(offline.errorMessage.orEmpty().contains("offline"))
            assertTrue(repository.mutationCalls.isEmpty())

            viewModel.requestTransaction(SdkmanTransaction.Uninstall("java", "17.0.1-tem"))

            assertIs<SdkmanTransaction.Uninstall>(
                assertIs<ZephyrUiState.Ready>(viewModel.state.value).pendingTransaction,
            )
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun previewAdmissionRequiresTheSafeOnlineClassification() {
        ConnectivityOutcome.entries.forEach { outcome ->
            val repository = FakeSdkmanRepository(connectivity = testConnectivity(outcome))
            val viewModel = ZephyrViewModel(repository, testScope())
            try {
                viewModel.requestTransaction(SdkmanTransaction.Install("java", "21.0.5-tem"))

                val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertEquals(
                    outcome == ConnectivityOutcome.Online,
                    ready.pendingTransaction != null,
                    "Unexpected preview admission for $outcome",
                )
                assertTrue(repository.mutationCalls.isEmpty(), "Preflight must not mutate for $outcome")
            } finally {
                viewModel.close()
            }
        }
    }

    @Test
    fun olderConnectivityResultCannotOverwriteNewerDiagnostic() =
        runTest {
            val firstStarted = CompletableDeferred<Unit>()
            val firstGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    connectivityResponses =
                        listOf(
                            testConnectivity(ConnectivityOutcome.Service),
                            testConnectivity(ConnectivityOutcome.Online),
                        ),
                    firstConnectivityStarted = firstStarted,
                    firstConnectivityGate = firstGate,
                )
            val viewModel = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                firstStarted.await()

                viewModel.refreshConnectivity()
                runCurrent()
                firstGate.complete(Unit)
                runCurrent()

                assertEquals(2, repository.connectivityCalls)
                val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
                assertEquals(ConnectivityOutcome.Online, ready.connectivityStatus.diagnostic?.outcome)
            } finally {
                firstGate.complete(Unit)
                viewModel.close()
            }
        }

    @Test
    fun journaledConfirmationCannotBeDroppedByNavigationRead() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            val detailStarted = CompletableDeferred<Unit>()
            val detailGate = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load() = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                        this.entries = entries
                    }
                }
            val repository = FakeSdkmanRepository(detailStarted = detailStarted, detailGate = detailGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.10"))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                saveStarted.await()
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                // With exclusive ownership the read may queue; with independent reads it may start.
                saveGate.complete(Unit)
                runCurrent()
                assertEquals(listOf("uninstall:gradle:8.10"), repository.mutationCalls)
                assertEquals(OperationStatus.Succeeded, store.entries.single().status)
                detailGate.complete(Unit)
                runCurrent()
            } finally {
                detailGate.complete(Unit)
                saveGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun successfulMutationReceiptSurvivesGatedInventoryFailure() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    refreshStarted = refreshStarted,
                    refreshGate = refreshGate,
                    refreshFailure = IllegalStateException("inventory unavailable"),
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.10"))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                refreshStarted.await()
                refreshGate.complete(Unit)
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
                assertEquals("Uninstalled", ready.operationJournal.single().outcome)
                assertEquals(listOf("uninstall:gradle:8.10"), repository.mutationCalls)
                assertTrue(ready.errorMessage.orEmpty().contains("refresh", ignoreCase = true))
                assertEquals(null, ready.storageInventory)
                assertEquals(null, ready.localOnlyScanProgress)
            } finally {
                refreshGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun recoveryRejectsLiveOwnedBatchBeforeAnyReconciliationRead() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(installStarted = started, installGate = gate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(
                    SdkmanTransaction.BatchInstall(
                        listOf(
                            InstallTarget("gradle", "8.14"),
                            InstallTarget("kotlin", "2.2.0"),
                        ),
                    ),
                )
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                started.await()
                val id = assertIs<ZephyrUiState.Ready>(vm.state.value).operationJournal.single().id
                vm.requestResumeOperation(id)
                runCurrent()
                assertEquals(0, repository.commandSatisfactionCalls)
                gate.complete(Unit)
                runCurrent()
                val entry = assertIs<ZephyrUiState.Ready>(vm.state.value).operationJournal.single()
                assertEquals(OperationStatus.Succeeded, entry.status)
                assertTrue(entry.steps.all { it.status == OperationStepStatus.Succeeded })
            } finally {
                gate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun singleOperationsRetainIndeterminateReceipts() =
        runTest {
            val uncertain = CommandOutcome(false, "Could not verify", CommandOutcomeStatus.Indeterminate)
            listOf(
                SdkmanTransaction.Install("gradle", "8.10"),
                SdkmanTransaction.Uninstall("gradle", "8.10"),
                SdkmanTransaction.SetDefault("gradle", "8.10"),
            ).forEach { transaction ->
                val repository =
                    FakeSdkmanRepository(
                        installOutcome = uncertain,
                        uninstallOutcomes = mapOf("8.10" to uncertain),
                        defaultOutcome = uncertain,
                    )
                val store = InMemoryOperationStore()
                val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
                try {
                    runCurrent()
                    vm.requestTransaction(transaction)
                    runCurrent()
                    vm.confirmTransaction()
                    runCurrent()
                    val entry = store.load().single()
                    assertEquals(OperationStatus.Indeterminate, entry.status)
                    assertEquals(OperationStepStatus.Indeterminate, entry.steps.single().status)
                } finally {
                    vm.close()
                }
            }
        }

    @Test
    fun cleanupRetainsEachVerifiedRemovalReceipt() =
        runTest {
            val finding =
                remoteCandidate("gradle").copy(
                    installedVersions = listOf(CandidateVersion("8.10", true, false, false), CandidateVersion("8.11", true, false, false)),
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 2,
                    localOnlyVersions = listOf("8.10", "8.11"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val repository =
                FakeSdkmanRepository(
                    installedCandidate = finding,
                    remoteDetail = finding,
                    cleanupOutcomes =
                        mapOf(
                            "8.10" to CommandOutcome(true, "Removed first"),
                            "8.11" to CommandOutcome(false, "Second uncertain", CommandOutcomeStatus.Indeterminate),
                        ),
                )
            val store = InMemoryOperationStore()
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            try {
                runCurrent()
                vm.scanLocalOnly()
                runCurrent()
                vm.requestTransaction(SdkmanTransaction.CleanLocalOnly("gradle", listOf("8.10", "8.11")))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                val entry = store.load().single()
                assertEquals(listOf(OperationStepStatus.Succeeded, OperationStepStatus.Indeterminate), entry.steps.map { it.status })
                assertEquals(listOf("Removed first", "Second uncertain"), entry.steps.map { it.outcome })
                assertEquals(OperationStatus.Indeterminate, entry.status)
                assertEquals(listOf("clean:gradle:8.10", "clean:gradle:8.11"), repository.mutationCalls)
            } finally {
                vm.close()
            }
        }

    @Test
    fun returningToSameRouteDoesNotPublishObsoleteDetailRead() =
        runTest {
            val oldGate = CompletableDeferred<Unit>()
            val latestGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(detailReader = { candidate, call ->
                    if (call == 1) {
                        oldGate.await()
                        remoteCandidate(candidate).copy(description = "obsolete")
                    } else {
                        latestGate.await()
                        remoteCandidate(candidate).copy(description = "latest")
                    }
                })
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                vm.navigate(ZephyrRoute.SdkDetail("kotlin"))
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                oldGate.complete(Unit)
                runCurrent()
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate)
                latestGate.complete(Unit)
                runCurrent()
                assertEquals("latest", assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate?.description)
            } finally {
                oldGate.complete(Unit)
                latestGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun unreadableLedgerIsVisibleAndBlocksAdmissionWithoutSaving() =
        runTest {
            val store =
                object : OperationStore {
                    var saves = 0

                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt original")

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saves += 1
                    }
                }
            val repository = FakeSdkmanRepository()
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            try {
                runCurrent()
                vm.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.10"))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.errorMessage.orEmpty().contains("ledger", ignoreCase = true))
                assertTrue(repository.mutationCalls.isEmpty())
                assertEquals(0, store.saves)
            } finally {
                vm.close()
            }
        }

    @Test
    fun cancellingLiveWorkPersistsInterruptedOwnershipAndUncertainty() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(installStarted = started, installGate = gate)
            val store = InMemoryOperationStore()
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            try {
                runCurrent()
                vm.requestTransaction(
                    SdkmanTransaction.BatchInstall(
                        listOf(
                            InstallTarget("gradle", "8.14"),
                            InstallTarget("kotlin", "2.2.0"),
                        ),
                    ),
                )
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                started.await()
                vm.close()
                runCurrent()
                val entry = store.load().single()
                assertEquals(OperationStatus.Indeterminate, entry.status)
                assertEquals(OperationStepStatus.Indeterminate, entry.steps.first().status)
                assertEquals(OperationStepStatus.Pending, entry.steps.last().status)
                assertEquals(listOf("install:gradle:8.14"), repository.mutationCalls)
            } finally {
                gate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun shutdownAcknowledgementWaitsForInterruptedReceiptSave() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val executionGate = CompletableDeferred<Unit>()
            val receiptStarted = CompletableDeferred<Unit>()
            val receiptGate = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load() = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (entries.any { it.status == OperationStatus.Indeterminate }) {
                            receiptStarted.complete(Unit)
                            receiptGate.await()
                        }
                        this.entries = entries
                    }
                }
            val repository = FakeSdkmanRepository(installStarted = started, installGate = executionGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler), operationStore = store)
            try {
                runCurrent()
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val admission = requireNotNull(vm.confirmTransaction())
                runCurrent()
                started.await()
                assertIs<OperationAdmission.Accepted>(admission.await())
                val shutdown = async { vm.shutdownAndJoin() }
                runCurrent()
                receiptStarted.await()
                assertFalse(shutdown.isCompleted)
                assertEquals(OperationStatus.Running, store.entries.single().status)
                receiptGate.complete(Unit)
                runCurrent()
                assertTrue(shutdown.await())
                assertEquals(OperationStatus.Indeterminate, store.entries.single().status)
                assertEquals(
                    OperationStepStatus.Indeterminate,
                    store.entries
                        .single()
                        .steps
                        .single()
                        .status,
                )
            } finally {
                executionGate.complete(Unit)
                receiptGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun coordinatorQueuesAdmissionAndExplicitlyRejectsQueuedWorkOnShutdown() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(installGate = gate)
            val store = InMemoryOperationStore()
            val coordinator = OperationCoordinator(repository, store, StandardTestDispatcher(testScheduler), { 1L })
            coordinator.initialize()
            val first = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(first.await())
            val second = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertFalse(second.isCompleted)
            val shutdown = async { coordinator.shutdownAndJoin() }
            runCurrent()
            assertTrue(shutdown.await())
            assertIs<OperationAdmission.Rejected>(second.await())
            assertEquals(listOf("install:gradle:8.14"), repository.mutationCalls)
            assertEquals(OperationStatus.Indeterminate, store.load().single().status)
        }

    @Test
    fun recoveryEvidenceAndExecutionWritesAreSerialized() =
        runTest {
            val evidenceStarted = CompletableDeferred<Unit>()
            val evidenceGate = CompletableDeferred<Unit>()
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val interrupted = OperationJournalEntry(72, transaction, 1, status = OperationStatus.Interrupted)
            val repository =
                FakeSdkmanRepository(satisfactionReader = {
                    evidenceStarted.complete(Unit)
                    evidenceGate.await()
                    CommandSatisfaction.Unsatisfied
                })
            val store = InMemoryOperationStore(listOf(interrupted))
            val coordinator = OperationCoordinator(repository, store, StandardTestDispatcher(testScheduler), { 2L })
            coordinator.initialize()
            val review = async { coordinator.reviewRemaining(72) }
            runCurrent()
            evidenceStarted.await()
            val admission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertFalse(admission.isCompleted)
            assertTrue(repository.mutationCalls.isEmpty())
            evidenceGate.complete(Unit)
            runCurrent()
            assertIs<OperationReview.Reviewed>(review.await())
            assertIs<OperationAdmission.Accepted>(admission.await())
            val saved = store.load()
            assertEquals(OperationStatus.Succeeded, saved.first().status)
            assertEquals(OperationStatus.Interrupted, saved.last().status)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun shutdownDoesNotRewriteKnownSuccessWhileTerminalSaveSuspends() =
        runTest {
            val terminalStarted = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()
                    var terminalAttempts = 0

                    override suspend fun load() = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (entries.any { it.status == OperationStatus.Succeeded }) {
                            terminalAttempts += 1
                            if (terminalAttempts == 1) {
                                terminalStarted.complete(Unit)
                                CompletableDeferred<Unit>().await()
                            }
                        }
                        this.entries = entries
                    }
                }
            val coordinator = OperationCoordinator(FakeSdkmanRepository(), store, StandardTestDispatcher(testScheduler), { 1L })
            coordinator.initialize()
            val admission = coordinator.submit(SdkmanTransaction.Uninstall("gradle", "8.10"))
            runCurrent()
            terminalStarted.await()
            assertIs<OperationAdmission.Accepted>(admission.await())
            val shutdown = async { coordinator.shutdownAndJoin() }
            runCurrent()
            assertTrue(shutdown.await())
            assertEquals(OperationStatus.Succeeded, store.entries.single().status)
            assertEquals(
                OperationStepStatus.Succeeded,
                store.entries
                    .single()
                    .steps
                    .single()
                    .status,
            )
        }

    @Test
    fun latestRouteReadDoesNotWaitForObsoleteSuspendedDetail() =
        runTest {
            val obsoleteGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(detailReader = { candidate, _ ->
                    if (candidate == "gradle") obsoleteGate.await()
                    remoteCandidate(candidate)
                })
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                vm.navigate(ZephyrRoute.SdkDetail("kotlin"))
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals("kotlin", ready.selectedCandidate?.name)
                assertEquals(null, ready.detailLoadingCandidate)
            } finally {
                vm.close()
                obsoleteGate.complete(Unit)
            }
        }

    @Test
    fun mutationDetailRefreshCannotPublishCandidateAIntoFailedRouteB() =
        runTest {
            val refreshGate = CompletableDeferred<Unit>()
            val refreshStarted = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(detailReader = { candidate, call ->
                    if (call == 2) {
                        refreshStarted.complete(Unit)
                        refreshGate.await()
                    }
                    if (candidate == "kotlin") error("B unavailable")
                    remoteCandidate(candidate)
                })
            val store = InMemoryOperationStore()
            val vm =
                ZephyrViewModel(
                    repository,
                    StandardTestDispatcher(testScheduler),
                    operationStore = store,
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                vm.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.10"))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()
                refreshStarted.await()
                vm.navigate(ZephyrRoute.SdkDetail("kotlin"))
                runCurrent()
                refreshGate.complete(Unit)
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.SdkDetail("kotlin"), ready.route)
                assertEquals(null, ready.selectedCandidate)
                assertTrue(ready.errorMessage.orEmpty().contains("B unavailable"))
                assertEquals(OperationStatus.Succeeded, store.load().single().status)
            } finally {
                refreshGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun shutdownReportsUnacknowledgedReceiptInsteadOfClaimingSuccess() =
        runTest {
            val executionGate = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load() = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (entries.any { it.status == OperationStatus.Indeterminate }) CompletableDeferred<Unit>().await()
                        this.entries = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    FakeSdkmanRepository(installGate = executionGate),
                    store,
                    StandardTestDispatcher(testScheduler),
                    { 1L },
                    receiptTimeoutMillis = 50L,
                )
            coordinator.initialize()
            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())
            val shutdown = async { coordinator.shutdownAndJoin(timeoutMillis = 100L) }
            advanceUntilIdle()
            assertFalse(shutdown.await())
            assertTrue(
                coordinator.state.value.ledgerFailure
                    .orEmpty()
                    .contains("timed out"),
            )
            assertEquals(
                OperationStatus.Indeterminate,
                coordinator.state.value.entries
                    .single()
                    .status,
            )
            // The last durable running plan remains complete for startup verification.
            assertEquals(OperationStatus.Running, store.entries.single().status)
            assertEquals(SdkmanTransaction.Install("gradle", "8.14"), store.entries.single().transaction)
        }

    @Test
    fun cancellationDuringStepAdmissionDoesNotInventAnExternalOutcome() =
        runTest {
            val stepSaveStarted = CompletableDeferred<Unit>()
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()
                    var saves = 0

                    override suspend fun load() = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saves += 1
                        if (saves == 2) {
                            stepSaveStarted.complete(Unit)
                            CompletableDeferred<Unit>().await()
                        }
                        this.entries = entries
                    }
                }
            val repository = FakeSdkmanRepository()
            val coordinator = OperationCoordinator(repository, store, StandardTestDispatcher(testScheduler), { 1L })
            coordinator.initialize()
            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            stepSaveStarted.await()
            assertIs<OperationAdmission.Accepted>(admission.await())
            val shutdown = async { coordinator.shutdownAndJoin() }
            runCurrent()
            assertTrue(shutdown.await())
            assertTrue(repository.mutationCalls.isEmpty())
            assertEquals(OperationStatus.Interrupted, store.entries.single().status)
            assertEquals(
                OperationStepStatus.Interrupted,
                store.entries
                    .single()
                    .steps
                    .single()
                    .status,
            )
        }

    @Test
    fun dismissingTransactionDuringPreviewCancelsJobAndFencesStaleResult() =
        runTest {
            val estimateStarted = CompletableDeferred<Unit>()
            val estimateGate = CompletableDeferred<Unit>()
            var estimateCancelled = false
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        estimateStarted.complete(Unit)
                        try {
                            estimateGate.await()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            estimateCancelled = true
                            throw cancelled
                        }
                        return fake.estimateDiskImpact(transaction)
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                estimateStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).transactionPreviewLoading)

                vm.dismissTransaction()
                runCurrent()
                estimateGate.complete(Unit)
                runCurrent()

                assertTrue(estimateCancelled)
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(ready.transactionPreviewLoading)
                assertEquals(null, ready.pendingTransaction)
                assertEquals(null, ready.pendingTransactionDiskImpact)
            } finally {
                estimateGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun repeatedConfirmTransactionSubmitsOnlyOnce() =
        runTest {
            val installGate = CompletableDeferred<Unit>()
            val repository = FakeSdkmanRepository(installGate = installGate)
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val first = vm.confirmTransaction()
                val second = vm.confirmTransaction()
                assertTrue(first != null)
                assertEquals(null, second)
                installGate.complete(Unit)
                runCurrent()
                assertEquals(listOf("install:gradle:8.14"), repository.mutationCalls)
            } finally {
                installGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun journalAndDiagnosticsExportsAreAtomicallySingleFlight() =
        runTest {
            val journalGate = CompletableDeferred<Unit>()
            val diagnosticsGate = CompletableDeferred<Unit>()
            var journalExportCalls = 0
            var diagnosticsExportCalls = 0
            val journalExporter =
                object : OperationJournalExporter {
                    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult {
                        journalExportCalls++
                        journalGate.await()
                        return JournalExportResult("/tmp/journal.csv", entries.size)
                    }
                }
            val diagnosticsExporter =
                object : DiagnosticsExporter {
                    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult {
                        diagnosticsExportCalls++
                        diagnosticsGate.await()
                        return SupportBundleExportResult("/tmp/support.txt")
                    }
                }
            val entry = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "8.14"), 1L, 2L, OperationStatus.Succeeded, "Done")
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    journalExporter = journalExporter,
                    diagnosticsExporter = diagnosticsExporter,
                    operationStore = InMemoryOperationStore(listOf(entry)),
                )
            runCurrent()
            try {
                vm.exportJournal()
                vm.exportJournal()
                vm.exportDiagnostics()
                vm.exportDiagnostics()
                runCurrent()

                val inFlight = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(inFlight.journalExportInProgress)
                assertTrue(inFlight.diagnosticsExportInProgress)
                assertEquals(1, journalExportCalls)
                assertEquals(1, diagnosticsExportCalls)

                journalGate.complete(Unit)
                diagnosticsGate.complete(Unit)
                runCurrent()

                val completed = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(completed.journalExportInProgress)
                assertFalse(completed.diagnosticsExportInProgress)
            } finally {
                journalGate.complete(Unit)
                diagnosticsGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun cancellingDetailRetryAlwaysClearsReadRetryStatus() =
        runTest {
            val retryStarted = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    detailReader = { _, attempt ->
                        if (attempt == 1) {
                            retryStarted.complete(Unit)
                            error("temporary detail failure")
                        }
                        awaitCancellation()
                    },
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = listOf(10_000L),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                retryStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).readRetryStatus != null)

                vm.navigate(ZephyrRoute.Overview)
                runCurrent()
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).readRetryStatus)
            } finally {
                vm.close()
            }
        }

    @Test
    fun unreadableActivityLedgerIsNeverOverwrittenAndShutdownDrainsReadableSaves() =
        runTest {
            var saveCalls = 0
            val failingActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = error("corrupt activity file")

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveCalls++
                    }
                }
            val failingVm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = failingActivityStore,
                )
            try {
                runCurrent()
                failingVm.clearMessages()
                runCurrent()
                assertEquals(0, saveCalls)
                assertTrue(failingVm.shutdownAndJoin())
            } finally {
                failingVm.close()
            }

            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            var savedEvents: List<ActivityEvent>? = null
            val slowActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial"))

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                        savedEvents = events
                    }
                }
            val drainVm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = slowActivityStore,
                )
            try {
                runCurrent()
                drainVm.dismissActivity(1L)
                runCurrent()
                saveStarted.await()
                val shutdown = async { drainVm.shutdownAndJoin() }
                runCurrent()
                assertFalse(shutdown.isCompleted)
                saveGate.complete(Unit)
                runCurrent()
                assertTrue(shutdown.await())
                assertTrue(savedEvents?.single()?.acknowledged == true)
            } finally {
                saveGate.complete(Unit)
                drainVm.close()
            }
        }

    @Test
    fun initialLoadFallbackUsesOverviewRouteAndPreservesLedgerFailure() =
        runTest {
            var installedCalls = 0
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> {
                        installedCalls++
                        if (installedCalls == 1) error("initial scan failed")
                        return emptyList()
                    }
                }
            val unreadableOperations =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = unreadableOperations,
                )
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.Overview, ready.route)
                val ledgerError = requireNotNull(ready.operationLedgerError)
                assertTrue(ledgerError.contains("corrupt ledger"))
                assertTrue(ready.errorMessage.orEmpty().contains(ledgerError))
                assertTrue(ready.errorMessage.orEmpty().contains("initial scan failed"))
            } finally {
                vm.close()
            }
        }

    @Test
    fun retryOperationLedgerSaveUnblocksNewTasksWithoutRestart() =
        runTest {
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = FailingOperationStore(failOnSaveCalls = setOf(1)),
                )
            runCurrent()
            try {
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).operationLedgerRetryAvailable)
                val rejected = requireNotNull(vm.install("gradle", "8.14"))
                runCurrent()
                assertIs<OperationAdmission.Rejected>(rejected.await())
                val blocked = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(blocked.operationLedgerError.orEmpty().contains("ledger unavailable"))
                assertTrue(blocked.operationLedgerRetryAvailable)

                vm.retryOperationLedgerSave()
                runCurrent()

                val recovered = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, recovered.operationLedgerError)
                assertFalse(recovered.operationLedgerRetryAvailable)
                assertEquals(null, recovered.errorMessage)
                assertEquals("Task ledger saved. New tasks can start again.", recovered.lastOutcome)
                val accepted = requireNotNull(vm.install("gradle", "8.14"))
                runCurrent()
                assertIs<OperationAdmission.Accepted>(accepted.await())
            } finally {
                vm.close()
            }
        }

    @Test
    fun startupLoadFailureNeverOffersInSessionLedgerRetry() =
        runTest {
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore =
                        object : OperationStore {
                            override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                            override suspend fun save(entries: List<OperationJournalEntry>) = error("must not overwrite evidence")
                        },
                )
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.operationLedgerError.orEmpty().contains("corrupt ledger"))
                assertFalse(ready.operationLedgerRetryAvailable)

                vm.retryOperationLedgerSave()
                runCurrent()

                val stillBlocked = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ready.operationLedgerError, stillBlocked.operationLedgerError)
                assertEquals(ready.operationLedgerError, stillBlocked.errorMessage)
                assertFalse(stillBlocked.operationLedgerRetryAvailable)
            } finally {
                vm.close()
            }
        }

    @Test
    fun rejectedScheduledMetadataRefreshDoesNotMislabelManualRefresh() =
        runTest {
            val store = FailingOperationStore(failOnSaveCalls = setOf(1))
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                vm.refreshMetadataIfIdle()
                runCurrent()
                assertTrue(vm.retryOperationPersistence())
                runCurrent()
                vm.refreshMetadata()
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals("Metadata refreshed Loaded 0 packages.", ready.lastOutcome)
            } finally {
                vm.close()
            }
        }

    @Test
    fun requestResumeOperationReportsUnexpectedFailuresToUi() =
        runTest {
            val interrupted =
                OperationJournalEntry(
                    id = 9L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val repository =
                FakeSdkmanRepository(
                    satisfactionReader = { error("evidence crash") },
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                )
            runCurrent()
            try {
                vm.requestResumeOperation(9L)
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(
                    ready.errorMessage.orEmpty().contains("evidence crash") ||
                        ready.lastOutcome != null,
                )
            } finally {
                vm.close()
            }
        }

    @Test
    fun sparseJournalStepsDoNotCrashBatchProgressPublication() =
        runTest {
            val transaction =
                SdkmanTransaction.BatchInstall(
                    listOf(
                        InstallTarget("gradle", "8.14"),
                        InstallTarget("kotlin", "2.2.0"),
                    ),
                )
            assertFailsWith<IllegalArgumentException> {
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 1L,
                    completedAtEpochMillis = 2L,
                    status = OperationStatus.Failed,
                    outcome = "Partial",
                    steps =
                        listOf(
                            OperationStep(
                                index = 1,
                                command = transaction.commands[1],
                                status = OperationStepStatus.Succeeded,
                                outcome = "Installed kotlin",
                            ),
                        ),
                )
            }
            val partialEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 1L,
                    completedAtEpochMillis = 2L,
                    status = OperationStatus.Failed,
                    outcome = "Partial",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = transaction.commands[0],
                                status = OperationStepStatus.Pending,
                            ),
                            OperationStep(
                                index = 1,
                                command = transaction.commands[1],
                                status = OperationStepStatus.Succeeded,
                                outcome = "Installed kotlin",
                            ),
                        ),
                )
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(partialEntry)),
                )
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(listOf(BatchItemStatus.Pending, BatchItemStatus.Succeeded), ready.batchInstallProgress.map { it.status })
                assertEquals(listOf(null, "Installed kotlin"), ready.batchInstallProgress.map { it.outcome })
            } finally {
                vm.close()
            }
        }

    @Test
    fun startupDegradesGracefullyWhenCliVersionAndCachedCatalogFail() =
        runTest {
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun cliVersion(): String = error("cli unreadable")

                    override suspend fun cachedCatalog(): CandidateMetadataCache = error("cache corrupt")
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, ready.sdkmanStatus.cliVersion)
                assertFalse(ready.catalogIsCached)
                assertTrue(ready.errorMessage.orEmpty().contains("cli unreadable"))
                assertTrue(ready.errorMessage.orEmpty().contains("cache corrupt"))
            } finally {
                vm.close()
            }
        }

    @Test
    fun startupFallbackTransitionsToReadyWhenInstalledCandidatesReadKeepsFailing() =
        runTest {
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> = error("Proxy keyring locked")
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.candidates.isEmpty())
                assertTrue(ready.errorMessage.orEmpty().contains("Proxy keyring locked"))
            } finally {
                vm.close()
            }
        }

    @Test
    fun shutdownAndJoinReturnsFalseOnActivityDrainTimeoutWithinSingleBudget() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val hungActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial"))

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = hungActivityStore,
                )
            try {
                runCurrent()
                vm.dismissActivity(1L)
                runCurrent()
                saveStarted.await()

                val startVirtualTime = testScheduler.currentTime
                val shutdown = async { vm.shutdownAndJoin(timeoutMillis = 100L) }
                advanceUntilIdle()
                assertFalse(shutdown.await())
                assertEquals(100L, testScheduler.currentTime - startVirtualTime)
            } finally {
                vm.close()
            }
        }

    @Test
    fun shutdownRetryPersistsNewestActivityWhoseSaveTheTimedOutAttemptCancelled() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            var savedEvents: List<ActivityEvent>? = null
            val gatedActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial"))

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                        savedEvents = events
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = gatedActivityStore,
                )
            try {
                runCurrent()
                vm.dismissActivity(1L)
                runCurrent()
                saveStarted.await()
                vm.install("gradle", "8.14")
                runCurrent()
                assertEquals("Installed", assertIs<ZephyrUiState.Ready>(vm.state.value).activityEvents.first().message)

                val timedOut = async { vm.shutdownAndJoin(timeoutMillis = 50L) }
                advanceUntilIdle()
                assertFalse(timedOut.await())
                assertEquals(null, savedEvents)

                saveGate.complete(Unit)
                assertTrue(vm.shutdownAndJoin())
                val saved = requireNotNull(savedEvents)
                assertEquals(listOf("Installed", "Initial"), saved.map { it.message })
                assertTrue(saved.single { it.id == 1L }.acknowledged)
            } finally {
                saveGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun shutdownReportsFailedActivitySaveAndRetryPersistsTheLatestEvents() =
        runTest {
            var storeAvailable = false
            var saveAttempts = 0
            var savedEvents: List<ActivityEvent>? = null
            val unavailableActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial"))

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveAttempts++
                        if (!storeAvailable) error("activity disk full")
                        savedEvents = events
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = unavailableActivityStore,
                )
            try {
                runCurrent()
                vm.dismissActivity(1L)
                runCurrent()
                assertEquals(1, saveAttempts)

                assertFalse(vm.shutdownAndJoin())
                assertEquals(2, saveAttempts, "The drain retries the unsaved snapshot once in the caller's coroutine")
                assertEquals(null, savedEvents)

                storeAvailable = true
                assertTrue(vm.shutdownAndJoin())
                assertTrue(requireNotNull(savedEvents).single().acknowledged)
                assertTrue(vm.shutdownAndJoin(), "A caught-up ledger stays drained without another save")
                assertEquals(3, saveAttempts)
            } finally {
                vm.close()
            }
        }

    @Test
    fun refreshAllWhileDetailReadIsSuspendedDoesNotDropReloadOrLeaveDetailLoadingStuck() =
        runTest {
            val detailStarted = CompletableDeferred<Unit>()
            var detailCancelled = false
            val repository =
                FakeSdkmanRepository(
                    detailReader = { _, _ ->
                        detailStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            detailCancelled = true
                        }
                    },
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                val initialLoads = repository.installedCandidatesCalls
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                detailStarted.await()
                assertEquals("gradle", assertIs<ZephyrUiState.Ready>(vm.state.value).detailLoadingCandidate)

                vm.refreshAll()
                runCurrent()

                assertTrue(detailCancelled)
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, ready.detailLoadingCandidate)
                assertEquals(ZephyrRoute.Overview, ready.route)
                assertTrue(repository.installedCandidatesCalls > initialLoads)
            } finally {
                vm.close()
            }
        }

    @Test
    fun failingDetailReadDuringLiveMutationPreservesIsRefreshing() =
        runTest {
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val repository =
                FakeSdkmanRepository(
                    installStarted = installStarted,
                    installGate = installGate,
                    detailReader = { _, _ -> error("detail read error") },
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.install("gradle", "8.14")
                runCurrent()
                installStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).isRefreshing)

                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()

                val duringMutation = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, duringMutation.detailLoadingCandidate)
                assertTrue(duringMutation.liveOperationIds.isNotEmpty())
                assertTrue(duringMutation.isRefreshing, "Detail read failure must not clear live mutation busy state")

                installGate.complete(Unit)
                runCurrent()
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).isRefreshing)
            } finally {
                installGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun staleStorageInventoryCannotPublishAfterMutationInvalidation() =
        runTest {
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val measured =
                StorageInventory(
                    versions =
                        listOf(
                            VersionStorage(
                                candidate = "gradle",
                                candidateDisplayName = "Gradle",
                                version = "8.10",
                                measurement = StorageMeasurement.Exact(1024L),
                                isDefault = false,
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    scannedAtEpochMillis = 50L,
                )
            val fake = FakeSdkmanRepository(storageInventory = measured)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        storageStarted.complete(Unit)
                        storageGate.await()
                        return measured
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshStorage()
                runCurrent()
                storageStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                vm.install("gradle", "8.14")
                runCurrent()
                assertEquals(OperationStatus.Succeeded, assertIs<ZephyrUiState.Ready>(vm.state.value).operationJournal.single().status)

                storageGate.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, ready.storageInventory)
                assertFalse(ready.storageScanInProgress)
            } finally {
                storageGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun refreshMetadataIfIdleSkipsWhenOperationLedgerHasError() =
        runTest {
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val repository = FakeSdkmanRepository()
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = unreadableStore,
                )
            runCurrent()
            try {
                val connectivityBefore = repository.connectivityCalls
                vm.refreshMetadataIfIdle()
                runCurrent()

                assertEquals(connectivityBefore, repository.connectivityCalls)
                assertEquals(0, repository.metadataRefreshCalls)
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.operationLedgerError.orEmpty().contains("corrupt ledger"))
                assertEquals(ready.operationLedgerError, ready.errorMessage)
            } finally {
                vm.close()
            }
        }

    @Test
    fun clearMessagesSkipsDiskPersistenceWhenNoActivityIsUnacknowledged() =
        runTest {
            var saveCalls = 0
            val activityStore =
                object : ActivityStore {
                    private var events = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Done", acknowledged = false))

                    override suspend fun load(): List<ActivityEvent> = events

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveCalls++
                        this.events = events
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = activityStore,
                )
            runCurrent()
            try {
                vm.clearMessages()
                runCurrent()
                assertEquals(1, saveCalls)

                vm.clearMessages()
                runCurrent()
                assertEquals(1, saveCalls)
            } finally {
                vm.close()
            }
        }

    @Test
    fun refreshAfterOperationUpdatesReceiptStatusBeforeFollowUpReadsAndGatesScheduledSuccessMessage() =
        runTest {
            val catalogFailRepo = FakeSdkmanRepository(catalogFailure = IllegalStateException("catalog unavailable"))
            val catalogFailVm = ZephyrViewModel(catalogFailRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                catalogFailVm.refreshMetadata()
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(catalogFailVm.state.value)
                assertEquals(CandidateMetadataStatus.Refreshed, ready.sdkmanStatus.metadataStatus)
                assertEquals("Candidate metadata refresh failed: catalog unavailable", ready.errorMessage)
            } finally {
                catalogFailVm.close()
            }

            val fake = FakeSdkmanRepository()
            val failedScheduledRepo =
                object : SdkmanRepository by fake {
                    override suspend fun refreshCandidateMetadata(): CommandOutcome = CommandOutcome(false, "Mirror down")
                }
            val failedScheduledVm = ZephyrViewModel(failedScheduledRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                failedScheduledVm.refreshMetadataIfIdle()
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(failedScheduledVm.state.value)
                assertEquals(CandidateMetadataStatus.Failed("Mirror down"), ready.sdkmanStatus.metadataStatus)
                assertFalse(ready.lastOutcome.orEmpty().contains("Scheduled metadata refresh completed"))
            } finally {
                failedScheduledVm.close()
            }

            val selfUpdateFake = FakeSdkmanRepository()
            var cliVersionCalls = 0
            val selfUpdateCliFailRepo =
                object : SdkmanRepository by selfUpdateFake {
                    override suspend fun cliVersion(): String {
                        cliVersionCalls++
                        if (cliVersionCalls > 1) error("version unreadable")
                        return "SDKMAN 5"
                    }

                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.Updated
                }
            val selfUpdateVm = ZephyrViewModel(selfUpdateCliFailRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                selfUpdateVm.checkSdkmanUpdates()
                runCurrent()
                val ready = assertIs<ZephyrUiState.Ready>(selfUpdateVm.state.value)
                assertEquals(SdkmanSelfUpdateStatus.Updated, ready.sdkmanStatus.selfUpdateStatus)
                assertTrue(ready.errorMessage.orEmpty().contains("version unreadable"))
            } finally {
                selfUpdateVm.close()
            }
        }

    @Test
    fun nullExceptionMessageNeverProducesFailedNullText() =
        runTest {
            val repository =
                FakeSdkmanRepository(
                    refreshFailure = RuntimeException(),
                    catalogFailure = RuntimeException(),
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.refreshInstalled()
                runCurrent()
                val refreshError = assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage.orEmpty()
                assertFalse(refreshError.contains("null"))
                assertTrue(refreshError.contains("unexpected error"))

                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                val catalogError = assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage.orEmpty()
                assertFalse(catalogError.contains("null"))
                assertTrue(catalogError.contains("unexpected error"))
            } finally {
                vm.close()
            }
        }

    @Test
    fun scheduledMetadataRefreshTrackerConsumesOnlyAdmittedOperationIdsOnce() {
        val tracker = ScheduledMetadataRefreshTracker()
        assertFalse(tracker.consume(1L))

        tracker.recordAdmitted(10L)
        assertFalse(tracker.consume(11L))
        assertTrue(tracker.consume(10L))
        assertFalse(tracker.consume(10L))
    }

    @Test
    fun preAdmissionRollbackDoesNotLatchIsRefreshingAndLedgerRecoveryClearsMatchingError() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            var failSave = true
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSave) {
                            saveStarted.complete(Unit)
                            saveGate.await()
                            error("disk full")
                        }
                        this.entries = entries
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                vm.install("gradle", "8.14")
                runCurrent()
                saveStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).isRefreshing)

                saveGate.complete(Unit)
                runCurrent()

                val failed = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(failed.isRefreshing, "Rollback after pre-admission failure must not latch isRefreshing")
                assertTrue(failed.liveOperationIds.isEmpty())
                assertTrue(failed.operationLedgerError.orEmpty().contains("disk full"))
                assertEquals(failed.operationLedgerError, failed.errorMessage)

                // Triggering a guarded review surfaces operationLedgerError as errorMessage; recovery clears both.
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val blocked = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(blocked.operationLedgerError, blocked.errorMessage)

                failSave = false
                assertTrue(vm.retryOperationPersistence())
                runCurrent()

                val recovered = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, recovered.operationLedgerError)
                assertEquals(null, recovered.errorMessage)
                assertFalse(recovered.isRefreshing)
            } finally {
                saveGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun interleavedRequestAndDismissTransactionFencesPreviewsAndHandlesPreDispatchCancellation() =
        runTest {
            val firstStarted = CompletableDeferred<Unit>()
            val firstGate = CompletableDeferred<Unit>()
            var firstCancelled = false
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        if (transaction == SdkmanTransaction.Install("gradle", "8.14")) {
                            firstStarted.complete(Unit)
                            try {
                                firstGate.await()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                firstCancelled = true
                                throw cancelled
                            }
                        }
                        return fake.estimateDiskImpact(transaction)
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                firstStarted.await()

                vm.dismissTransaction()
                vm.requestTransaction(SdkmanTransaction.Install("kotlin", "2.2.0"))
                runCurrent()

                assertTrue(firstCancelled)
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(ready.transactionPreviewLoading)
                assertEquals(SdkmanTransaction.Install("kotlin", "2.2.0"), ready.pendingTransaction)

                vm.dismissTransaction()
                vm.refreshAll()
                runCurrent()
                vm.requestTransaction(SdkmanTransaction.Install("maven", "3.9.9"))
                runCurrent()
                assertEquals(
                    SdkmanTransaction.Install("maven", "3.9.9"),
                    assertIs<ZephyrUiState.Ready>(vm.state.value).pendingTransaction,
                )

                vm.dismissTransaction()
                vm.close()
                vm.requestTransaction(SdkmanTransaction.Install("sbt", "1.10.0"))
                assertFalse(
                    assertIs<ZephyrUiState.Ready>(vm.state.value).transactionPreviewLoading,
                    "Pre-dispatch cancellation on a closed scope must not strand transactionPreviewLoading",
                )
            } finally {
                firstGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun shutdownCancelsInFlightReviewRemainingWhileDrainingActivityPersistence() =
        runTest {
            val reviewStarted = CompletableDeferred<Unit>()
            var reviewCancelled = false
            val activitySaveStarted = CompletableDeferred<Unit>()
            val activitySaveGate = CompletableDeferred<Unit>()
            var persistedEvents: List<ActivityEvent>? = null
            val interrupted =
                OperationJournalEntry(
                    id = 42L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val repository =
                FakeSdkmanRepository(
                    satisfactionReader = {
                        reviewStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            reviewCancelled = true
                        }
                    },
                )
            val activityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial"))

                    override suspend fun save(events: List<ActivityEvent>) {
                        activitySaveStarted.complete(Unit)
                        activitySaveGate.await()
                        persistedEvents = events
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                    activityStore = activityStore,
                )
            runCurrent()
            try {
                vm.requestResumeOperation(42L)
                runCurrent()
                reviewStarted.await()

                vm.dismissActivity(1L)
                runCurrent()
                activitySaveStarted.await()

                val shutdown = async { vm.shutdownAndJoin(timeoutMillis = 1_000L) }
                runCurrent()

                assertTrue(reviewCancelled, "Shutdown must cancel workScope so reviewRemaining releases lifecycle mutex")
                assertFalse(shutdown.isCompleted, "Shutdown must still wait for activityPersistScope to drain")

                activitySaveGate.complete(Unit)
                runCurrent()

                assertTrue(shutdown.await())
                assertTrue(persistedEvents?.single()?.acknowledged == true)
            } finally {
                activitySaveGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun invalidatedScanLocalOnlyCancelsAndReleasesOperationMutexPromptly() =
        runTest {
            val scanStarted = CompletableDeferred<Unit>()
            var scanCancelled = false
            val installed =
                remoteCandidate("gradle").copy(
                    installedVersions = listOf(CandidateVersion("8.10", true, false, false)),
                )
            val fake = FakeSdkmanRepository(installedCandidate = installed)
            var mutated = false
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> =
                        listOf(installed.copy(description = if (mutated) "post-mutation" else "pre-mutation"))

                    override suspend fun mergedCandidate(candidate: String): Candidate {
                        scanStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            scanCancelled = true
                        }
                    }

                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        mutated = true
                        return fake.install(candidate, version)
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.scanLocalOnly()
                runCurrent()
                scanStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanInProgress)

                vm.install("gradle", "8.14")
                runCurrent()

                assertTrue(scanCancelled, "Invalidated scanLocalOnly must be cancelled to release operationMutex")
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(ready.localOnlyScanInProgress)
                assertFalse(ready.isRefreshing)
                assertEquals("post-mutation", ready.candidates.single().description)
            } finally {
                vm.close()
            }
        }

    @Test
    fun staleStorageFailureAfterMutationDoesNotPublishErrorOrActivity() =
        runTest {
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        storageStarted.complete(Unit)
                        storageGate.await()
                        error("stale disk read failure")
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshStorage()
                runCurrent()
                storageStarted.await()

                vm.install("gradle", "8.14")
                runCurrent()
                storageGate.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(ready.storageScanInProgress)
                assertEquals(null, ready.errorMessage)
                assertEquals(listOf("Installed"), ready.activityEvents.map { it.message })
            } finally {
                storageGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun startupSurfacesProtectedVersionIntegrityAndActivityFailuresIncludingFallbackMerge() =
        runTest {
            val fake = FakeSdkmanRepository()
            val failingActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = error("activity file unreadable")

                    override suspend fun save(events: List<ActivityEvent>) = Unit
                }
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun protectedVersions(): Set<ProtectedVersion> = error("protected file corrupt")

                    override suspend fun integrityChecks(): List<IntegrityCheck> = error("integrity probe failed")
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = failingActivityStore,
                )
            runCurrent()
            try {
                val errorMessage = assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage.orEmpty()
                assertTrue(errorMessage.contains("protected file corrupt"))
                assertTrue(errorMessage.contains("integrity probe failed"))
                assertTrue(errorMessage.contains("activity file unreadable"))
            } finally {
                vm.close()
            }

            var installedCalls = 0
            val fallbackRepo =
                object : SdkmanRepository by repository {
                    override suspend fun installedCandidates(): List<Candidate> {
                        installedCalls++
                        if (installedCalls == 1) error("initial candidates failed")
                        return emptyList()
                    }
                }
            val fallbackVm =
                ZephyrViewModel(
                    repository = fallbackRepo,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = failingActivityStore,
                )
            runCurrent()
            try {
                val errorMessage = assertIs<ZephyrUiState.Ready>(fallbackVm.state.value).errorMessage.orEmpty()
                assertTrue(errorMessage.contains("initial candidates failed"))
                assertTrue(errorMessage.contains("protected file corrupt"))
                assertTrue(errorMessage.contains("integrity probe failed"))
                assertTrue(errorMessage.contains("activity file unreadable"))
            } finally {
                fallbackVm.close()
            }
        }

    @Test
    fun refreshAllSingleFlightIgnoresConcurrentReloadAndAllowsSubsequentReload() =
        runTest {
            val detectStarted = CompletableDeferred<Unit>()
            val detectGate = CompletableDeferred<Unit>()
            var detectCalls = 0
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus {
                        detectCalls++
                        if (detectCalls == 2) {
                            detectStarted.complete(Unit)
                            detectGate.await()
                        }
                        return fake.detect()
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                assertEquals(1, detectCalls)
                vm.refreshAll()
                runCurrent()
                detectStarted.await()

                vm.refreshAll()
                runCurrent()
                assertEquals(2, detectCalls)

                detectGate.complete(Unit)
                runCurrent()
                assertIs<ZephyrUiState.Ready>(vm.state.value)

                vm.refreshAll()
                runCurrent()
                assertEquals(3, detectCalls)
            } finally {
                detectGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun refreshAllReprojectsOperationStateWhenLiveOperationCompletesDuringLoadingWindow() =
        runTest {
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val detectStarted = CompletableDeferred<Unit>()
            val detectGate = CompletableDeferred<Unit>()
            var detectCalls = 0
            val fake = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus {
                        detectCalls++
                        if (detectCalls == 2) {
                            detectStarted.complete(Unit)
                            detectGate.await()
                        }
                        return fake.detect()
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            try {
                vm.install("gradle", "8.14")
                runCurrent()
                installStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).isRefreshing)

                vm.refreshAll()
                runCurrent()
                detectStarted.await()
                assertIs<ZephyrUiState.Loading>(vm.state.value)

                installGate.complete(Unit)
                runCurrent()

                detectGate.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(ready.isRefreshing)
                assertTrue(ready.liveOperationIds.isEmpty())
                assertEquals(OperationStatus.Succeeded, ready.operationJournal.single().status)
            } finally {
                installGate.complete(Unit)
                detectGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun startupCombinesLedgerFailureWithStartupWarnings() =
        runTest {
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun protectedVersions(): Set<ProtectedVersion> = error("protected store corrupt")
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = unreadableStore,
                )
            runCurrent()
            try {
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.operationLedgerError.orEmpty().contains("corrupt ledger"))
                assertTrue(ready.errorMessage.orEmpty().contains("corrupt ledger"))
                assertTrue(ready.errorMessage.orEmpty().contains("protected store corrupt"))
            } finally {
                vm.close()
            }
        }

    @Test
    fun preDispatchCancellationClearsExportBusyFlagsAndClosedViewModelRejectsExports() =
        runTest {
            var journalExportCalls = 0
            var diagnosticsExportCalls = 0
            val journalExporter =
                object : OperationJournalExporter {
                    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult {
                        journalExportCalls++
                        return JournalExportResult("/tmp/journal.csv", entries.size)
                    }
                }
            val diagnosticsExporter =
                object : DiagnosticsExporter {
                    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult {
                        diagnosticsExportCalls++
                        return SupportBundleExportResult("/tmp/support.txt")
                    }
                }
            val entry = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "8.14"), 1L, 2L, OperationStatus.Succeeded, "Done")
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    journalExporter = journalExporter,
                    diagnosticsExporter = diagnosticsExporter,
                    operationStore = InMemoryOperationStore(listOf(entry)),
                )
            runCurrent()
            try {
                vm.exportJournal()
                vm.exportDiagnostics()
                val preDispatch = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(preDispatch.journalExportInProgress)
                assertFalse(preDispatch.diagnosticsExportInProgress)

                vm.close()
                runCurrent()

                val cancelled = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(0, journalExportCalls)
                assertEquals(0, diagnosticsExportCalls)
                assertFalse(cancelled.journalExportInProgress)
                assertFalse(cancelled.diagnosticsExportInProgress)

                vm.exportJournal()
                vm.exportDiagnostics()
                val afterClose = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterClose.journalExportInProgress)
                assertFalse(afterClose.diagnosticsExportInProgress)
            } finally {
                vm.close()
            }
        }

    @Test
    fun requestResumeOperationIsFencedAgainstDismissSubmitAndRefreshAll() =
        runTest {
            val reviewStarted = CompletableDeferred<Unit>()
            val reviewGate = CompletableDeferred<Unit>()
            var reviewCancelled = false
            val interrupted =
                OperationJournalEntry(
                    id = 51L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val repository =
                FakeSdkmanRepository(
                    satisfactionReader = {
                        reviewStarted.complete(Unit)
                        try {
                            reviewGate.await()
                            CommandSatisfaction.Unsatisfied
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            reviewCancelled = true
                            throw cancelled
                        }
                    },
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                )
            runCurrent()
            try {
                vm.requestResumeOperation(51L)
                runCurrent()
                reviewStarted.await()

                vm.dismissTransaction()
                reviewGate.complete(Unit)
                runCurrent()

                assertTrue(reviewCancelled)
                val afterDismiss = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterDismiss.pendingTransaction)
                assertFalse(afterDismiss.transactionPreviewLoading)
                assertEquals(null, afterDismiss.errorMessage)
            } finally {
                reviewGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun submitTransactionReleasesBusyTokenAndPreviewLoadingWhenSubmitThrowsThrowable() =
        runTest {
            class FatalDispatchError(
                message: String,
            ) : Error(message)

            val delegate = StandardTestDispatcher(testScheduler)
            val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
            var failNextDispatch = false
            val throwingDispatcher =
                object : CoroutineDispatcher() {
                    @Suppress("UNCHECKED_CAST")
                    override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? =
                        if (key == CoroutineExceptionHandler) exceptionHandler as E else super.get(key)

                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        if (failNextDispatch) {
                            failNextDispatch = false
                            throw FatalDispatchError("dispatcher rejected submission")
                        }
                        delegate.dispatch(context, block)
                    }
                }
            val vm = ZephyrViewModel(FakeSdkmanRepository(), throwingDispatcher)
            runCurrent()
            try {
                failNextDispatch = true
                assertFailsWith<FatalDispatchError> {
                    vm.install("gradle", "8.14")
                }
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(ready.viewModelBusyTokens.isEmpty())
                assertFalse(ready.isRefreshing)
                assertFalse(ready.transactionPreviewLoading)
            } finally {
                vm.close()
            }
        }

    @Test
    fun failedOperationPreservesOriginalErrorWhenPostOperationRefreshAlsoFails() =
        runTest {
            val repository =
                FakeSdkmanRepository(
                    installOutcome = CommandOutcome(false, "Download unavailable"),
                    refreshFailure = IllegalStateException("disk read error"),
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.install("gradle", "8.14")
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                val errorMessage = ready.errorMessage.orEmpty()
                assertTrue(errorMessage.contains("Download unavailable"), errorMessage)
                assertTrue(errorMessage.contains("disk read error"), errorMessage)
                assertFalse(errorMessage.contains("Operation completed; refresh failed"), errorMessage)
            } finally {
                vm.close()
            }
        }

    @Test
    fun interruptedOperationRefreshesLocalCandidatesWhileCoordinatorAcceptsWork() =
        runTest {
            val repository = FakeSdkmanRepository(installedCandidate = remoteCandidate("java", CandidateKind.Jdk))
            val operationStore = FailingOperationStore(failOnSaveCalls = setOf(3))
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = operationStore,
                )
            runCurrent()
            try {
                val callsBefore = repository.installedCandidatesCalls
                vm.requestTransaction(SdkmanTransaction.UpdateActivation(listOf(UpdateActivationTarget("gradle", "8.14", true))))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(OperationStatus.Interrupted, ready.operationJournal.single().status)
                assertTrue(repository.installedCandidatesCalls > callsBefore)
            } finally {
                vm.close()
            }
        }

    @Test
    fun sequentialScanLocalOnlyKeepsBusyUntilUnlockAndProtectsSuccessorTokenOwnership() =
        runTest {
            val secondScanStarted = CompletableDeferred<Unit>()
            val secondScanGate = CompletableDeferred<Unit>()
            val java =
                remoteCandidate("java", CandidateKind.Jdk).copy(
                    installedVersions = listOf(CandidateVersion("21-tem", true, false, false)),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val repository =
                FakeSdkmanRepository(
                    installedCandidate = java,
                    detailReader = { _, call ->
                        if (call == 1) {
                            error("transient audit failure")
                        }
                        secondScanStarted.complete(Unit)
                        secondScanGate.await()
                        java
                    },
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            var sawFinalProgressWhileStillBusy = false
            var triggeredRetry = false
            var generationBeforeRetry = -1L
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { uiState ->
                        val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                        if (ready.localOnlyScanProgress?.running == false && ready.localOnlyScanInProgress) {
                            sawFinalProgressWhileStillBusy = true
                        }
                        if (
                            !triggeredRetry &&
                            ready.localOnlyScanProgress?.running == false &&
                            !ready.localOnlyScanInProgress &&
                            ready.localOnlyScanProgress.failures.isNotEmpty()
                        ) {
                            triggeredRetry = true
                            generationBeforeRetry = ready.localOnlyAuditGeneration
                            vm.retryFailedLocalOnlyReads()
                        }
                    }
                }
            try {
                vm.scanLocalOnly()
                runCurrent()
                secondScanStarted.await()

                assertTrue(sawFinalProgressWhileStillBusy, "publishAuditProgress must keep localOnlyScanInProgress until mutex unlock")
                assertTrue(triggeredRetry, "Retry triggered immediately on busy clear must acquire unlocked operationMutex")
                val duringSecondScan = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(generationBeforeRetry, duringSecondScan.localOnlyAuditGeneration)
                assertTrue(duringSecondScan.localOnlyScanInProgress, "Prior scan completion must not clear successor scan busy state")

                secondScanGate.complete(Unit)
                runCurrent()

                val completed = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(completed.localOnlyScanInProgress)
                assertTrue(completed.localOnlyScanProgress?.failures.isNullOrEmpty())
            } finally {
                observer.cancel()
                secondScanGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun busyRefreshAndStorageUnlockOperationMutexBeforeClearingBusyFlags() =
        runTest {
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val integrityCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        storageStarted.complete(Unit)
                        storageGate.await()
                        return fake.storageInventory(candidates)
                    }

                    override suspend fun integrityChecks(): List<IntegrityCheck> {
                        integrityCalls.incrementAndGet()
                        return fake.integrityChecks()
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            var sawRefreshing = false
            var triggeredStorage = false
            var sawStorageBusy = false
            var triggeredIntegrity = false
            val integrityBefore = integrityCalls.get()
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { uiState ->
                        val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                        if (ready.isRefreshing) {
                            sawRefreshing = true
                        } else if (sawRefreshing && !triggeredStorage) {
                            triggeredStorage = true
                            vm.refreshStorage()
                        }
                        if (ready.storageScanInProgress) {
                            sawStorageBusy = true
                        } else if (sawStorageBusy && !triggeredIntegrity) {
                            triggeredIntegrity = true
                            vm.refreshIntegrity()
                        }
                    }
                }
            try {
                vm.refreshInstalled()
                runCurrent()
                storageStarted.await()

                assertTrue(triggeredStorage)
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                storageGate.complete(Unit)
                runCurrent()

                assertTrue(triggeredIntegrity)
                assertEquals(integrityBefore + 1, integrityCalls.get())
                val settled = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(settled.isRefreshing)
                assertFalse(settled.storageScanInProgress)
            } finally {
                observer.cancel()
                storageGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun refreshAllDrainsPendingActivitySavesAndMergesOperationCompletedActivityDuringLoading() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val detectStarted = CompletableDeferred<Unit>()
            val detectGate = CompletableDeferred<Unit>()
            val activeStoreCalls = AtomicInteger()
            var concurrentStoreAccessDetected = false
            var saveCount = 0
            val storedEvents =
                AtomicReference(
                    listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial event")),
                )
            val activityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> {
                        if (activeStoreCalls.incrementAndGet() > 1) concurrentStoreAccessDetected = true
                        return try {
                            storedEvents.get()
                        } finally {
                            activeStoreCalls.decrementAndGet()
                        }
                    }

                    override suspend fun save(events: List<ActivityEvent>) {
                        if (activeStoreCalls.incrementAndGet() > 1) concurrentStoreAccessDetected = true
                        try {
                            saveCount++
                            if (saveCount == 1) {
                                saveStarted.complete(Unit)
                                saveGate.await()
                            }
                            storedEvents.set(events)
                        } finally {
                            activeStoreCalls.decrementAndGet()
                        }
                    }
                }
            var detectCalls = 0
            val fake = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus {
                        detectCalls++
                        if (detectCalls == 2) {
                            detectStarted.complete(Unit)
                            detectGate.await()
                        }
                        return fake.detect()
                    }
                }
            var now = 200L
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = activityStore,
                    clock = { now++ },
                )
            runCurrent()
            try {
                vm.dismissActivity(1L)
                runCurrent()
                saveStarted.await()

                vm.install("gradle", "8.14")
                runCurrent()
                installStarted.await()

                vm.refreshAll()
                runCurrent()
                detectStarted.await()
                assertIs<ZephyrUiState.Loading>(vm.state.value)

                saveGate.complete(Unit)
                installGate.complete(Unit)
                runCurrent()

                detectGate.complete(Unit)
                runCurrent()

                assertFalse(concurrentStoreAccessDetected, "ActivityStore load and save must never run concurrently")
                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(listOf("Installed", "Initial event"), ready.activityEvents.map { it.message })
                assertTrue(ready.activityEvents.first { it.id == 1L }.acknowledged)
                assertFalse(ready.activityEvents.first { it.message == "Installed" }.acknowledged)
                assertTrue(storedEvents.get().first { it.id == 1L }.acknowledged)
                assertTrue(storedEvents.get().any { it.message == "Installed" })
            } finally {
                saveGate.complete(Unit)
                installGate.complete(Unit)
                detectGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun operationCompletedSyncsLedgerErrorAndBatchProgressSoRecoveryClearsBannerUnderConflation() =
        runTest {
            var failSave = false
            val store =
                object : OperationStore {
                    private var entries = emptyList<OperationJournalEntry>()
                    private var saveCalls = 0

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls++
                        if (failSave && saveCalls == 3) error("ledger disk full")
                        this.entries = entries
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                failSave = true
                vm.requestTransaction(SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "8.14"))))
                runCurrent()
                vm.confirmTransaction()
                runCurrent()

                val failed = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(failed.operationLedgerError.orEmpty().contains("ledger disk full"))
                assertEquals(failed.operationLedgerError, failed.errorMessage)
                assertEquals(listOf(BatchItemStatus.Succeeded), failed.batchInstallProgress.map { it.status })

                failSave = false
                assertTrue(vm.retryOperationPersistence())
                runCurrent()

                val recovered = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, recovered.operationLedgerError)
                assertEquals(null, recovered.errorMessage)
            } finally {
                vm.close()
            }
        }

    @Test
    fun loadDetailOfflinePreservesOperationAndLedgerErrorsAndCachedCatalogRetainsLedgerError() =
        runTest {
            var currentConnectivity = testConnectivity(ConnectivityOutcome.Online)
            val gradle = remoteCandidate("gradle")
            val fake =
                FakeSdkmanRepository(
                    remoteDetail = gradle,
                    uninstallOutcomes = mapOf("8.10" to CommandOutcome(false, "Uninstall denied")),
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus = currentConnectivity
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                assertEquals("gradle", assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate?.name)

                currentConnectivity = testConnectivity(ConnectivityOutcome.Service)
                vm.uninstall("gradle", "8.10")
                runCurrent()

                val afterFailedUninstall = assertIs<ZephyrUiState.Ready>(vm.state.value)
                val errorMessage = afterFailedUninstall.errorMessage.orEmpty()
                assertTrue(errorMessage.contains("Uninstall denied"), errorMessage)
                assertTrue(errorMessage.contains("offline", ignoreCase = true), errorMessage)
                assertEquals(null, afterFailedUninstall.detailLoadingCandidate)
            } finally {
                vm.close()
            }

            // Offline post-mutation detail refresh must preserve ledgerFailure over detail-refresh errors.
            currentConnectivity = testConnectivity(ConnectivityOutcome.Online)
            val ledgerVm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = FailingOperationStore(failOnSaveCalls = setOf(3)),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                ledgerVm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                currentConnectivity = testConnectivity(ConnectivityOutcome.Service)
                ledgerVm.uninstall("gradle", "8.10")
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(ledgerVm.state.value)
                assertTrue(ready.operationLedgerError.orEmpty().contains("ledger unavailable"))
                assertEquals(ready.operationLedgerError, ready.errorMessage)
            } finally {
                ledgerVm.close()
            }

            // Cached offline catalog fallback must retain operationLedgerError rather than clearing errorMessage.
            val cachedItem =
                CandidateCatalogItem(
                    name = "gradle",
                    displayName = "Gradle",
                    stableVersion = "8.14",
                    description = null,
                    websiteUrl = "https://gradle.org",
                    kind = CandidateKind.Sdk,
                    isInstalled = false,
                )
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val cachedOfflineVm =
                ZephyrViewModel(
                    repository =
                        FakeSdkmanRepository(
                            cachedCatalog = CandidateMetadataCache(99_000L, listOf(cachedItem)),
                            connectivity = testConnectivity(ConnectivityOutcome.Service),
                        ),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = unreadableStore,
                )
            runCurrent()
            try {
                cachedOfflineVm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(cachedOfflineVm.state.value)
                assertFalse(ready.isCatalogLoading)
                assertEquals("Showing cached candidate metadata while offline.", ready.lastOutcome)
                assertTrue(ready.operationLedgerError.orEmpty().contains("corrupt ledger"))
                assertEquals(ready.operationLedgerError, ready.errorMessage)
            } finally {
                cachedOfflineVm.close()
            }
        }

    @Test
    fun failedRefreshMetadataPreservesCachedCatalogAndTimestamp() =
        runTest {
            val cachedItem =
                CandidateCatalogItem(
                    name = "gradle",
                    displayName = "Gradle",
                    stableVersion = "8.14",
                    description = null,
                    websiteUrl = "https://gradle.org",
                    kind = CandidateKind.Sdk,
                    isInstalled = false,
                )
            val fake =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(123_456L, listOf(cachedItem)),
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun refreshCandidateMetadata(): CommandOutcome = CommandOutcome(false, "Mirror unreachable")
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshMetadata()
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(0, fake.catalogCalls)
                assertTrue(ready.catalogIsCached)
                assertEquals(123_456L, ready.catalogCachedAtEpochMillis)
                assertEquals(listOf(cachedItem), ready.catalog)
                assertEquals(CandidateMetadataStatus.Failed("Mirror unreachable"), ready.sdkmanStatus.metadataStatus)
                assertEquals("Mirror unreachable", ready.errorMessage)
            } finally {
                vm.close()
            }
        }

    @Test
    fun selfUpdateWithNullCliVersionPreservesExistingVersionAndBlankFailureUsesFallback() =
        runTest {
            var cliVersionCalls = 0
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun cliVersion(): String? {
                        cliVersionCalls++
                        return if (cliVersionCalls == 1) "SDKMAN 5.18.2" else null
                    }

                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.Updated
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.checkSdkmanUpdates()
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals("SDKMAN 5.18.2", ready.sdkmanStatus.cliVersion)
                assertEquals(SdkmanSelfUpdateStatus.Updated, ready.sdkmanStatus.selfUpdateStatus)
            } finally {
                vm.close()
            }

            val blankFailRepo =
                object : SdkmanRepository by FakeSdkmanRepository(installOutcome = CommandOutcome(false, "   ")) {
                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.Failed("   ")
                }
            val blankFailVm = ZephyrViewModel(blankFailRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                blankFailVm.checkSdkmanUpdates()
                runCurrent()
                assertEquals(
                    "SDKMAN home verification and metadata refresh failed: unexpected error",
                    assertIs<ZephyrUiState.Ready>(blankFailVm.state.value).errorMessage,
                )

                blankFailVm.install("gradle", "8.14")
                runCurrent()
                assertEquals(
                    "Task execution failed.",
                    assertIs<ZephyrUiState.Ready>(blankFailVm.state.value).errorMessage,
                )
            } finally {
                blankFailVm.close()
            }
        }

    @Test
    fun postCloseRefreshAllAndRefreshConnectivityAreNoOpsAndRefreshAllCancelsPendingFencedWork() =
        runTest {
            val metadataCheckStarted = CompletableDeferred<Unit>()
            val metadataCheckGate = CompletableDeferred<Unit>()
            var detectCalls = 0
            var connectivityCalls = 0
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus {
                        detectCalls++
                        return fake.detect()
                    }

                    override suspend fun checkConnectivity(): ConnectivityStatus {
                        connectivityCalls++
                        if (connectivityCalls == 2) {
                            metadataCheckStarted.complete(Unit)
                            metadataCheckGate.await()
                        }
                        return fake.checkConnectivity()
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshMetadataIfIdle()
                runCurrent()
                metadataCheckStarted.await()

                vm.refreshAll()
                metadataCheckGate.complete(Unit)
                runCurrent()

                assertEquals(0, fake.metadataRefreshCalls, "refreshAll must cancel fenced scheduled metadata refresh")

                val detectBeforeClose = detectCalls
                val connectivityBeforeClose = connectivityCalls
                val stateBeforeClose = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ConnectivityState.Online, stateBeforeClose.connectivityStatus.state)

                vm.close()
                vm.refreshAll()
                vm.refreshConnectivity()
                vm.refreshMetadataIfIdle()
                runCurrent()

                assertEquals(detectBeforeClose, detectCalls)
                assertEquals(connectivityBeforeClose, connectivityCalls)
                val stateAfterClose = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ConnectivityState.Online, stateAfterClose.connectivityStatus.state)
            } finally {
                metadataCheckGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun loadDetailRejectsMismatchedCandidateWithoutMutatingCandidatesOrInvalidatingStorage() =
        runTest {
            val originalKotlin =
                Candidate(
                    name = "kotlin",
                    displayName = "Kotlin",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("2.0.0", true, true, true)),
                    defaultVersion = "2.0.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val mismatchedKotlin =
                originalKotlin.copy(
                    installedVersions = listOf(CandidateVersion("9.9.9-wrong", true, true, true)),
                    defaultVersion = "9.9.9-wrong",
                )
            val inventory =
                StorageInventory(
                    versions =
                        listOf(
                            VersionStorage(
                                candidate = "kotlin",
                                candidateDisplayName = "Kotlin",
                                version = "2.0.0",
                                measurement = StorageMeasurement.Exact(100),
                                isDefault = true,
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    scannedAtEpochMillis = 42L,
                )
            var detailResponse: Candidate? = mismatchedKotlin
            val repository =
                FakeSdkmanRepository(
                    installedCandidate = originalKotlin,
                    storageInventory = inventory,
                    detailReader = { _, _ -> detailResponse },
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.Storage)
                runCurrent()
                val withStorage = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(inventory, withStorage.storageInventory)
                val storageGenBefore = withStorage.storageInventoryGeneration

                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()

                val afterMismatch = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterMismatch.selectedCandidate)
                assertEquals(listOf(originalKotlin), afterMismatch.candidates)
                assertEquals(inventory, afterMismatch.storageInventory)
                assertEquals(storageGenBefore, afterMismatch.storageInventoryGeneration)
                assertEquals(null, afterMismatch.detailLoadingCandidate)
                assertTrue(
                    afterMismatch.errorMessage.orEmpty().contains("kotlin") &&
                        afterMismatch.errorMessage.orEmpty().contains("gradle"),
                    afterMismatch.errorMessage,
                )

                // A null detail response also must not invalidate storage inventory.
                detailResponse = null
                vm.navigate(ZephyrRoute.SdkDetail("maven"))
                runCurrent()

                val afterNull = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterNull.selectedCandidate)
                assertEquals(inventory, afterNull.storageInventory)
                assertEquals(storageGenBefore, afterNull.storageInventoryGeneration)
            } finally {
                vm.close()
            }
        }

    @Test
    fun failedInitialDetailLoadRecoversOnRefreshInstalledAndPostMutationRefresh() =
        runTest {
            var currentConnectivity = testConnectivity(ConnectivityOutcome.Service)
            val gradle = remoteCandidate("gradle")
            val java = remoteCandidate("java", CandidateKind.Jdk)
            val fake =
                FakeSdkmanRepository(
                    detailReader = { candidate, _ ->
                        when (candidate) {
                            "gradle" -> gradle
                            "java" -> java
                            else -> null
                        }
                    },
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus = currentConnectivity
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                val failedInitial = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.SdkDetail("gradle"), failedInitial.route)
                assertEquals(null, failedInitial.selectedCandidate)

                currentConnectivity = testConnectivity(ConnectivityOutcome.Online)
                vm.refreshInstalled()
                runCurrent()

                val recovered = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(gradle, recovered.selectedCandidate)

                // Same recovery path for BrowseJdks (displayedCandidate == "java") after a mutation.
                currentConnectivity = testConnectivity(ConnectivityOutcome.Service)
                vm.navigate(ZephyrRoute.BrowseJdks)
                runCurrent()
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate)

                currentConnectivity = testConnectivity(ConnectivityOutcome.Online)
                vm.install("java", "21-tem")
                runCurrent()

                assertEquals(java, assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate)
            } finally {
                vm.close()
            }
        }

    @Test
    fun reactiveObserversAfterQueuedOperationsCanImmediatelyAcquireOperationMutex() =
        runTest {
            val gradle = remoteCandidate("gradle")
            val repository =
                FakeSdkmanRepository(
                    catalogItems = listOf(catalogItem("gradle")),
                    remoteDetail = gradle,
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            var sawRefreshing = false
            var triggeredProtectionAfterInstall = false
            var sawCatalogLoading = false
            var triggeredIntegrityAfterCatalog = false
            var sawDetailLoading = false
            var triggeredUnprotectAfterDetail = false
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { uiState ->
                        val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                        if (ready.isRefreshing && ready.operationJournal.isNotEmpty()) {
                            sawRefreshing = true
                        } else if (sawRefreshing && !ready.isRefreshing && !triggeredProtectionAfterInstall) {
                            triggeredProtectionAfterInstall = true
                            vm.setVersionProtected("gradle", "8.14", true)
                        }
                        if (ready.isCatalogLoading) {
                            sawCatalogLoading = true
                        } else if (sawCatalogLoading && !ready.isCatalogLoading && !triggeredIntegrityAfterCatalog) {
                            triggeredIntegrityAfterCatalog = true
                            vm.refreshIntegrity()
                        }
                        if (ready.detailLoadingCandidate == "gradle") {
                            sawDetailLoading = true
                        } else if (sawDetailLoading && ready.detailLoadingCandidate == null && !triggeredUnprotectAfterDetail) {
                            triggeredUnprotectAfterDetail = true
                            vm.setVersionProtected("gradle", "8.14", false)
                        }
                    }
                }
            try {
                // 1. refreshAfterOperation clears viewModelBusyTokens AFTER unlocking operationMutex.
                vm.install("gradle", "8.14")
                runCurrent()
                assertTrue(triggeredProtectionAfterInstall)
                assertTrue(
                    ProtectedVersion("gradle", "8.14") in assertIs<ZephyrUiState.Ready>(vm.state.value).protectedVersions,
                )

                // 2. ensureCatalog clears isCatalogLoading AFTER unlocking operationMutex.
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                assertTrue(triggeredIntegrityAfterCatalog)
                assertEquals(
                    "SDKMAN integrity checks completed.",
                    assertIs<ZephyrUiState.Ready>(vm.state.value).lastOutcome,
                )

                // 3. loadDetail clears detailLoadingCandidate AFTER unlocking operationMutex.
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                assertTrue(triggeredUnprotectAfterDetail)
                assertFalse(
                    ProtectedVersion("gradle", "8.14") in assertIs<ZephyrUiState.Ready>(vm.state.value).protectedVersions,
                )
                assertEquals(2, repository.setVersionProtectedCalls)
            } finally {
                observer.cancel()
                vm.close()
            }
        }

    @Test
    fun setVersionProtectedRefreshInstalledAndDirectSubmitDismissOpenTransactionReview() =
        runTest {
            val localOnlyGradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion(
                                version = "8.14",
                                isInstalled = true,
                                isDefault = false,
                                remoteAvailability = RemoteAvailability.LocalOnly,
                            ),
                        ),
                    defaultVersion = null,
                    hasLocalOnlyVersions = true,
                    localOnlyVersionCount = 1,
                    localOnlyVersions = listOf("8.14"),
                    remoteEvidence = RemoteEvidenceState.LiveComplete,
                )
            val repository =
                FakeSdkmanRepository(
                    installedCandidate = localOnlyGradle,
                    remoteDetail = localOnlyGradle,
                )
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // Trusted local-only audit -> open CleanLocalOnly review -> setVersionProtected must dismiss it.
                vm.scanLocalOnly()
                runCurrent()
                vm.cleanLocalOnly("gradle", listOf("8.14"))
                runCurrent()
                val reviewBeforeProtect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertIs<SdkmanTransaction.CleanLocalOnly>(reviewBeforeProtect.pendingTransaction)
                val genBeforeProtect = reviewBeforeProtect.transactionPreviewGeneration

                vm.setVersionProtected("gradle", "8.14", true)
                runCurrent()
                val afterProtect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterProtect.pendingTransaction)
                assertEquals(null, afterProtect.pendingTransactionDiskImpact)
                assertTrue(afterProtect.transactionPreviewGeneration > genBeforeProtect)
                assertEquals(null, vm.confirmTransaction())

                // Open Install review -> refreshInstalled must dismiss it and bump preview generation.
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val reviewBeforeRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertIs<SdkmanTransaction.Install>(reviewBeforeRefresh.pendingTransaction)
                val genBeforeRefresh = reviewBeforeRefresh.transactionPreviewGeneration

                vm.refreshInstalled()
                runCurrent()
                val afterRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterRefresh.pendingTransaction)
                assertEquals(null, afterRefresh.pendingTransactionDiskImpact)
                assertTrue(afterRefresh.transactionPreviewGeneration > genBeforeRefresh)

                // Direct submitTransaction (install) clears any open pendingTransaction and disk impact.
                vm.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.14"))
                runCurrent()
                val reviewBeforeDirect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertIs<SdkmanTransaction.Uninstall>(reviewBeforeDirect.pendingTransaction)
                assertNotNull(reviewBeforeDirect.pendingTransactionDiskImpact)

                vm.install("gradle", "8.15")
                runCurrent()
                val afterDirect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterDirect.pendingTransaction)
                assertEquals(null, afterDirect.pendingTransactionDiskImpact)
            } finally {
                vm.close()
            }
        }

    @Test
    fun confirmTransactionRevalidatesLedgerErrorAndLocalOnlyCleanupEligibility() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val repository = FakeSdkmanRepository()
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.LocalOnly,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val coordinator =
                TransactionCoordinator(
                    repository = repository,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) { block {} }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                // Case 1: active operationLedgerError blocks confirmation and dismisses the stale review.
                state.value =
                    baseReady.copy(
                        pendingTransaction = SdkmanTransaction.Install("gradle", "8.14"),
                        pendingTransactionDiskImpact =
                            DiskImpactEstimate(
                                kind = DiskImpactKind.None,
                                bytes = 0,
                                confidence = EstimateConfidence.Exact,
                                explanation = "None",
                            ),
                        operationLedgerError = "Task ledger is unreadable.",
                        transactionPreviewGeneration = 3L,
                    )
                assertEquals(null, coordinator.confirmTransaction())
                val afterLedgerReject = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterLedgerReject.pendingTransaction)
                assertEquals(null, afterLedgerReject.pendingTransactionDiskImpact)
                assertEquals(4L, afterLedgerReject.transactionPreviewGeneration)
                assertEquals("Task ledger is unreadable.", afterLedgerReject.errorMessage)
                assertTrue(repository.mutationCalls.isEmpty())

                // Case 2: CleanLocalOnly whose version is now protected/ineligible is rejected on confirm.
                val localOnlyCandidate =
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle",
                        kind = CandidateKind.Sdk,
                        installedVersions =
                            listOf(
                                CandidateVersion(
                                    version = "8.14",
                                    isInstalled = true,
                                    isDefault = false,
                                    remoteAvailability = RemoteAvailability.LocalOnly,
                                ),
                            ),
                        defaultVersion = null,
                        hasLocalOnlyVersions = true,
                        localOnlyVersionCount = 1,
                        localOnlyVersions = listOf("8.14"),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                state.value =
                    baseReady.copy(
                        pendingTransaction = SdkmanTransaction.CleanLocalOnly("gradle", listOf("8.14")),
                        pendingTransactionDiskImpact =
                            DiskImpactEstimate(
                                kind = DiskImpactKind.None,
                                bytes = 0,
                                confidence = EstimateConfidence.Exact,
                                explanation = "None",
                            ),
                        protectedVersions = setOf(ProtectedVersion("gradle", "8.14")),
                        localOnlyScanProgress =
                            LocalOnlyScanProgress(
                                candidates =
                                    listOf(
                                        LocalOnlyCandidateScanProgress(
                                            candidate = "gradle",
                                            status = LocalOnlyCandidateScanStatus.Completed,
                                            finding = localOnlyCandidate,
                                        ),
                                    ),
                                running = false,
                            ),
                        transactionPreviewGeneration = 7L,
                    )
                assertEquals(null, coordinator.confirmTransaction())
                val afterCleanupReject = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterCleanupReject.pendingTransaction)
                assertEquals(null, afterCleanupReject.pendingTransactionDiskImpact)
                assertEquals(8L, afterCleanupReject.transactionPreviewGeneration)
                assertTrue(afterCleanupReject.errorMessage.orEmpty().contains("trusted evidence"))
                assertTrue(repository.mutationCalls.isEmpty())
            } finally {
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun refreshConnectivityRestoresNonCheckingStateOnCancellationAndCancelsInFlightCatalogAndStorageReads() =
        runTest {
            val connectivityStarted = CompletableDeferred<Unit>()
            val connectivityGate = CompletableDeferred<Unit>()
            val catalogStarted = CompletableDeferred<Unit>()
            val catalogCancelled = CompletableDeferred<Unit>()
            val storageStarted = CompletableDeferred<Unit>()
            val storageCancelled = CompletableDeferred<Unit>()
            val secondStorageStarted = CompletableDeferred<Unit>()
            val secondStorageCancelled = CompletableDeferred<Unit>()
            var blockConnectivity = false
            val storageCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus {
                        if (blockConnectivity) {
                            connectivityStarted.complete(Unit)
                            connectivityGate.await()
                        }
                        return fake.checkConnectivity()
                    }

                    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
                        catalogStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (cancelled: CancellationException) {
                            catalogCancelled.complete(Unit)
                            throw cancelled
                        }
                    }

                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        val call = storageCalls.incrementAndGet()
                        if (call == 1) {
                            storageStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } catch (cancelled: CancellationException) {
                                storageCancelled.complete(Unit)
                                throw cancelled
                            }
                        } else {
                            secondStorageStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } catch (cancelled: CancellationException) {
                                secondStorageCancelled.complete(Unit)
                                throw cancelled
                            }
                        }
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // 1. In-flight catalog read is cancelled by refreshAll().
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                catalogStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).isCatalogLoading)

                vm.refreshAll()
                runCurrent()
                catalogCancelled.await()
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).isCatalogLoading)

                // 2. In-flight storage read is cancelled by invalidateStorageInventory (install completion).
                vm.refreshStorage()
                runCurrent()
                storageStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                vm.install("gradle", "8.14")
                runCurrent()
                storageCancelled.await()
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                // 3. In-flight storage read is also cancelled by refreshAll().
                vm.refreshStorage()
                runCurrent()
                secondStorageStarted.await()
                vm.refreshAll()
                runCurrent()
                secondStorageCancelled.await()
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                // 4. Cancelling an in-flight refreshConnectivity restores non-Checking state.
                blockConnectivity = true
                vm.refreshConnectivity()
                runCurrent()
                connectivityStarted.await()
                assertEquals(
                    ConnectivityState.Checking,
                    assertIs<ZephyrUiState.Ready>(vm.state.value).connectivityStatus.state,
                )

                vm.close()
                runCurrent()
                assertEquals(
                    ConnectivityState.Online,
                    assertIs<ZephyrUiState.Ready>(vm.state.value).connectivityStatus.state,
                )
            } finally {
                connectivityGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun activeOperationLedgerErrorIsPreservedAcrossNavigationRefreshStorageExportAuditAndFailures() =
        runTest {
            var failStorage = false
            var failDiagnosticsExport = false
            var connectivity = testConnectivity(ConnectivityOutcome.Online)
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus = connectivity

                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        if (failStorage) error("disk unreadable")
                        return fake.storageInventory(candidates)
                    }
                }
            val diagnosticsExporter =
                object : DiagnosticsExporter {
                    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult {
                        if (failDiagnosticsExport) error("export failed")
                        return SupportBundleExportResult("/tmp/bundle.txt")
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    diagnosticsExporter = diagnosticsExporter,
                    operationStore = unreadableStore,
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                val initial = assertIs<ZephyrUiState.Ready>(vm.state.value)
                val ledgerError = requireNotNull(initial.operationLedgerError)
                assertTrue(ledgerError.contains("corrupt ledger"))
                assertEquals(ledgerError, initial.errorMessage)

                // Navigation & goBack preserve ledger error.
                vm.navigate(ZephyrRoute.InstalledSdks)
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)
                vm.goBack()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)

                // beginRefresh (refreshInstalled / refreshIntegrity) preserves ledger error.
                vm.refreshInstalled()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)
                vm.refreshIntegrity()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)

                // refreshStorage (success and fail(...)) preserves ledger error.
                vm.refreshStorage()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)
                failStorage = true
                vm.refreshStorage()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)

                // runExport (success and failure) preserves ledger error.
                vm.exportDiagnostics()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)
                failDiagnosticsExport = true
                vm.exportDiagnostics()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)

                // tryClaimAudit and offline audit fail(...) preserve ledger error.
                connectivity = testConnectivity(ConnectivityOutcome.Service)
                vm.scanLocalOnly()
                runCurrent()
                assertEquals(ledgerError, assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage)
            } finally {
                vm.close()
            }
        }

    @Test
    fun catalogIsInstalledStaysSynchronizedAcrossEnsureCatalogRefreshMetadataAndLocalOnlyAudit() =
        runTest {
            val gradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("8.14", true, true, true)),
                    defaultVersion = "8.14",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val kotlin =
                Candidate(
                    name = "kotlin",
                    displayName = "Kotlin",
                    kind = CandidateKind.Sdk,
                    installedVersions = listOf(CandidateVersion("2.0.0", true, true, true)),
                    defaultVersion = "2.0.0",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            var currentInstalled = listOf(gradle)
            val rawCatalog = listOf(catalogItem("gradle"), catalogItem("kotlin"))
            val fake = FakeSdkmanRepository(catalogItems = rawCatalog)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> = currentInstalled

                    override suspend fun mergedCandidate(candidate: String): Candidate? =
                        currentInstalled.firstOrNull { it.name == candidate }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // 1. ensureCatalog syncs isInstalled against current candidates.
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                val afterBrowse = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    mapOf("gradle" to true, "kotlin" to false),
                    afterBrowse.catalog.associate { it.name to it.isInstalled },
                )

                // 2. RefreshMetadata post-operation refresh syncs isInstalled against current candidates.
                vm.refreshMetadata()
                runCurrent()
                val afterMetadataRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    mapOf("gradle" to true, "kotlin" to false),
                    afterMetadataRefresh.catalog.associate { it.name to it.isInstalled },
                )

                // 3. Local-only audit progress publication syncs catalog.isInstalled with audited candidates.
                currentInstalled = listOf(gradle, kotlin)
                vm.scanLocalOnly()
                runCurrent()
                val afterAudit = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    mapOf("gradle" to true, "kotlin" to true),
                    afterAudit.catalog.associate { it.name to it.isInstalled },
                )
            } finally {
                vm.close()
            }
        }

    @Test
    fun activityLedgerPreHydrationBufferedEventsDoNotOverwritePersistedIds() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val persistScope = CoroutineScope(SupervisorJob() + dispatcher)
            val loadStarted = CompletableDeferred<Unit>()
            val loadGate = CompletableDeferred<Unit>()
            val persisted =
                listOf(
                    ActivityEvent(1L, 100L, ActivitySeverity.Info, "Persisted one"),
                    ActivityEvent(2L, 200L, ActivitySeverity.Warning, "Persisted two"),
                )
            val savedSnapshots = CopyOnWriteArrayList<List<ActivityEvent>>()
            val store =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> {
                        loadStarted.complete(Unit)
                        loadGate.await()
                        return persisted
                    }

                    override suspend fun save(events: List<ActivityEvent>) {
                        savedSnapshots += events
                    }
                }
            val controller = ActivityLedgerController(store, persistScope)
            try {
                val reloadDeferred = async { controller.reload() }
                runCurrent()
                loadStarted.await()

                // Record two pre-hydration events whose initial IDs (1, 2) collide with persisted events (1, 2).
                controller.record("Pre-hydration one", ActivitySeverity.Info, 300L, null)
                controller.record("Pre-hydration two", ActivitySeverity.Error, 400L, null)

                loadGate.complete(Unit)
                val merged = reloadDeferred.await().value
                runCurrent()

                assertEquals(4, merged.size)
                assertEquals(setOf(1L, 2L, 3L, 4L), merged.map { it.id }.toSet())
                assertEquals("Persisted one", merged.first { it.id == 1L }.message)
                assertEquals("Persisted two", merged.first { it.id == 2L }.message)
                assertEquals("Pre-hydration one", merged.first { it.id == 3L }.message)
                assertEquals("Pre-hydration two", merged.first { it.id == 4L }.message)
                assertTrue(savedSnapshots.isNotEmpty())
                assertEquals(merged, savedSnapshots.last())

                val afterPost = requireNotNull(controller.record("Post-hydration", ActivitySeverity.Success, 500L, null))
                assertEquals(5L, afterPost.first().id)
            } finally {
                loadGate.complete(Unit)
                persistScope.cancel()
            }
        }

    @Test
    fun activityLedgerDismissAndClearMessagesRacingReloadArePreservedAndPersisted() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val persistScope = CoroutineScope(SupervisorJob() + dispatcher)
            val secondLoadStarted = CompletableDeferred<Unit>()
            val secondLoadGate = CompletableDeferred<Unit>()
            val loadCalls = AtomicInteger()
            val stored =
                AtomicReference(
                    listOf(
                        ActivityEvent(10L, 1_000L, ActivitySeverity.Warning, "First alert", acknowledged = false),
                        ActivityEvent(11L, 2_000L, ActivitySeverity.Error, "Second alert", acknowledged = false),
                    ),
                )
            val store =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> {
                        if (loadCalls.incrementAndGet() == 2) {
                            secondLoadStarted.complete(Unit)
                            secondLoadGate.await()
                        }
                        return stored.get()
                    }

                    override suspend fun save(events: List<ActivityEvent>) {
                        stored.set(events)
                    }
                }
            val controller = ActivityLedgerController(store, persistScope)
            try {
                assertEquals(2, controller.reload().value.size)

                // Start a second reload and acknowledge both events while reload() is suspended in store.load().
                controller.beginReload()
                val reloadDeferred = async { controller.reload() }
                runCurrent()
                secondLoadStarted.await()

                assertTrue(controller.acknowledgeFirstUnacknowledged()) // acknowledges 11L
                assertTrue(controller.acknowledge(10L)) // acknowledges 10L

                secondLoadGate.complete(Unit)
                val merged = reloadDeferred.await().value
                runCurrent()

                assertTrue(merged.all { it.acknowledged }, "Acknowledgements racing reload() must be replayed onto loaded events")
                assertTrue(controller.drainPersistence(5_000L))
                assertTrue(stored.get().all { it.acknowledged })
            } finally {
                secondLoadGate.complete(Unit)
                persistScope.cancel()
            }
        }

    @Test
    fun activityLedgerDrainPersistenceFlushesMergedBufferedEventsWhenPersistScopeCancelsAfterReload() =
        runTest {
            // Use StandardTestDispatcher(testScheduler) so queued background saves do not run
            // before persistScope.cancel() simulates shutdown immediately after reload() unlocks storeMutex.
            val persistDispatcher = StandardTestDispatcher(testScheduler)
            val persistScope = CoroutineScope(SupervisorJob() + persistDispatcher)
            val persisted = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Persisted"))
            val savedSnapshots = CopyOnWriteArrayList<List<ActivityEvent>>()
            val store =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = persisted

                    override suspend fun save(events: List<ActivityEvent>) {
                        savedSnapshots += events
                    }
                }
            val controller = ActivityLedgerController(store, persistScope)
            try {
                controller.record("Buffered before shutdown", ActivitySeverity.Warning, 200L, null)
                val merged = controller.reload().value
                persistScope.cancel()

                assertEquals(2, merged.size)
                assertTrue(savedSnapshots.isEmpty(), "Queued background persist job has not executed yet")

                // Because requestedRevision was bumped inside storeMutex.withLock, drainPersistence() must still flush.
                assertTrue(controller.drainPersistence(5_000L))
                assertEquals(1, savedSnapshots.size)
                assertEquals(setOf(1L, 2L), savedSnapshots.single().map { it.id }.toSet())
            } finally {
                persistScope.cancel()
            }
        }

    @Test
    fun operationCompletedAtomicallyDismissesPendingReviewAndCancelsInFlightPreview() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            var estimateInvoked = false
            val fake = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        estimateInvoked = true
                        return fake.estimateDiskImpact(transaction)
                    }
                }
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            lateinit var coordinator: TransactionCoordinator
            var previewGenStartedDuringCompletion = 0L
            coordinator =
                TransactionCoordinator(
                    repository = repository,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) { block {} }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {
                        // Simulate a fresh preview racing right after liveOperationIds clears
                        // and before operationCompleted() runs its invalidation CAS.
                        state.updateReady {
                            it.copy(
                                liveOperationIds = emptySet(),
                                viewModelBusyTokens = emptySet(),
                                isRefreshing = false,
                            )
                        }
                        coordinator.requestTransaction(SdkmanTransaction.Uninstall("gradle", "8.14"))
                        previewGenStartedDuringCompletion =
                            assertIs<ZephyrUiState.Ready>(state.value).transactionPreviewGeneration
                    },
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()
                coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                installStarted.await()

                // Complete the running install: operationCompleted() must bump generation and cancel the racing preview.
                installGate.complete(Unit)
                runCurrent()

                assertTrue(previewGenStartedDuringCompletion > 0L)
                assertFalse(estimateInvoked, "operationCompleted() must cancel a racing preview before it can publish")
                val afterComplete = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterComplete.pendingTransaction)
                assertEquals(null, afterComplete.pendingTransactionDiskImpact)
                assertFalse(afterComplete.transactionPreviewLoading)
                assertTrue(afterComplete.transactionPreviewGeneration > previewGenStartedDuringCompletion)
            } finally {
                installGate.complete(Unit)
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun confirmTransactionRejectsWhenBusyAndCancelPendingInteractiveWorkClearsPendingReview() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val repository = FakeSdkmanRepository()
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val coordinator =
                TransactionCoordinator(
                    repository = repository,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) { block {} }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                val diskImpact =
                    DiskImpactEstimate(
                        kind = DiskImpactKind.None,
                        bytes = 0,
                        confidence = EstimateConfidence.Exact,
                        explanation = "None",
                    )
                // Busy due to isRefreshing -> confirmTransaction() rejects atomically without submitting or leaking tokens.
                state.value =
                    baseReady.copy(
                        pendingTransaction = SdkmanTransaction.Install("gradle", "8.14"),
                        pendingTransactionDiskImpact = diskImpact,
                        isRefreshing = true,
                    )
                assertEquals(null, coordinator.confirmTransaction())
                assertTrue(repository.mutationCalls.isEmpty())
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())

                // Busy due to liveOperationIds -> confirmTransaction() rejects atomically.
                state.value =
                    baseReady.copy(
                        pendingTransaction = SdkmanTransaction.Install("gradle", "8.14"),
                        pendingTransactionDiskImpact = diskImpact,
                        liveOperationIds = setOf(99L),
                    )
                assertEquals(null, coordinator.confirmTransaction())
                assertTrue(repository.mutationCalls.isEmpty())
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())
            } finally {
                coordinator.close()
                scope.cancel()
            }

            // Verify refreshAll() / cancelPendingInteractiveWork() clears pendingTransaction and disk impact.
            val refreshGate = CompletableDeferred<Unit>()
            val detectCalls = AtomicInteger()
            val vmRepo =
                object : SdkmanRepository by FakeSdkmanRepository() {
                    override suspend fun detect(): SdkmanStatus {
                        if (detectCalls.incrementAndGet() == 2) {
                            refreshGate.await()
                        }
                        return SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                    }
                }
            val vm = ZephyrViewModel(vmRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val beforeRefreshAll = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertNotNull(beforeRefreshAll.pendingTransaction)
                assertNotNull(beforeRefreshAll.pendingTransactionDiskImpact)

                // Calling refreshAll() invokes cancelPendingInteractiveWork() synchronously before switching to Loading.
                vm.refreshAll()
                val immediatelyAfterCancel = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, immediatelyAfterCancel.pendingTransaction)
                assertEquals(null, immediatelyAfterCancel.pendingTransactionDiskImpact)
                assertTrue(immediatelyAfterCancel.transactionPreviewGeneration > beforeRefreshAll.transactionPreviewGeneration)
            } finally {
                refreshGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun offlineRefreshInstalledUninstallAndSetDefaultSyncSelectedCandidate() =
        runTest {
            val gradleInitial =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion("8.14", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                            CandidateVersion("8.15", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                        ),
                    defaultVersion = "8.14",
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val gradleAfterDefault =
                gradleInitial.copy(
                    installedVersions =
                        listOf(
                            CandidateVersion("8.14", isInstalled = true, isDefault = false, isRemoteAvailable = true),
                            CandidateVersion("8.15", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                        ),
                    defaultVersion = "8.15",
                )
            val gradleAfterUninstall =
                gradleAfterDefault.copy(
                    installedVersions =
                        listOf(
                            CandidateVersion("8.15", isInstalled = true, isDefault = true, isRemoteAvailable = true),
                        ),
                )
            var currentInstalled = listOf(gradleInitial)
            var online = true
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> = currentInstalled

                    override suspend fun mergedCandidate(candidate: String): Candidate? =
                        currentInstalled.firstOrNull { it.name == candidate }

                    override suspend fun checkConnectivity(): ConnectivityStatus =
                        testConnectivity(if (online) ConnectivityOutcome.Online else ConnectivityOutcome.Service)

                    override suspend fun setDefault(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        currentInstalled = listOf(gradleAfterDefault)
                        return CommandOutcome(true, "Default updated")
                    }

                    override suspend fun uninstall(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        currentInstalled = listOf(gradleAfterUninstall)
                        return CommandOutcome(true, "Uninstalled")
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                assertEquals("8.14", assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate?.defaultVersion)

                // Go offline: SetDefault must still reconcile selectedCandidate from installedCandidates().
                online = false
                vm.setDefault("gradle", "8.15")
                runCurrent()
                val afterDefault = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals("8.15", afterDefault.selectedCandidate?.defaultVersion)

                // Offline Uninstall must reconcile selectedCandidate versions.
                vm.uninstall("gradle", "8.14")
                runCurrent()
                val afterUninstall = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(listOf("8.15"), afterUninstall.selectedCandidate?.installedVersions?.map { it.version })

                // Offline refreshInstalled() when candidate is gone must clear stale selectedCandidate to null.
                currentInstalled = emptyList()
                vm.refreshInstalled()
                runCurrent()
                val afterRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterRefresh.selectedCandidate)
                assertTrue(afterRefresh.candidates.isEmpty())
            } finally {
                vm.close()
            }
        }

    @Test
    fun ensureCatalogCancellationToctouDoesNotWedgeIsCatalogLoadingAndRefreshAfterOperationPreservesCatalogFlag() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex(locked = true)
            val repository = FakeSdkmanRepository(catalogItems = listOf(catalogItem("gradle")))
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.BrowseSdks,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val reads =
                ViewModelReadCoordinator(
                    repository = repository,
                    journalExporter = FakeOperationJournalExporter(),
                    diagnosticsExporter = FakeDiagnosticsExporter(),
                    readRetryDelaysMillis = emptyList(),
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    currentOperationState = { OperationCoordinatorState() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var afterUnlock: (() -> Unit)? = null
                            operationMutex.lock()
                            try {
                                try {
                                    block { cleanup -> afterUnlock = cleanup }
                                } finally {
                                    operationMutex.unlock()
                                }
                            } finally {
                                afterUnlock?.invoke()
                            }
                        }
                    },
                    beginRefresh = { null },
                    releaseBusyToken = {},
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onFail = { _, _, _ -> },
                )
            try {
                // Queue ensureCatalog() behind the held operationMutex, then cancel pending reads before unlocking.
                reads.ensureCatalog()
                runCurrent()
                reads.cancelPendingReads(storageGenerationUpTo = null)
                operationMutex.unlock()
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(ready.isCatalogLoading, "Cancelled ensureCatalog() must never wedge isCatalogLoading = true")
                assertEquals(0, repository.catalogCalls)
            } finally {
                if (operationMutex.isLocked) operationMutex.unlock()
                scope.cancel()
            }

            // Also verify TransactionCoordinator.refreshAfterOperation() does not clobber isCatalogLoading = true.
            val txScope = CoroutineScope(SupervisorJob() + dispatcher)
            val txState = MutableStateFlow<ZephyrUiState>(baseReady.copy(isCatalogLoading = true))
            val tokenCounter = AtomicInteger(1)
            val txCoordinator =
                TransactionCoordinator(
                    repository = FakeSdkmanRepository(),
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = txState,
                    workScope = txScope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        txScope.launch(start = start) {
                            var cleanup: (() -> Unit)? = null
                            try {
                                block { cleanup = it }
                            } finally {
                                cleanup?.invoke()
                            }
                        }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                txCoordinator.initialize()
                txCoordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                assertTrue(
                    assertIs<ZephyrUiState.Ready>(txState.value).isCatalogLoading,
                    "refreshAfterOperation() must not clear unowned isCatalogLoading",
                )
            } finally {
                txCoordinator.close()
                txScope.cancel()
            }
        }

    @Test
    fun browseJdksPairedJavaDetailLoadPreservesCatalogFailureError() =
        runTest {
            val javaCandidate = remoteCandidate("java", CandidateKind.Jdk)
            val repository =
                FakeSdkmanRepository(
                    catalogFailure = IllegalStateException("catalog service unavailable"),
                    remoteDetail = javaCandidate,
                )
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    readRetryDelaysMillis = emptyList(),
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.BrowseJdks)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.BrowseJdks, ready.route)
                assertEquals(javaCandidate, ready.selectedCandidate)
                assertTrue(
                    ready.errorMessage.orEmpty().contains("catalog service unavailable"),
                    "Paired loadDetail(\"java\") must not wipe an error just published by ensureCatalog()",
                )
            } finally {
                vm.close()
            }
        }

    @Test
    fun retryOperationLedgerSavePreservesUnrelatedErrorsAndRequestTransactionRevalidatesAfterEstimate() =
        runTest {
            // Part 1: retryOperationLedgerSave() resolves compound errorMessage via resolveOperationErrorMessage()
            // and fences overlapping retries with a single-flight GenerationJobSlot.
            val firstSaveStarted = CompletableDeferred<Unit>()
            val firstSaveGate = CompletableDeferred<Unit>()
            val retryAttempts = AtomicInteger()
            var failSaves = true
            val store =
                object : OperationStore {
                    var entries = emptyList<OperationJournalEntry>()

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSaves) error("disk full")
                        if (retryAttempts.incrementAndGet() == 1) {
                            firstSaveStarted.complete(Unit)
                            firstSaveGate.await()
                        }
                        this.entries = entries
                    }
                }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.LocalOnly,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val estimateStarted = CompletableDeferred<Unit>()
            val estimateGate = CompletableDeferred<Unit>()
            val fakeRepo = FakeSdkmanRepository()
            val gatedRepo =
                object : SdkmanRepository by fakeRepo {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        estimateStarted.complete(Unit)
                        estimateGate.await()
                        return fakeRepo.estimateDiskImpact(transaction)
                    }
                }
            val coordinator =
                TransactionCoordinator(
                    repository = gatedRepo,
                    operationStore = store,
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block -> scope.launch(start = start) { block {} } },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()
                coordinator.startStateProjection()
                coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val ledgerError = requireNotNull(assertIs<ZephyrUiState.Ready>(state.value).operationLedgerError)
                // Simulate a compound error message (ledger error + unrelated startup warning).
                state.updateReady { it.copy(errorMessage = "$ledgerError Cached catalog warning.") }

                failSaves = false
                coordinator.retryOperationLedgerSave()
                runCurrent()
                firstSaveStarted.await()
                // Second retry supersedes the first via GenerationJobSlot.
                coordinator.retryOperationLedgerSave()
                firstSaveGate.complete(Unit)
                runCurrent()

                val afterRetry = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterRetry.operationLedgerError)
                assertEquals("Cached catalog warning.", afterRetry.errorMessage)
                assertEquals("Task ledger saved. New tasks can start again.", afterRetry.lastOutcome)

                // Part 2: requestTransaction() revalidates CleanLocalOnly eligibility after estimateDiskImpact().
                val localOnlyCandidate =
                    Candidate(
                        name = "gradle",
                        displayName = "Gradle",
                        kind = CandidateKind.Sdk,
                        installedVersions =
                            listOf(
                                CandidateVersion(
                                    version = "8.14",
                                    isInstalled = true,
                                    isDefault = false,
                                    remoteAvailability = RemoteAvailability.LocalOnly,
                                ),
                            ),
                        defaultVersion = null,
                        hasLocalOnlyVersions = true,
                        localOnlyVersionCount = 1,
                        localOnlyVersions = listOf("8.14"),
                        remoteEvidence = RemoteEvidenceState.LiveComplete,
                    )
                state.value =
                    baseReady.copy(
                        localOnlyScanProgress =
                            LocalOnlyScanProgress(
                                candidates =
                                    listOf(
                                        LocalOnlyCandidateScanProgress(
                                            candidate = "gradle",
                                            status = LocalOnlyCandidateScanStatus.Completed,
                                            finding = localOnlyCandidate,
                                        ),
                                    ),
                                running = false,
                            ),
                    )
                coordinator.requestTransaction(SdkmanTransaction.CleanLocalOnly("gradle", listOf("8.14")))
                runCurrent()
                estimateStarted.await()

                // Version becomes protected while estimateDiskImpact() is suspended.
                state.updateReady { it.copy(protectedVersions = setOf(ProtectedVersion("gradle", "8.14"))) }
                estimateGate.complete(Unit)
                runCurrent()

                val afterEstimate = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterEstimate.pendingTransaction)
                assertFalse(afterEstimate.transactionPreviewLoading)
                assertTrue(afterEstimate.errorMessage.orEmpty().contains("trusted evidence"))

                // Part 3: requestTransaction() after scope cancellation is a no-op and does not latch preview loading.
                val genBeforeClose = afterEstimate.transactionPreviewGeneration
                scope.cancel()
                coordinator.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                val afterClosedRequest = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(afterClosedRequest.transactionPreviewLoading)
                assertEquals(genBeforeClose, afterClosedRequest.transactionPreviewGeneration)
            } finally {
                firstSaveGate.complete(Unit)
                estimateGate.complete(Unit)
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun requestTransactionRejectsPublishingWhenLedgerErrorAppearsDuringDiskImpactEstimate() =
        runTest {
            val estimateStarted = CompletableDeferred<Unit>()
            val estimateGate = CompletableDeferred<Unit>()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        estimateStarted.complete(Unit)
                        estimateGate.await()
                        return fake.estimateDiskImpact(transaction)
                    }
                }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val coordinator =
                TransactionCoordinator(
                    repository = repository,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { 1L },
                    launchQueuedOperation = { start, block -> scope.launch(start = start) { block {} } },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                estimateStarted.await()

                state.updateReady { it.copy(operationLedgerError = "Task ledger became unreadable.") }
                estimateGate.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, ready.pendingTransaction)
                assertEquals(null, ready.pendingTransactionDiskImpact)
                assertFalse(ready.transactionPreviewLoading)
                assertEquals("Task ledger became unreadable.", ready.errorMessage)
            } finally {
                estimateGate.complete(Unit)
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun goBackTriggersRouteLoadsForRestoredRoute() =
        runTest {
            val javaCandidate = remoteCandidate("java", CandidateKind.Jdk)
            val gradleCandidate = remoteCandidate("gradle", CandidateKind.Sdk)
            val catalog = listOf(catalogItem("gradle"))
            var online = true
            val fake =
                FakeSdkmanRepository(
                    catalogItems = catalog,
                    detailReader = { candidate, _ ->
                        when (candidate) {
                            "java" -> javaCandidate
                            "gradle" -> gradleCandidate
                            else -> null
                        }
                    },
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus =
                        testConnectivity(if (online) ConnectivityOutcome.Online else ConnectivityOutcome.Service)
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // BrowseJdks -> JdkDetail -> goBack() reloads java detail for BrowseJdks.
                vm.navigate(ZephyrRoute.BrowseJdks)
                runCurrent()
                assertEquals(javaCandidate, assertIs<ZephyrUiState.Ready>(vm.state.value).selectedCandidate)

                vm.navigate(ZephyrRoute.JdkDetail("java"))
                runCurrent()
                vm.goBack()
                runCurrent()
                val backToBrowseJdks = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.BrowseJdks, backToBrowseJdks.route)
                assertEquals(javaCandidate, backToBrowseJdks.selectedCandidate)

                // Storage -> SdkDetail -> goBack() re-triggers refreshStorage().
                vm.navigate(ZephyrRoute.Storage)
                runCurrent()
                assertEquals(1, fake.storageInventoryCalls)
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                vm.goBack()
                runCurrent()
                assertEquals(ZephyrRoute.Storage, assertIs<ZephyrUiState.Ready>(vm.state.value).route)
                assertEquals(2, fake.storageInventoryCalls)
            } finally {
                vm.close()
            }

            // BrowseSdks visited offline -> SdkDetail -> come online -> goBack() triggers ensureCatalog().
            online = false
            val vm2 = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm2.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm2.state.value).catalog.isEmpty())

                vm2.navigate(ZephyrRoute.SdkDetail("gradle"))
                runCurrent()
                online = true
                vm2.goBack()
                runCurrent()
                val backToBrowseSdks = assertIs<ZephyrUiState.Ready>(vm2.state.value)
                assertEquals(ZephyrRoute.BrowseSdks, backToBrowseSdks.route)
                assertEquals(1, backToBrowseSdks.catalog.size)
            } finally {
                vm2.close()
            }
        }

    @Test
    fun refreshStorageAndLocalOnlyScanPreserveExistingErrorOnMutexContention() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex(locked = true)
            val repository = FakeSdkmanRepository()
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Storage,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = "Existing error must survive mutex contention",
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val reads =
                ViewModelReadCoordinator(
                    repository = repository,
                    journalExporter = FakeOperationJournalExporter(),
                    diagnosticsExporter = FakeDiagnosticsExporter(),
                    readRetryDelaysMillis = emptyList(),
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    currentOperationState = { OperationCoordinatorState() },
                    launchQueuedOperation = { start, block -> scope.launch(start = start) { block {} } },
                    beginRefresh = { null },
                    releaseBusyToken = {},
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onFail = { _, _, _ -> },
                )
            val audits =
                LocalOnlyAuditCoordinator(
                    repository = repository,
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    currentOperationState = { OperationCoordinatorState() },
                    checkOnline = { true },
                    onCancelStorageReadUpTo = {},
                    onFail = { _, _, _ -> },
                )
            try {
                reads.refreshStorage()
                runCurrent()
                val afterStorageContention = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(afterStorageContention.storageScanInProgress)
                assertEquals("Existing error must survive mutex contention", afterStorageContention.errorMessage)

                audits.scanLocalOnly()
                runCurrent()
                val afterAuditContention = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(afterAuditContention.localOnlyScanInProgress)
                assertEquals("Existing error must survive mutex contention", afterAuditContention.errorMessage)

                // Once mutex is unlocked, refreshStorage clears the non-ledger error and runs.
                operationMutex.unlock()
                reads.refreshStorage()
                runCurrent()
                val afterStorageSuccess = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(null, afterStorageSuccess.errorMessage)
                assertEquals(1, repository.storageInventoryCalls)
            } finally {
                if (operationMutex.isLocked) operationMutex.unlock()
                scope.cancel()
            }
        }

    @Test
    fun setVersionProtectedSyncsProtectionFlagsAcrossEntireStorageInventory() =
        runTest {
            val inventory =
                StorageInventory(
                    versions =
                        listOf(
                            VersionStorage(
                                candidate = "gradle",
                                candidateDisplayName = "Gradle",
                                version = "8.14",
                                measurement = StorageMeasurement.Exact(100),
                                isDefault = true,
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                            VersionStorage(
                                candidate = "java",
                                candidateDisplayName = "Java",
                                version = "21",
                                measurement = StorageMeasurement.Exact(200),
                                isDefault = true,
                                isProtected = true,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    scannedAtEpochMillis = 10,
                )
            val fake = FakeSdkmanRepository(storageInventory = inventory)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun protectedVersions(): Set<ProtectedVersion> = setOf(ProtectedVersion("gradle", "8.14"))
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.Storage)
                runCurrent()
                val beforeProtect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    mapOf("gradle:8.14" to false, "java:21" to true),
                    beforeProtect.storageInventory?.versions?.associate { "${it.candidate}:${it.version}" to it.isProtected },
                )

                vm.setVersionProtected("gradle", "8.14", true)
                runCurrent()
                val afterProtect = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    mapOf("gradle:8.14" to true, "java:21" to false),
                    afterProtect.storageInventory?.versions?.associate { "${it.candidate}:${it.version}" to it.isProtected },
                )
            } finally {
                vm.close()
            }
        }

    @Test
    fun unifiedLockOrderingPreventsMutualRefusalAndStorageGenerationLeaseProtectsSuccessorScan() =
        runTest {
            // Part 1: Calling refreshStorage() and setVersionProtected() concurrently on an idle ViewModel
            // never mutually refuses; the first acquires operationMutex while the second surfaces contention.
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val secondStorageStarted = CompletableDeferred<Unit>()
            val secondStorageGate = CompletableDeferred<Unit>()
            val storageCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        when (storageCalls.incrementAndGet()) {
                            1 -> {
                                storageStarted.complete(Unit)
                                storageGate.await()
                            }

                            2 -> {
                                secondStorageStarted.complete(Unit)
                                secondStorageGate.await()
                            }
                        }
                        return fake.storageInventory(candidates)
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.refreshStorage()
                vm.setVersionProtected("gradle", "8.14", true)
                runCurrent()
                storageStarted.await()

                val duringFirst = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(duringFirst.storageScanInProgress, "First caller must win without mutual refusal")
                assertEquals(1, storageCalls.get())
                assertEquals(0, fake.setVersionProtectedCalls)
                assertTrue(duringFirst.errorMessage.orEmpty().contains("Another task is running"))

                // Part 2: Trigger a second same-generation refreshStorage() immediately when storageScanInProgress clears.
                // GenerationLease must prevent the first scan's completion from clearing the second scan's busy flag.
                var triggeredSecondStorage = false
                var generationBeforeSecond = -1L
                val observer =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        vm.state.collect { uiState ->
                            val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                            if (!ready.storageScanInProgress && !triggeredSecondStorage && storageCalls.get() == 1) {
                                triggeredSecondStorage = true
                                generationBeforeSecond = ready.storageInventoryGeneration
                                vm.refreshStorage()
                            }
                        }
                    }
                try {
                    storageGate.complete(Unit)
                    runCurrent()
                    secondStorageStarted.await()

                    assertTrue(triggeredSecondStorage)
                    val duringSecond = assertIs<ZephyrUiState.Ready>(vm.state.value)
                    assertEquals(generationBeforeSecond, duringSecond.storageInventoryGeneration)
                    assertTrue(
                        duringSecond.storageScanInProgress,
                        "Older same-generation storage scan completion must not clear successor scan busy flag",
                    )

                    secondStorageGate.complete(Unit)
                    runCurrent()
                    assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)
                } finally {
                    observer.cancel()
                }

                // Part 3: Reverse order (setVersionProtected then scanLocalOnly) also lets one win cleanly.
                vm.setVersionProtected("gradle", "8.14", true)
                vm.scanLocalOnly()
                runCurrent()
                assertEquals(1, fake.setVersionProtectedCalls)
                assertFalse(assertIs<ZephyrUiState.Ready>(vm.state.value).localOnlyScanInProgress)
            } finally {
                storageGate.complete(Unit)
                secondStorageGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun exportSlotsCancelInFlightExportsOnRefreshAllAndFenceStaleCompletion() =
        runTest {
            val journalStarted = CompletableDeferred<Unit>()
            val journalGate = CompletableDeferred<Unit>()
            val diagnosticsStarted = CompletableDeferred<Unit>()
            val diagnosticsGate = CompletableDeferred<Unit>()
            var journalCancelled = false
            var diagnosticsCancelled = false
            val journalCalls = AtomicInteger()
            val diagnosticsCalls = AtomicInteger()
            val journalExporter =
                object : OperationJournalExporter {
                    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult {
                        if (journalCalls.incrementAndGet() == 1) {
                            journalStarted.complete(Unit)
                            try {
                                journalGate.await()
                            } catch (cancelled: CancellationException) {
                                journalCancelled = true
                                throw cancelled
                            }
                            return JournalExportResult("/tmp/stale-journal.csv", entries.size)
                        }
                        return JournalExportResult("/tmp/fresh-journal.csv", entries.size)
                    }
                }
            val diagnosticsExporter =
                object : DiagnosticsExporter {
                    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult {
                        if (diagnosticsCalls.incrementAndGet() == 1) {
                            diagnosticsStarted.complete(Unit)
                            try {
                                diagnosticsGate.await()
                            } catch (cancelled: CancellationException) {
                                diagnosticsCancelled = true
                                throw cancelled
                            }
                            error("stale diagnostics failure")
                        }
                        return SupportBundleExportResult("/tmp/fresh-support.txt")
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    journalExporter = journalExporter,
                    diagnosticsExporter = diagnosticsExporter,
                    operationStore =
                        InMemoryOperationStore(
                            listOf(
                                OperationJournalEntry(
                                    id = 1L,
                                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                                    startedAtEpochMillis = 1L,
                                    status = OperationStatus.Succeeded,
                                ),
                            ),
                        ),
                )
            runCurrent()
            try {
                vm.exportJournal()
                vm.exportDiagnostics()
                runCurrent()
                journalStarted.await()
                diagnosticsStarted.await()

                val exporting = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(exporting.journalExportInProgress)
                assertTrue(exporting.diagnosticsExportInProgress)

                vm.refreshAll()
                runCurrent()

                assertTrue(journalCancelled, "refreshAll() must cancel in-flight journal export via journalExportSlot")
                assertTrue(diagnosticsCancelled, "refreshAll() must cancel in-flight diagnostics export via diagnosticsExportSlot")
                val afterRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterRefresh.journalExportInProgress)
                assertFalse(afterRefresh.diagnosticsExportInProgress)
                assertEquals(null, afterRefresh.errorMessage)
                assertFalse(afterRefresh.lastOutcome.orEmpty().contains("stale-journal.csv"))

                // Fresh exports after refreshAll() still work cleanly.
                vm.exportJournal()
                vm.exportDiagnostics()
                runCurrent()
                val afterFresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterFresh.journalExportInProgress)
                assertFalse(afterFresh.diagnosticsExportInProgress)
                assertTrue(afterFresh.lastOutcome.orEmpty().contains("fresh-support.txt"))
            } finally {
                journalGate.complete(Unit)
                diagnosticsGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun postOperationRefreshClaimsBusyTokenAtomicallyWithoutFlickerAndCancelsOnRefreshAll() =
        runTest {
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val postRefreshStarted = CompletableDeferred<Unit>()
            val postRefreshGate = CompletableDeferred<Unit>()
            val installedCalls = AtomicInteger()
            val fake = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> {
                        val call = installedCalls.incrementAndGet()
                        if (call == 2) {
                            postRefreshStarted.complete(Unit)
                            postRefreshGate.await()
                        }
                        return listOf(remoteCandidate("gradle").copy(description = "call-$call"))
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            val refreshingTransitions = mutableListOf<Boolean>()
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { uiState ->
                        val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                        if (refreshingTransitions.lastOrNull() != ready.isRefreshing) {
                            refreshingTransitions += ready.isRefreshing
                        }
                    }
                }
            try {
                vm.install("gradle", "8.14")
                runCurrent()
                installStarted.await()

                val genBeforeComplete = assertIs<ZephyrUiState.Ready>(vm.state.value)
                installGate.complete(Unit)
                runCurrent()
                postRefreshStarted.await()

                // Between live operation completion and post-operation refresh completion,
                // isRefreshing must never dip to false.
                assertEquals(
                    listOf(false, true),
                    refreshingTransitions,
                    "isRefreshing must stay continuously true from live mutation through post-operation refresh",
                )
                val duringPostRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(duringPostRefresh.isRefreshing)
                assertTrue(duringPostRefresh.liveOperationIds.isEmpty())
                val storageGenBeforeSync = duringPostRefresh.storageInventoryGeneration
                val auditGenBeforeSync = duringPostRefresh.localOnlyAuditGeneration

                postRefreshGate.complete(Unit)
                runCurrent()

                val afterPostRefresh = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterPostRefresh.isRefreshing)
                assertEquals(listOf(false, true, false), refreshingTransitions)
                assertTrue(afterPostRefresh.storageInventoryGeneration > storageGenBeforeSync)
                assertTrue(afterPostRefresh.localOnlyAuditGeneration > auditGenBeforeSync)
                assertTrue(afterPostRefresh.storageInventoryGeneration > genBeforeComplete.storageInventoryGeneration)
                assertEquals("call-2", afterPostRefresh.candidates.single().description)
            } finally {
                observer.cancel()
                installGate.complete(Unit)
                postRefreshGate.complete(Unit)
                vm.close()
            }

            // Part 2: refreshAll() supersedes a queued/in-flight post-operation refresh via postOperationRefreshSlot.
            val refreshBlockStarted = CompletableDeferred<Unit>()
            val refreshBlockGate = CompletableDeferred<Unit>()
            var postOpRefreshCancelled = false
            val part2Calls = AtomicInteger()
            val part2Repo =
                object : SdkmanRepository by FakeSdkmanRepository() {
                    override suspend fun installedCandidates(): List<Candidate> {
                        val call = part2Calls.incrementAndGet()
                        if (call == 2) {
                            refreshBlockStarted.complete(Unit)
                            try {
                                refreshBlockGate.await()
                            } catch (cancelled: CancellationException) {
                                postOpRefreshCancelled = true
                                throw cancelled
                            }
                            return listOf(remoteCandidate("gradle").copy(description = "stale-post-op"))
                        }
                        return listOf(remoteCandidate("gradle").copy(description = "hydrated-$call"))
                    }
                }
            val vm2 = ZephyrViewModel(part2Repo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm2.install("gradle", "8.14")
                runCurrent()
                refreshBlockStarted.await()

                vm2.refreshAll()
                runCurrent()

                assertTrue(postOpRefreshCancelled, "refreshAll() must cancel stale post-operation refresh")
                val ready = assertIs<ZephyrUiState.Ready>(vm2.state.value)
                assertFalse(ready.isRefreshing)
                assertEquals("hydrated-3", ready.candidates.single().description)
            } finally {
                refreshBlockGate.complete(Unit)
                vm2.close()
            }
        }

    @Test
    fun operationCompletedWhileLoadingProjectsReceiptStatusOutcomeAndErrorOnHydration() =
        runTest {
            val selfUpdateStarted = CompletableDeferred<Unit>()
            val selfUpdateGate = CompletableDeferred<Unit>()
            val secondDetectStarted = CompletableDeferred<Unit>()
            val secondDetectGate = CompletableDeferred<Unit>()
            val detectCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus {
                        if (detectCalls.incrementAndGet() == 2) {
                            secondDetectStarted.complete(Unit)
                            secondDetectGate.await()
                        }
                        return fake.detect()
                    }

                    override suspend fun protectedVersions(): Set<ProtectedVersion> {
                        if (detectCalls.get() >= 2) error("protected store warning")
                        return emptySet()
                    }

                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
                        selfUpdateStarted.complete(Unit)
                        selfUpdateGate.await()
                        error("self-update network failure")
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm.checkSdkmanUpdates()
                runCurrent()
                selfUpdateStarted.await()

                // Trigger refreshAll() so _state transitions to Loading while SelfUpdate is still running.
                vm.refreshAll()
                runCurrent()
                secondDetectStarted.await()
                assertIs<ZephyrUiState.Loading>(vm.state.value)

                // Complete SelfUpdate while _state is Loading: receipt must be retained and projected on hydration.
                selfUpdateGate.complete(Unit)
                runCurrent()
                assertIs<ZephyrUiState.Loading>(vm.state.value)

                secondDetectGate.complete(Unit)
                runCurrent()

                val hydrated = assertIs<ZephyrUiState.Ready>(vm.state.value)
                val selfUpdateStatus = assertIs<SdkmanSelfUpdateStatus.Failed>(hydrated.sdkmanStatus.selfUpdateStatus)
                assertTrue(selfUpdateStatus.indeterminate)
                assertTrue(
                    hydrated.errorMessage.orEmpty().contains("protected store warning"),
                    "Startup warning must be preserved when projecting deferred operation completion",
                )
                assertTrue(
                    hydrated.errorMessage
                        .orEmpty()
                        .contains(
                            "SDKMAN home verification and metadata refresh outcome could not be verified: self-update network failure",
                        ),
                    "Deferred operation error must be projected when hydrated Ready publishes",
                )
                assertTrue(hydrated.lastOutcome.orEmpty().contains("self-update network failure"))
            } finally {
                selfUpdateGate.complete(Unit)
                secondDetectGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun ensureCatalogReverifiesMetadataRefreshAfterCheckOnlineAndSubmitGuardsClosedScopeAndLedgerError() =
        runTest {
            // Part 1: Non-empty cached catalog stops without refreshing when a live task starts during checkOnline().
            val connectivityStarted1 = CompletableDeferred<Unit>()
            val connectivityGate1 = CompletableDeferred<Unit>()
            val installGate1 = CompletableDeferred<Unit>()
            val connectivityCalls1 = AtomicInteger()
            val cachedItem = catalogItem("gradle")
            val fake1 =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(100L, listOf(cachedItem)),
                    installGate = installGate1,
                )
            val repo1 =
                object : SdkmanRepository by fake1 {
                    override suspend fun checkConnectivity(): ConnectivityStatus {
                        if (connectivityCalls1.incrementAndGet() == 2) {
                            connectivityStarted1.complete(Unit)
                            connectivityGate1.await()
                        }
                        return fake1.checkConnectivity()
                    }
                }
            val vm1 = ZephyrViewModel(repo1, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm1.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                connectivityStarted1.await()

                // A live operation starts while ensureCatalog() is suspended in checkOnline().
                vm1.install("gradle", "8.14")
                runCurrent()
                connectivityGate1.complete(Unit)
                runCurrent()

                val ready = assertIs<ZephyrUiState.Ready>(vm1.state.value)
                assertEquals(0, fake1.catalogCalls, "Cached catalog must not refresh metadata once a task starts during checkOnline()")
                assertFalse(ready.isCatalogLoading)
                assertTrue(ready.catalogIsCached)
                assertEquals("Showing cached candidate metadata until the running task finishes.", ready.lastOutcome)
            } finally {
                connectivityGate1.complete(Unit)
                installGate1.complete(Unit)
                vm1.close()
            }

            // Part 2: Empty catalog downgrades to refreshMetadata = false when an operation starts during checkOnline().
            val connectivityStarted2 = CompletableDeferred<Unit>()
            val connectivityGate2 = CompletableDeferred<Unit>()
            val installGate2 = CompletableDeferred<Unit>()
            val connectivityCalls2 = AtomicInteger()
            val fake2 = FakeSdkmanRepository(catalogItems = listOf(catalogItem("kotlin")), installGate = installGate2)
            val repo2 =
                object : SdkmanRepository by fake2 {
                    override suspend fun checkConnectivity(): ConnectivityStatus {
                        if (connectivityCalls2.incrementAndGet() == 2) {
                            connectivityStarted2.complete(Unit)
                            connectivityGate2.await()
                        }
                        return fake2.checkConnectivity()
                    }
                }
            val vm2 = ZephyrViewModel(repo2, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm2.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                connectivityStarted2.await()

                vm2.install("gradle", "8.14")
                runCurrent()
                connectivityGate2.complete(Unit)
                runCurrent()

                assertEquals(listOf(false), fake2.catalogRefreshRequests)
                val ready2 = assertIs<ZephyrUiState.Ready>(vm2.state.value)
                assertTrue(ready2.catalogIsCached)
                assertFalse(ready2.isCatalogLoading)
            } finally {
                connectivityGate2.complete(Unit)
                installGate2.complete(Unit)
                vm2.close()
            }

            // Part 3: submitTransaction(Immediate) rejects without calling claimSubmission() when operationLedgerError != null,
            // preserving localOnlyScanProgress, and both confirmTransaction() and submitTransaction() return null after close().
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val java = remoteCandidate("java", CandidateKind.Jdk)
            val vm3 =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(installedCandidate = java, remoteDetail = java),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = unreadableStore,
                )
            runCurrent()
            try {
                vm3.scanLocalOnly()
                runCurrent()
                val beforeSubmit = assertIs<ZephyrUiState.Ready>(vm3.state.value)
                assertNotNull(beforeSubmit.localOnlyScanProgress)
                val auditGenBefore = beforeSubmit.localOnlyAuditGeneration

                assertEquals(null, vm3.install("java", "21-tem"))
                runCurrent()
                val afterRejectedSubmit = assertIs<ZephyrUiState.Ready>(vm3.state.value)
                assertEquals(beforeSubmit.localOnlyScanProgress, afterRejectedSubmit.localOnlyScanProgress)
                assertEquals(auditGenBefore, afterRejectedSubmit.localOnlyAuditGeneration)
                assertEquals(beforeSubmit.operationLedgerError, afterRejectedSubmit.errorMessage)

                // Closed ViewModel: confirmTransaction() and submitTransaction() return null without mutating state.
                vm3.close()
                assertEquals(null, vm3.confirmTransaction())
                assertEquals(null, vm3.install("java", "21-tem"))
            } finally {
                vm3.close()
            }
        }

    @Test
    fun directRequestTransactionCancelsInFlightResumeReviewAndRequestResumeRejectsWhenBusyOrReviewing() =
        runTest {
            val reviewStarted = CompletableDeferred<Unit>()
            val reviewGate = CompletableDeferred<Unit>()
            var reviewCancelled = false
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val interrupted =
                OperationJournalEntry(
                    id = 77L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val fake =
                FakeSdkmanRepository(
                    satisfactionReader = {
                        reviewStarted.complete(Unit)
                        try {
                            reviewGate.await()
                            CommandSatisfaction.Unsatisfied
                        } catch (cancelled: CancellationException) {
                            reviewCancelled = true
                            throw cancelled
                        }
                    },
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        storageStarted.complete(Unit)
                        storageGate.await()
                        return fake.storageInventory(candidates)
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                )
            runCurrent()
            try {
                // 1. Direct requestTransaction() cancels an in-flight requestResumeOperation().
                vm.requestResumeOperation(77L)
                runCurrent()
                reviewStarted.await()

                val directTx = SdkmanTransaction.Uninstall("kotlin", "2.0.0")
                vm.requestTransaction(directTx)
                runCurrent()

                assertTrue(reviewCancelled, "Direct requestTransaction() must cancel in-flight resumeReviewSlot")
                assertEquals(directTx, assertIs<ZephyrUiState.Ready>(vm.state.value).pendingTransaction)

                // 2. requestResumeOperation() while a pendingTransaction is open rejects before calling reviewRemaining().
                val satisfactionBefore = fake.commandSatisfactionCalls
                vm.requestResumeOperation(77L)
                runCurrent()
                assertEquals(satisfactionBefore, fake.commandSatisfactionCalls)
                assertTrue(
                    assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage.orEmpty().contains("pending transaction review"),
                )

                vm.dismissTransaction()
                runCurrent()

                // 3. requestResumeOperation() while storageScanInProgress is true rejects with busy message.
                vm.refreshStorage()
                runCurrent()
                storageStarted.await()

                vm.requestResumeOperation(77L)
                runCurrent()
                assertEquals(satisfactionBefore, fake.commandSatisfactionCalls)
                assertTrue(
                    assertIs<ZephyrUiState.Ready>(vm.state.value).errorMessage.orEmpty().contains("running task"),
                )
                storageGate.complete(Unit)
                runCurrent()
            } finally {
                reviewGate.complete(Unit)
                storageGate.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun activityLedgerPostHydrationBufferedAckDoesNotAcknowledgeCollidingDiskEventAndAutoPersists() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val persistScope = CoroutineScope(SupervisorJob() + dispatcher)
            val secondLoadStarted = CompletableDeferred<Unit>()
            val secondLoadGate = CompletableDeferred<Unit>()
            val loadCalls = AtomicInteger()
            val savedSnapshots = CopyOnWriteArrayList<List<ActivityEvent>>()
            val initialDisk = listOf(ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial event"))
            val reloadedDisk =
                listOf(
                    ActivityEvent(1L, 100L, ActivitySeverity.Info, "Initial event"),
                    ActivityEvent(2L, 200L, ActivitySeverity.Warning, "External disk event #2", acknowledged = false),
                )
            val store =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> =
                        if (loadCalls.incrementAndGet() == 1) {
                            initialDisk
                        } else {
                            secondLoadStarted.complete(Unit)
                            secondLoadGate.await()
                            reloadedDisk
                        }

                    override suspend fun save(events: List<ActivityEvent>) {
                        savedSnapshots += events
                    }
                }
            val controller = ActivityLedgerController(store, persistScope)
            try {
                // Hydrate once (nextActivityId becomes 2L, hydrated = true).
                assertEquals(1, controller.reload().value.size)

                // Start a post-hydration reload.
                controller.beginReload()
                val reloadDeferred = async { controller.reload() }
                runCurrent()
                secondLoadStarted.await()

                // Record a buffered event whose temporary ID is 2L (colliding with reloadedDisk's event #2)
                // and acknowledge that buffered event while reload() is suspended.
                controller.record("Buffered local event", ActivitySeverity.Info, 300L, null)
                assertTrue(controller.acknowledge(2L))

                secondLoadGate.complete(Unit)
                val merged = reloadDeferred.await().value
                runCurrent()

                val diskEvent = merged.first { it.message == "External disk event #2" }
                val bufferedEvent = merged.first { it.message == "Buffered local event" }
                assertFalse(
                    diskEvent.acknowledged,
                    "Acknowledging a post-hydration buffered event must never acknowledge an unrelated colliding disk event",
                )
                assertTrue(bufferedEvent.acknowledged)
                assertTrue(bufferedEvent.id != diskEvent.id)

                // Direct acknowledgeFirstUnacknowledged() persists automatically without external persistAsync().
                val savesBefore = savedSnapshots.size
                assertTrue(controller.acknowledgeFirstUnacknowledged())
                runCurrent()
                assertTrue(savedSnapshots.size > savesBefore, "acknowledgeFirstUnacknowledged() must invoke persistAsync()")
            } finally {
                secondLoadGate.complete(Unit)
                persistScope.cancel()
            }
        }

    @Test
    fun checkOnlineFencesStaleConnectivityGenerationAndRefreshAllCancelsUnstartedBusyRefreshes() =
        runTest {
            // Part 1: checkOnline() without an explicit connectivityGeneration must not overwrite a newer refreshConnectivity().
            val firstCheckStarted = CompletableDeferred<Unit>()
            val firstCheckGate = CompletableDeferred<Unit>()
            val checkCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val repo =
                object : SdkmanRepository by fake {
                    override suspend fun checkConnectivity(): ConnectivityStatus =
                        when (checkCalls.incrementAndGet()) {
                            1 -> {
                                testConnectivity(ConnectivityOutcome.Online)
                            }

                            2 -> {
                                firstCheckStarted.complete(Unit)
                                firstCheckGate.await()
                                testConnectivity(ConnectivityOutcome.Service)
                            }

                            else -> {
                                testConnectivity(ConnectivityOutcome.Online)
                            }
                        }
                }
            val vm = ZephyrViewModel(repo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // Trigger checkOnline() without connectivityGeneration via BrowseSdks -> ensureCatalog().
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                firstCheckStarted.await()

                // While ensureCatalog()'s checkOnline() is suspended, user starts refreshConnectivity() (bumping connectivitySlot).
                vm.refreshConnectivity()
                runCurrent()
                assertEquals(
                    ConnectivityState.Checking,
                    assertIs<ZephyrUiState.Ready>(vm.state.value).connectivityStatus.state,
                )

                // Unblock the stale checkOnline() (which returns Offline/Service): it must NOT publish Offline.
                val observedStates = mutableListOf<ConnectivityState>()
                val observer =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        vm.state.collect { uiState ->
                            val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                            observedStates += ready.connectivityStatus.state
                        }
                    }
                try {
                    firstCheckGate.complete(Unit)
                    runCurrent()
                    assertFalse(
                        ConnectivityState.Offline in observedStates,
                        "Stale checkOnline() must not overwrite connectivityStatus after connectivitySlot advanced",
                    )
                    assertEquals(
                        ConnectivityState.Online,
                        assertIs<ZephyrUiState.Ready>(vm.state.value).connectivityStatus.state,
                    )
                } finally {
                    observer.cancel()
                }
            } finally {
                firstCheckGate.complete(Unit)
                vm.close()
            }

            // Part 2: refreshAll() cancels unstarted setVersionProtected / refreshInstalled / refreshIntegrity jobs.
            val part2Fake = FakeSdkmanRepository()
            val integrityCalls = AtomicInteger()
            val part2Repo =
                object : SdkmanRepository by part2Fake {
                    override suspend fun integrityChecks(): List<IntegrityCheck> {
                        integrityCalls.incrementAndGet()
                        return part2Fake.integrityChecks()
                    }
                }
            val vm2 = ZephyrViewModel(part2Repo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                val installedBefore = part2Fake.installedCandidatesCalls
                val integrityBefore = integrityCalls.get()

                // Queue unstarted busy refresh jobs, then immediately call refreshAll() before runCurrent().
                vm2.setVersionProtected("gradle", "8.14", true)
                vm2.refreshInstalled()
                vm2.refreshIntegrity()
                vm2.refreshAll()
                runCurrent()

                assertEquals(0, part2Fake.setVersionProtectedCalls, "Unstarted setVersionProtected must be cancelled by refreshAll()")
                assertEquals(
                    installedBefore + 1,
                    part2Fake.installedCandidatesCalls,
                    "Only refreshAll() hydration should read installedCandidates(), not the cancelled refreshInstalled()",
                )
                assertEquals(
                    integrityBefore + 1,
                    integrityCalls.get(),
                    "Only refreshAll() hydration should read integrityChecks(), not the cancelled refreshIntegrity()",
                )
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm2.state.value).errorMessage)
            } finally {
                vm2.close()
            }
        }

    @Test
    fun hasPendingOperationPersistenceAndRetryOperationPersistenceIfNeededDelegateCleanly() =
        runTest {
            val saveCalls = AtomicInteger()
            var failNextSave = false
            val stored = AtomicReference<List<OperationJournalEntry>>(emptyList())
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = stored.get()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls.incrementAndGet()
                        if (failNextSave) {
                            failNextSave = false
                            error("disk temporarily unavailable")
                        }
                        stored.set(entries)
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                // Clean state: no pending persistence; retryOperationPersistenceIfNeeded() is a no-op returning true.
                assertFalse(vm.hasPendingOperationPersistence())
                val savesBefore = saveCalls.get()
                assertTrue(vm.retryOperationPersistenceIfNeeded())
                assertEquals(savesBefore, saveCalls.get(), "retryOperationPersistenceIfNeeded() must not rewrite clean storage")

                // Trigger a save failure -> pending persistence becomes true.
                failNextSave = true
                vm.install("gradle", "8.14")
                runCurrent()
                assertTrue(vm.hasPendingOperationPersistence())
                assertNotNull(assertIs<ZephyrUiState.Ready>(vm.state.value).operationLedgerError)

                // retryOperationPersistenceIfNeeded() persists and projects cleared ledger error.
                assertTrue(vm.retryOperationPersistenceIfNeeded())
                assertFalse(vm.hasPendingOperationPersistence())
                assertEquals(null, assertIs<ZephyrUiState.Ready>(vm.state.value).operationLedgerError)
            } finally {
                vm.close()
            }
        }

    @Test
    fun estimateDiskImpactFailureFallsBackToUnknownAndReviewRemainingFailureOrRejectionSurfacesBanner() =
        runTest {
            val interrupted =
                OperationJournalEntry(
                    id = 88L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = PlannedSdkmanCommand(SdkmanCommandAction.Install, "gradle", "8.14"),
                                status = OperationStepStatus.Interrupted,
                            ),
                        ),
                )
            var failClock = false
            var failSave = false
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate = error("statvfs failed")

                    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction =
                        CommandSatisfaction.Satisfied
                }
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(interrupted)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSave) error("ledger save failed")
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                    clock = {
                        if (failClock) error("clock probe crashed")
                        1_000L
                    },
                )
            runCurrent()
            try {
                // 1. estimateDiskImpact() throwing falls back to Unknown confidence/kind and still opens review.
                val tx = SdkmanTransaction.Uninstall("gradle", "8.14")
                vm.requestTransaction(tx)
                runCurrent()
                val afterEstimate = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(tx, afterEstimate.pendingTransaction)
                val estimate = assertNotNull(afterEstimate.pendingTransactionDiskImpact)
                assertEquals(DiskImpactKind.Unknown, estimate.kind)
                assertEquals(EstimateConfidence.Unknown, estimate.confidence)
                assertTrue(estimate.explanation.contains("statvfs failed"))

                vm.dismissTransaction()
                runCurrent()

                // 2. reviewRemaining() returning OperationReview.Rejected (missing task ID) surfaces banner.
                vm.requestResumeOperation(999L)
                runCurrent()
                val afterMissing = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterMissing.pendingTransaction)
                assertEquals("Task not found.", afterMissing.errorMessage)

                // 3. reviewRemaining() returning OperationReview.Rejected (reconciliation save failure) surfaces banner.
                failSave = true
                vm.requestResumeOperation(88L)
                runCurrent()
                val afterSaveReject = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterSaveReject.pendingTransaction)
                assertTrue(
                    afterSaveReject.errorMessage.orEmpty().contains("Task reconciliation could not be saved") ||
                        afterSaveReject.errorMessage.orEmpty().contains("ledger save failed"),
                )
                failSave = false
                assertTrue(vm.retryOperationPersistenceIfNeeded())

                // 4. clock failure during reviewRemaining() falls back to start time without failing the review.
                failClock = true
                vm.requestResumeOperation(88L)
                runCurrent()
                val afterClockFault = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(null, afterClockFault.pendingTransaction)
                assertEquals(null, afterClockFault.errorMessage)
                val reconciled = afterClockFault.operationJournal.single { it.id == 88L }
                assertEquals(OperationStatus.Succeeded, reconciled.status)
                assertEquals(interrupted.startedAtEpochMillis, reconciled.completedAtEpochMillis)
                assertEquals(interrupted.startedAtEpochMillis, reconciled.steps.single().completedAtEpochMillis)
            } finally {
                vm.close()
            }
        }

    @Test
    fun admittedOperationRetainsBusyTokenAcrossCompletionWithoutFlickerAndPreservesNewerBatchProgress() =
        runTest {
            // Part 1: Failed RefreshMetadata (!claimRefresh) retains submissionToken until operationCompleted()
            // and never flickers isRefreshing to false while liveOperationIds clears before operationCompleted().
            val metadataStarted = CompletableDeferred<Unit>()
            val metadataGate = CompletableDeferred<Unit>()
            val fake = FakeSdkmanRepository()
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun refreshCandidateMetadata(): CommandOutcome {
                        metadataStarted.complete(Unit)
                        metadataGate.await()
                        return CommandOutcome(false, "metadata refresh failed")
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            val refreshingTransitions = mutableListOf<Boolean>()
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { uiState ->
                        val ready = uiState as? ZephyrUiState.Ready ?: return@collect
                        if (refreshingTransitions.lastOrNull() != ready.isRefreshing) {
                            refreshingTransitions += ready.isRefreshing
                        }
                    }
                }
            try {
                vm.refreshMetadata()
                runCurrent()
                metadataStarted.await()

                val whileLive = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(whileLive.isRefreshing)
                assertTrue(whileLive.viewModelBusyTokens.isNotEmpty(), "Per-operation completion token must remain held while live")

                metadataGate.complete(Unit)
                runCurrent()

                val settled = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(settled.isRefreshing)
                assertTrue(settled.viewModelBusyTokens.isEmpty())
                assertEquals(listOf(false, true, false), refreshingTransitions)
            } finally {
                observer.cancel()
                metadataGate.complete(Unit)
                vm.close()
            }

            // Part 2: When an earlier batch finishes and a second queued batch is already admitted,
            // operationCompleted() must not overwrite the newer batch's progress with the older entry.
            val firstInstallStarted = CompletableDeferred<Unit>()
            val firstInstallGate = CompletableDeferred<Unit>()
            val secondInstallStarted = CompletableDeferred<Unit>()
            val secondInstallGate = CompletableDeferred<Unit>()
            val installCount = AtomicInteger()
            val batchRepo =
                object : SdkmanRepository by FakeSdkmanRepository() {
                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        when (installCount.incrementAndGet()) {
                            1 -> {
                                firstInstallStarted.complete(Unit)
                                firstInstallGate.await()
                            }

                            2 -> {
                                secondInstallStarted.complete(Unit)
                                secondInstallGate.await()
                            }
                        }
                        return CommandOutcome(true, "Installed $candidate $version")
                    }
                }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val coordinator =
                TransactionCoordinator(
                    repository = batchRepo,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var cleanup: (() -> Unit)? = null
                            try {
                                block { cleanup = it }
                            } finally {
                                cleanup?.invoke()
                            }
                        }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()
                coordinator.startStateProjection()
                val batch1 = SdkmanTransaction.BatchInstall(listOf(InstallTarget("gradle", "8.14")))
                val batch2 = SdkmanTransaction.BatchInstall(listOf(InstallTarget("maven", "3.9.9")))
                coordinator.submitTransaction(batch1)
                coordinator.submitTransaction(batch2)
                runCurrent()
                firstInstallStarted.await()

                firstInstallGate.complete(Unit)
                runCurrent()
                secondInstallStarted.await()

                val duringSecond = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(
                    listOf(InstallTarget("maven", "3.9.9")),
                    duringSecond.batchInstallProgress.map { it.target },
                    "Newer queued batch progress must not be overwritten by earlier completion",
                )

                secondInstallGate.complete(Unit)
                runCurrent()
                val afterBoth = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(afterBoth.isRefreshing)
                assertTrue(afterBoth.viewModelBusyTokens.isEmpty())
            } finally {
                firstInstallGate.complete(Unit)
                secondInstallGate.complete(Unit)
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun preAdmissionAndLiveBusyTokensSurviveRefreshAllAndPendingReceiptsAreClearedOnMissingAndIdempotent() =
        runTest {
            // Part 1: Pre-admission busy token survives refreshAll() (Ready -> Loading -> Ready) and clears on rejection.
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            var rejectSave = false
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                        if (rejectSave) error("admission save failed")
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = store,
                )
            runCurrent()
            try {
                val admission = assertNotNull(vm.install("gradle", "8.14"))
                runCurrent()
                saveStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).viewModelBusyTokens.isNotEmpty())

                vm.refreshAll()
                runCurrent()

                val hydratedWhileAdmitting = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(
                    hydratedWhileAdmitting.viewModelBusyTokens.isNotEmpty(),
                    "Active pre-admission busy token must survive refreshAll() hydration",
                )
                assertTrue(hydratedWhileAdmitting.isRefreshing)

                rejectSave = true
                saveGate.complete(Unit)
                runCurrent()

                assertIs<OperationAdmission.Rejected>(admission.await())
                val afterReject = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterReject.isRefreshing)
                assertTrue(afterReject.viewModelBusyTokens.isEmpty())
            } finally {
                saveGate.complete(Unit)
                vm.close()
            }

            // Part 2: pendingCompletedEntry is cleared on SdkmanMissing transitions so later recovery starts clean.
            val selfUpdateStarted = CompletableDeferred<Unit>()
            val selfUpdateGate = CompletableDeferred<Unit>()
            val missingDetectStarted = CompletableDeferred<Unit>()
            val missingDetectGate = CompletableDeferred<Unit>()
            val detectCalls = AtomicInteger()
            val fake = FakeSdkmanRepository()
            val missingRepo =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus =
                        when (detectCalls.incrementAndGet()) {
                            2 -> {
                                missingDetectStarted.complete(Unit)
                                missingDetectGate.await()
                                SdkmanStatus(isInstalled = false, home = null, reason = "SDKMAN removed")
                            }

                            else -> {
                                fake.detect()
                            }
                        }

                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
                        selfUpdateStarted.complete(Unit)
                        selfUpdateGate.await()
                        return SdkmanSelfUpdateStatus.Failed("stale failure")
                    }
                }
            val missingVm = ZephyrViewModel(missingRepo, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                missingVm.checkSdkmanUpdates()
                runCurrent()
                selfUpdateStarted.await()

                missingVm.refreshAll()
                runCurrent()
                missingDetectStarted.await()
                assertIs<ZephyrUiState.Loading>(missingVm.state.value)

                // Complete SelfUpdate while Loading -> sets pendingCompletedEntry.
                selfUpdateGate.complete(Unit)
                runCurrent()

                // Transition to SdkmanMissing -> must clear pendingCompletedEntry.
                missingDetectGate.complete(Unit)
                runCurrent()
                assertIs<ZephyrUiState.SdkmanMissing>(missingVm.state.value)

                // Subsequent refreshAll() recovers to Ready without applying the cleared pre-missing receipt.
                missingVm.refreshAll()
                runCurrent()
                val recovered = assertIs<ZephyrUiState.Ready>(missingVm.state.value)
                assertEquals(null, recovered.errorMessage)
                assertEquals(SdkmanSelfUpdateStatus.NotChecked, recovered.sdkmanStatus.selfUpdateStatus)
            } finally {
                selfUpdateGate.complete(Unit)
                missingDetectGate.complete(Unit)
                missingVm.close()
            }

            // Part 3: withCompletedOperationReceipt is idempotent on compound error strings.
            val failedEntry =
                OperationJournalEntry(
                    id = 77L,
                    transaction = SdkmanTransaction.SelfUpdate,
                    startedAtEpochMillis = 1L,
                    completedAtEpochMillis = 2L,
                    status = OperationStatus.Failed,
                    outcome = "network error",
                )
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = "Ledger warning. Startup warning.",
                    lastOutcome = null,
                    operationLedgerError = "Ledger warning.",
                )
            val once = baseReady.withCompletedOperationReceipt(failedEntry, ledgerFailure = "Ledger warning.")
            val twice = once.withCompletedOperationReceipt(failedEntry, ledgerFailure = "Ledger warning.")
            assertEquals(once.errorMessage, twice.errorMessage)
            assertEquals(
                "Ledger warning. Startup warning. SDKMAN home verification and metadata refresh failed: network error",
                twice.errorMessage,
            )
        }

    @Test
    fun warmCachedCatalogRetryPreservesCachedFlagAndTimestampWhenMetadataRefreshFails() {
        val cachedItem = catalogItem("gradle")
        val repository =
            FakeSdkmanRepository(
                cachedCatalog = CandidateMetadataCache(123_456L, listOf(cachedItem)),
                catalogItems = listOf(cachedItem),
                catalogFailuresBeforeSuccess = 1,
            )
        val viewModel =
            ZephyrViewModel(
                repository = repository,
                dispatcher = testScope(),
                readRetryDelaysMillis = listOf(0),
            )
        try {
            viewModel.navigate(ZephyrRoute.BrowseSdks)

            assertEquals(listOf(true, false), repository.catalogRefreshRequests)
            val ready = assertIs<ZephyrUiState.Ready>(viewModel.state.value)
            assertTrue(ready.catalogIsCached, "Retry serving disk cache must not falsely mark a warm cache fresh")
            assertEquals(123_456L, ready.catalogCachedAtEpochMillis)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun routeTriggeredStorageScanQueuesBehindActiveReadsAndCancelsCleanlyWhenLeavingStorage() =
        runTest {
            val catalogStarted = CompletableDeferred<Unit>()
            val catalogGate = CompletableDeferred<Unit>()
            val storageStarted = CompletableDeferred<Unit>()
            val storageGate = CompletableDeferred<Unit>()
            val storageCalls = AtomicInteger()
            val expectedInventory =
                StorageInventory(
                    versions =
                        listOf(
                            VersionStorage(
                                candidate = "gradle",
                                candidateDisplayName = "Gradle",
                                version = "8.14",
                                measurement = StorageMeasurement.Exact(1024),
                                isDefault = true,
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    scannedAtEpochMillis = 1_000L,
                )
            val fake = FakeSdkmanRepository(storageInventory = expectedInventory)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
                        catalogStarted.complete(Unit)
                        catalogGate.await()
                        return listOf(catalogItem("gradle"))
                    }

                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        val call = storageCalls.incrementAndGet()
                        if (call == 2) {
                            storageStarted.complete(Unit)
                            storageGate.await()
                        }
                        return expectedInventory
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // 1. Navigating to Storage while ensureCatalog() holds operationMutex queues and runs the scan.
                vm.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                catalogStarted.await()

                vm.navigate(ZephyrRoute.Storage)
                runCurrent()
                assertEquals(0, storageCalls.get())

                catalogGate.complete(Unit)
                runCurrent()

                val afterQueuedScan = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.Storage, afterQueuedScan.route)
                assertEquals(1, storageCalls.get())
                assertEquals(expectedInventory, afterQueuedScan.storageInventory)
                assertFalse(afterQueuedScan.storageScanInProgress)

                // 2. Navigating to Storage again starts call #2 (gated); manual duplicate click is refused,
                // and leaving Storage cancels the in-flight route-scoped scan cleanly.
                vm.navigate(ZephyrRoute.Overview)
                runCurrent()
                vm.navigate(ZephyrRoute.Storage)
                runCurrent()
                storageStarted.await()
                assertTrue(assertIs<ZephyrUiState.Ready>(vm.state.value).storageScanInProgress)

                // Manual duplicate click while route scan holds mutex must be ignored.
                vm.refreshStorage()
                runCurrent()
                assertEquals(2, storageCalls.get())

                vm.navigate(ZephyrRoute.Overview)
                runCurrent()
                val afterLeave = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.Overview, afterLeave.route)
                assertFalse(afterLeave.storageScanInProgress)

                storageGate.complete(Unit)
                runCurrent()
                assertEquals(2, storageCalls.get())
            } finally {
                catalogGate.complete(Unit)
                storageGate.complete(Unit)
                vm.close()
            }

            // 3. Navigating away from Storage BEFORE a queued route scan acquires operationMutex cancels it cleanly.
            val catalogStarted2 = CompletableDeferred<Unit>()
            val catalogGate2 = CompletableDeferred<Unit>()
            val storageCalls2 = AtomicInteger()
            val repo2 =
                object : SdkmanRepository by FakeSdkmanRepository(storageInventory = expectedInventory) {
                    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
                        catalogStarted2.complete(Unit)
                        catalogGate2.await()
                        return listOf(catalogItem("gradle"))
                    }

                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        storageCalls2.incrementAndGet()
                        return expectedInventory
                    }
                }
            val vm2 = ZephyrViewModel(repo2, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                vm2.navigate(ZephyrRoute.BrowseSdks)
                runCurrent()
                catalogStarted2.await()

                vm2.navigate(ZephyrRoute.Storage)
                runCurrent()
                vm2.navigate(ZephyrRoute.Overview)
                runCurrent()

                catalogGate2.complete(Unit)
                runCurrent()
                assertEquals(0, storageCalls2.get(), "Queued route storage scan must be cancelled on leaving Storage")
                assertFalse(assertIs<ZephyrUiState.Ready>(vm2.state.value).storageScanInProgress)
            } finally {
                catalogGate2.complete(Unit)
                vm2.close()
            }
        }

    @Test
    fun browseJdksOfflineCachedCatalogDoesNotClearDetailFailure() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex()
            val cachedItem = catalogItem("java")
            val repository =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(100L, listOf(cachedItem)),
                    connectivity = testConnectivity(ConnectivityOutcome.Service),
                )
            val initialReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.BrowseJdks,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = listOf(cachedItem),
                    catalogCachedAtEpochMillis = 100L,
                    catalogIsCached = true,
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(initialReady)
            val reads =
                ViewModelReadCoordinator(
                    repository = repository,
                    journalExporter = FakeOperationJournalExporter(),
                    diagnosticsExporter = FakeDiagnosticsExporter(),
                    readRetryDelaysMillis = emptyList(),
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    currentOperationState = { OperationCoordinatorState() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var afterUnlock: (() -> Unit)? = null
                            operationMutex.lock()
                            try {
                                try {
                                    block { afterUnlock = it }
                                } finally {
                                    operationMutex.unlock()
                                }
                            } finally {
                                afterUnlock?.invoke()
                            }
                        }
                    },
                    beginRefresh = { null },
                    releaseBusyToken = {},
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onFail = { message, _, shouldPublish ->
                        state.updateReady { ready ->
                            if (shouldPublish(ready)) ready.withErrorMessage(message) else ready
                        }
                    },
                )
            try {
                // Run loadDetail("java") before ensureCatalog() (simulating Dispatchers.Default mutex ordering).
                reads.loadDetail("java", trigger = DetailLoadTrigger.PairedNavigation)
                reads.ensureCatalog()
                runCurrent()

                val settled = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(
                    "Version loading requires the SDKMAN service, but Zephyr is offline.",
                    settled.errorMessage,
                )
                assertEquals("Showing cached candidate metadata while offline.", settled.lastOutcome)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun exportFailureClearsBusyFlagRecordsActivityAndRespectsLiveLedgerFailure() =
        runTest {
            val failingJournalExporter =
                object : OperationJournalExporter {
                    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult = error("journal disk full")
                }
            val failingDiagnosticsExporter =
                object : DiagnosticsExporter {
                    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult = error("bundle disk full")
                }
            val entry = OperationJournalEntry(1, SdkmanTransaction.Install("gradle", "8.14"), 1L, 2L, OperationStatus.Succeeded, "Done")
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    journalExporter = failingJournalExporter,
                    diagnosticsExporter = failingDiagnosticsExporter,
                    operationStore = InMemoryOperationStore(listOf(entry)),
                )
            runCurrent()
            try {
                vm.exportJournal()
                vm.exportDiagnostics()
                runCurrent()

                val afterFail = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterFail.journalExportInProgress)
                assertFalse(afterFail.diagnosticsExportInProgress)
                assertTrue(
                    afterFail.activityEvents.any {
                        it.severity == ActivitySeverity.Error &&
                            it.message.contains("Operation journal export failed: journal disk full")
                    },
                )
                assertTrue(
                    afterFail.activityEvents.any {
                        it.severity == ActivitySeverity.Error &&
                            it.message.contains("Support bundle export failed: bundle disk full")
                    },
                )
            } finally {
                vm.close()
            }

            // With an unreadable ledger, export failure still clears busy and records activity while preserving ledgerFailure.
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val ledgerVm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    diagnosticsExporter = failingDiagnosticsExporter,
                    operationStore = unreadableStore,
                )
            runCurrent()
            try {
                val ledgerError = requireNotNull(assertIs<ZephyrUiState.Ready>(ledgerVm.state.value).operationLedgerError)
                ledgerVm.exportDiagnostics()
                runCurrent()

                val afterFail = assertIs<ZephyrUiState.Ready>(ledgerVm.state.value)
                assertFalse(afterFail.diagnosticsExportInProgress)
                assertEquals(ledgerError, afterFail.errorMessage)
                assertTrue(
                    afterFail.activityEvents.any {
                        it.severity == ActivitySeverity.Error &&
                            it.message.contains("Support bundle export failed: bundle disk full")
                    },
                )
            } finally {
                ledgerVm.close()
            }
        }

    @Test
    fun transactionCoordinatorChecksLiveLedgerFailureAndSuppressesScheduledRefreshRejectionError() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                    operationLedgerError = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val tokenCounter = AtomicInteger(1)
            val repository = FakeSdkmanRepository()
            val coordinator =
                TransactionCoordinator(
                    repository = repository,
                    operationStore = unreadableStore,
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block -> scope.launch(start = start) { block {} } },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                // Initialize populates currentState.ledgerFailure WITHOUT projecting operationLedgerError onto Ready yet.
                coordinator.initialize()
                val liveLedgerError = requireNotNull(coordinator.currentState.ledgerFailure)
                assertEquals(null, assertIs<ZephyrUiState.Ready>(state.value).operationLedgerError)

                // requestTransaction blocks using currentState.ledgerFailure.
                coordinator.requestTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                assertEquals(null, assertIs<ZephyrUiState.Ready>(state.value).pendingTransaction)
                assertEquals(liveLedgerError, assertIs<ZephyrUiState.Ready>(state.value).errorMessage)

                // confirmTransaction blocks and clears pending review using currentState.ledgerFailure.
                state.value =
                    baseReady.copy(
                        pendingTransaction = SdkmanTransaction.Install("gradle", "8.14"),
                        errorMessage = null,
                    )
                assertEquals(null, coordinator.confirmTransaction())
                assertEquals(null, assertIs<ZephyrUiState.Ready>(state.value).pendingTransaction)
                assertEquals(liveLedgerError, assertIs<ZephyrUiState.Ready>(state.value).errorMessage)

                // refreshMetadataIfIdle skips when currentState.ledgerFailure is non-null.
                state.value = baseReady.copy(errorMessage = null)
                coordinator.refreshMetadataIfIdle()
                runCurrent()
                assertEquals(0, repository.metadataRefreshCalls)
                assertEquals(null, assertIs<ZephyrUiState.Ready>(state.value).errorMessage)

                // submitTransaction blocks and surfaces currentState.ledgerFailure.
                assertEquals(null, coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14")))
                assertEquals(liveLedgerError, assertIs<ZephyrUiState.Ready>(state.value).errorMessage)
            } finally {
                coordinator.close()
                scope.cancel()
            }

            // ScheduledMetadataRefresh rejected because coordinator is closing (no ledgerFailure) suppresses errorMessage.
            val checkOnlineStarted = CompletableDeferred<Unit>()
            val checkOnlineGate = CompletableDeferred<Unit>()
            val scheduledScope = CoroutineScope(SupervisorJob() + dispatcher)
            val scheduledState = MutableStateFlow<ZephyrUiState>(baseReady)
            val scheduledCoordinator =
                TransactionCoordinator(
                    repository = FakeSdkmanRepository(),
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = scheduledState,
                    workScope = scheduledScope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block -> scheduledScope.launch(start = start) { block {} } },
                    checkOnline = {
                        checkOnlineStarted.complete(Unit)
                        checkOnlineGate.await()
                        true
                    },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                scheduledCoordinator.initialize()
                scheduledCoordinator.refreshMetadataIfIdle()
                runCurrent()
                checkOnlineStarted.await()

                // Close OperationCoordinator while checkOnline is suspended so submission is Rejected without ledgerFailure.
                scheduledCoordinator.close()
                checkOnlineGate.complete(Unit)
                runCurrent()

                val afterRejection = assertIs<ZephyrUiState.Ready>(scheduledState.value)
                assertEquals(null, afterRejection.errorMessage)
                assertTrue(afterRejection.viewModelBusyTokens.isEmpty())
            } finally {
                checkOnlineGate.complete(Unit)
                scheduledCoordinator.close()
                scheduledScope.cancel()
            }
        }

    @Test
    fun shutdownAndJoinHandlesZeroBudgetExplicitlyAndDistinguishesPersistFailureFromTimeout() =
        runTest {
            // 1. Non-positive budget (0L) executes shutdown checks explicitly without short-circuiting via withTimeoutOrNull(0L).
            val idleVm = ZephyrViewModel(FakeSdkmanRepository(), StandardTestDispatcher(testScheduler))
            runCurrent()
            idleVm.close()
            runCurrent()
            assertTrue(
                idleVm.shutdownAndJoin(timeoutMillis = 0L),
                "An already-closed idle ViewModel must succeed with a 0ms shutdown budget",
            )

            // 2. Synchronous activity persistence failure returns false cleanly and maps to PersistFailed (not TimedOut).
            val failingActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = emptyList()

                    override suspend fun save(events: List<ActivityEvent>) {
                        error("disk read-only")
                    }
                }
            val persistScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val controller = ActivityLedgerController(failingActivityStore, persistScope)
            try {
                controller.reload()
                controller.record("Important event", ActivitySeverity.Info, 100L, null)
                runCurrent()
                assertEquals(
                    ActivityLedgerController.DrainOutcome.PersistFailed,
                    controller.drainPersistenceOutcome(5_000L),
                )
            } finally {
                persistScope.cancel()
            }

            val failingVm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = failingActivityStore,
                )
            runCurrent()
            try {
                failingVm.install("gradle", "8.14")
                runCurrent()
                assertFalse(failingVm.shutdownAndJoin(timeoutMillis = 5_000L))
            } finally {
                failingVm.close()
            }
        }

    @Test
    fun activityLedgerCoalescesQueuedSavesAndAdvancesPersistedRevisionOnCleanReload() =
        runTest {
            val firstSaveStarted = CompletableDeferred<Unit>()
            val firstSaveGate = CompletableDeferred<Unit>()
            val saveCalls = AtomicInteger()
            var failSaves = false
            val savedSnapshots = CopyOnWriteArrayList<List<ActivityEvent>>()
            val store =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = savedSnapshots.lastOrNull().orEmpty()

                    override suspend fun save(events: List<ActivityEvent>) {
                        val call = saveCalls.incrementAndGet()
                        if (call == 1) {
                            firstSaveStarted.complete(Unit)
                            firstSaveGate.await()
                        }
                        if (failSaves) error("transient write error")
                        savedSnapshots += events
                    }
                }
            val persistScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val controller = ActivityLedgerController(store, persistScope)
            try {
                controller.reload()
                // Queue 4 rapid records while save #1 is gated: remaining 3 must coalesce into a single save.
                controller.record("Event 1", ActivitySeverity.Info, 1L, null)
                runCurrent()
                firstSaveStarted.await()
                controller.record("Event 2", ActivitySeverity.Info, 2L, null)
                controller.record("Event 3", ActivitySeverity.Info, 3L, null)
                controller.record("Event 4", ActivitySeverity.Info, 4L, null)
                firstSaveGate.complete(Unit)
                runCurrent()

                assertEquals(2, saveCalls.get(), "Queued saves already covered by persistedRevision must short-circuit")
                assertEquals(4, savedSnapshots.last().size)

                // A failed save leaves persistedRevision behind requestedRevision; clean reload advances persistedRevision.
                failSaves = true
                controller.record("Event 5", ActivitySeverity.Info, 5L, null)
                runCurrent()
                val callsBeforeReload = saveCalls.get()
                assertFalse(controller.drainPersistence(0L))

                failSaves = false
                controller.beginReload()
                controller.reload()
                assertTrue(
                    controller.drainPersistence(0L),
                    "Clean reload without unpersisted buffered/acked changes must advance persistedRevision",
                )
                assertEquals(callsBeforeReload, saveCalls.get(), "Clean reload must not trigger a redundant save")
            } finally {
                firstSaveGate.complete(Unit)
                persistScope.cancel()
            }
        }

    @Test
    fun selfUpdateReceiptProjectionPropagatesIndeterminateAndHonestWording() {
        val baseReady =
            ZephyrUiState.Ready(
                sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                route = ZephyrRoute.Overview,
                previousRoute = null,
                candidates = emptyList(),
                catalog = emptyList(),
                selectedCandidate = null,
                isRefreshing = false,
                isCatalogLoading = false,
                localOnlyScanInProgress = false,
                errorMessage = null,
                lastOutcome = null,
            )

        val indeterminateEntry =
            OperationJournalEntry(
                id = 1L,
                transaction = SdkmanTransaction.SelfUpdate,
                startedAtEpochMillis = 1L,
                completedAtEpochMillis = 2L,
                status = OperationStatus.Indeterminate,
                outcome = "timeout waiting for API",
            )
        val indeterminateReady = baseReady.withOperationReceiptStatus(indeterminateEntry)
        val indeterminateStatus = assertIs<SdkmanSelfUpdateStatus.Failed>(indeterminateReady.sdkmanStatus.selfUpdateStatus)
        assertTrue(indeterminateStatus.indeterminate)
        assertEquals(
            "SDKMAN home verification and metadata refresh outcome could not be verified: timeout waiting for API",
            operationErrorMessage(indeterminateEntry),
        )

        val failedEntry = indeterminateEntry.copy(status = OperationStatus.Failed, outcome = "corrupt metadata")
        val failedStatus =
            assertIs<SdkmanSelfUpdateStatus.Failed>(baseReady.withOperationReceiptStatus(failedEntry).sdkmanStatus.selfUpdateStatus)
        assertFalse(failedStatus.indeterminate)
        assertEquals(
            "SDKMAN home verification and metadata refresh failed: corrupt metadata",
            operationErrorMessage(failedEntry),
        )

        val interruptedEntry = indeterminateEntry.copy(status = OperationStatus.Interrupted, outcome = "cancelled")
        val interruptedStatus =
            assertIs<SdkmanSelfUpdateStatus.Failed>(baseReady.withOperationReceiptStatus(interruptedEntry).sdkmanStatus.selfUpdateStatus)
        assertFalse(interruptedStatus.indeterminate)
        assertEquals(
            "SDKMAN home verification and metadata refresh was interrupted: cancelled",
            operationErrorMessage(interruptedEntry),
        )

        val runningBlank = indeterminateEntry.copy(status = OperationStatus.Running, outcome = "   ")
        assertEquals(
            "SDKMAN home verification and metadata refresh did not complete.",
            operationErrorMessage(runningBlank),
        )
        assertEquals(null, operationErrorMessage(indeterminateEntry.copy(status = OperationStatus.Succeeded)))
    }

    @Test
    fun initialLoadFailureFallbackHandlesMissingOrThrowingDetectAndShutdownCancellationCleansUp() =
        runTest {
            // Part 1: Primary load throws, fallback detect() returns isInstalled = false -> SdkmanMissing + endReloadWithoutHydration.
            val detectCount1 = AtomicInteger()
            val activityStore1 =
                InMemoryActivityStore(
                    listOf(ActivityEvent(id = 1L, timestampEpochMillis = 10L, severity = ActivitySeverity.Info, message = "Prior event")),
                )
            val missingFallbackRepo =
                object : SdkmanRepository by FakeSdkmanRepository() {
                    override suspend fun detect(): SdkmanStatus =
                        when (detectCount1.incrementAndGet()) {
                            1 -> SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                            2 -> SdkmanStatus(isInstalled = false, home = null, reason = "SDKMAN home vanished")
                            else -> SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                        }

                    override suspend fun installedCandidates(): List<Candidate> {
                        if (detectCount1.get() == 1) error("corrupt candidates dir")
                        return emptyList()
                    }
                }
            val vm1 =
                ZephyrViewModel(
                    repository = missingFallbackRepo,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = activityStore1,
                )
            runCurrent()
            try {
                val missing = assertIs<ZephyrUiState.SdkmanMissing>(vm1.state.value)
                assertEquals("SDKMAN home vanished", missing.message)

                // Subsequent refreshAll() hydrates activity events cleanly after endReloadWithoutHydration().
                vm1.refreshAll()
                runCurrent()
                val recovered = assertIs<ZephyrUiState.Ready>(vm1.state.value)
                assertEquals(listOf("Prior event"), recovered.activityEvents.map { it.message })
            } finally {
                vm1.close()
            }

            // Part 2: Primary load throws and fallback detect() also throws -> SdkmanMissing + endReloadWithoutHydration.
            val detectCount2 = AtomicInteger()
            val throwingFallbackRepo =
                object : SdkmanRepository by FakeSdkmanRepository() {
                    override suspend fun detect(): SdkmanStatus =
                        when (detectCount2.incrementAndGet()) {
                            1 -> SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                            2 -> error("fallback detect crashed")
                            else -> SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                        }

                    override suspend fun installedCandidates(): List<Candidate> {
                        if (detectCount2.get() == 1) error("primary load failed")
                        return emptyList()
                    }
                }
            val vm2 =
                ZephyrViewModel(
                    repository = throwingFallbackRepo,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = activityStore1,
                )
            runCurrent()
            try {
                val missing = assertIs<ZephyrUiState.SdkmanMissing>(vm2.state.value)
                assertEquals("primary load failed", missing.message)

                vm2.refreshAll()
                runCurrent()
                val recovered = assertIs<ZephyrUiState.Ready>(vm2.state.value)
                assertEquals(listOf("Prior event"), recovered.activityEvents.map { it.message })
            } finally {
                vm2.close()
            }

            // Part 3: Cancelling shutdownAndJoin while activityLedger.drainPersistence is suspended propagates cancellation
            // and still closes scopes cleanly.
            val saveStarted = CompletableDeferred<Unit>()
            val saveGate = CompletableDeferred<Unit>()
            val gatedActivityStore =
                object : ActivityStore {
                    override suspend fun load(): List<ActivityEvent> = emptyList()

                    override suspend fun save(events: List<ActivityEvent>) {
                        saveStarted.complete(Unit)
                        saveGate.await()
                    }
                }
            val vm3 =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    activityStore = gatedActivityStore,
                )
            runCurrent()
            try {
                vm3.install("gradle", "8.14")
                runCurrent()
                saveStarted.await()

                val shutdownJob = launch { vm3.shutdownAndJoin(timeoutMillis = 10_000L) }
                runCurrent()
                assertFalse(shutdownJob.isCompleted)

                shutdownJob.cancel()
                runCurrent()
                assertTrue(shutdownJob.isCancelled)
                // After cancellation cleanup (close()), new work is rejected.
                assertEquals(null, vm3.install("gradle", "8.14"))
            } finally {
                saveGate.complete(Unit)
                vm3.close()
            }
        }

    @Test
    fun postOperationRefreshCoalescesBackToBackInstallAndRefreshMetadataInOrder() =
        runTest {
            val integrityStarted1 = CompletableDeferred<Unit>()
            val integrityGate1 = CompletableDeferred<Unit>()
            val integrityStarted2 = CompletableDeferred<Unit>()
            val integrityGate2 = CompletableDeferred<Unit>()
            val integrityCalls = AtomicInteger()
            val refreshCallOrder = CopyOnWriteArrayList<String>()
            val installedGradle =
                Candidate(
                    name = "gradle",
                    displayName = "Gradle",
                    kind = CandidateKind.Sdk,
                    installedVersions =
                        listOf(
                            CandidateVersion(
                                "8.14",
                                isInstalled = true,
                                isDefault = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    defaultVersion = null,
                    hasLocalOnlyVersions = false,
                    localOnlyVersionCount = 0,
                    localOnlyVersions = emptyList(),
                )
            val defaultGradle =
                installedGradle.copy(
                    installedVersions =
                        listOf(
                            CandidateVersion(
                                "8.14",
                                isInstalled = true,
                                isDefault = true,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    defaultVersion = "8.14",
                )
            val currentInstalled = AtomicReference<List<Candidate>>(emptyList())
            val fake = FakeSdkmanRepository(catalogItems = listOf(catalogItem("gradle")))
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun integrityChecks(): List<IntegrityCheck> {
                        when (integrityCalls.incrementAndGet()) {
                            2 -> {
                                integrityStarted1.complete(Unit)
                                integrityGate1.await()
                            }

                            3 -> {
                                integrityStarted2.complete(Unit)
                                integrityGate2.await()
                            }
                        }
                        return fake.integrityChecks()
                    }

                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        currentInstalled.set(listOf(installedGradle))
                        return fake.install(candidate, version)
                    }

                    override suspend fun setDefault(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        currentInstalled.set(listOf(defaultGradle))
                        return fake.setDefault(candidate, version)
                    }

                    override suspend fun installedCandidates(): List<Candidate> {
                        if (integrityCalls.get() >= 2) {
                            refreshCallOrder += "installedCandidates"
                        }
                        return currentInstalled.get()
                    }

                    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
                        refreshCallOrder += "catalog:$refreshMetadata"
                        return fake.catalog(refreshMetadata)
                    }
                }
            val vm = ZephyrViewModel(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            try {
                // Part 1: Install -> RefreshMetadata while operationMutex is held by refreshIntegrity().
                vm.refreshIntegrity()
                runCurrent()
                integrityStarted1.await()

                vm.install("gradle", "8.14")
                runCurrent()
                vm.refreshMetadata()
                runCurrent()

                assertTrue(refreshCallOrder.isEmpty(), "Coalesced post-operation refresh must wait for operationMutex")
                integrityGate1.complete(Unit)
                runCurrent()

                assertEquals(listOf("installedCandidates", "catalog:false"), refreshCallOrder.toList())
                val afterFirstPair = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(listOf(installedGradle), afterFirstPair.candidates)
                assertTrue(
                    afterFirstPair.catalog.single().isInstalled,
                    "installedCandidates must refresh before catalog so withInstalledCandidates merges fresh installs",
                )
                assertFalse(afterFirstPair.catalogIsCached)
                assertEquals(1L, afterFirstPair.catalogRefreshGeneration)
                assertEquals("Metadata refreshed Loaded 1 packages.", afterFirstPair.lastOutcome)
                assertTrue(afterFirstPair.viewModelBusyTokens.isEmpty())
                assertFalse(afterFirstPair.isRefreshing)

                // Part 2: RefreshMetadata -> SetDefault while operationMutex is held again.
                refreshCallOrder.clear()
                vm.refreshIntegrity()
                runCurrent()
                integrityStarted2.await()

                vm.refreshMetadata()
                runCurrent()
                vm.setDefault("gradle", "8.14")
                runCurrent()

                assertTrue(refreshCallOrder.isEmpty())
                integrityGate2.complete(Unit)
                runCurrent()

                assertEquals(listOf("installedCandidates", "catalog:false"), refreshCallOrder.toList())
                val afterSecondPair = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals("8.14", afterSecondPair.candidates.single().defaultVersion)
                assertTrue(afterSecondPair.catalog.single().isInstalled)
                assertFalse(afterSecondPair.catalogIsCached)
                assertEquals(2L, afterSecondPair.catalogRefreshGeneration)
                assertFalse(
                    afterSecondPair.lastOutcome.orEmpty().contains("Metadata refreshed"),
                    "Older RefreshMetadata must not clobber newer operation/refresh outcome when coalesced with SetDefault",
                )
                assertTrue(afterSecondPair.viewModelBusyTokens.isEmpty())
                assertFalse(afterSecondPair.isRefreshing)
            } finally {
                integrityGate1.complete(Unit)
                integrityGate2.complete(Unit)
                vm.close()
            }
        }

    @Test
    fun queuedStorageAndCatalogWaitersSucceedBehindMutexBusyPredecessorAndLeaseUnlocksBeforeMutex() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex()
            val cachedItem = catalogItem("gradle")
            val inventory =
                StorageInventory(
                    versions =
                        listOf(
                            VersionStorage(
                                candidate = "gradle",
                                candidateDisplayName = "Gradle",
                                version = "8.14",
                                measurement = StorageMeasurement.Exact(100),
                                isDefault = true,
                                isProtected = false,
                                remoteAvailability = RemoteAvailability.Available,
                            ),
                        ),
                    scannedAtEpochMillis = 42L,
                )
            val storageCallCount = AtomicInteger()
            val secondStorageStarted = CompletableDeferred<Unit>()
            val secondStorageGate = CompletableDeferred<Unit>()
            val fake =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(10L, listOf(cachedItem)),
                    catalogItems = listOf(cachedItem),
                    storageInventory = inventory,
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
                        val call = storageCallCount.incrementAndGet()
                        if (call == 2) {
                            secondStorageStarted.complete(Unit)
                            secondStorageGate.await()
                        }
                        return fake.storageInventory(candidates)
                    }
                }
            val activeSubmissions = MutableStateFlow<Set<Long>>(emptySet())
            val state =
                MutableStateFlow<ZephyrUiState>(
                    ZephyrUiState.Ready(
                        sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                        route = ZephyrRoute.Storage,
                        previousRoute = null,
                        candidates = emptyList(),
                        catalog = listOf(cachedItem),
                        catalogCachedAtEpochMillis = 10L,
                        catalogIsCached = true,
                        selectedCandidate = null,
                        isRefreshing = true,
                        isCatalogLoading = false,
                        localOnlyScanInProgress = false,
                        errorMessage = null,
                        lastOutcome = null,
                        // Simulate a just-unlocked predecessor's mutex-owned busy token whose afterUnlock has not run yet.
                        viewModelBusyTokens = setOf(900L),
                    ),
                )
            val heldAfterUnlocks = CopyOnWriteArrayList<() -> Unit>()
            var holdNextAfterUnlock = false
            val reads =
                ViewModelReadCoordinator(
                    repository = repository,
                    journalExporter = FakeOperationJournalExporter(),
                    diagnosticsExporter = FakeDiagnosticsExporter(),
                    readRetryDelaysMillis = emptyList(),
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    currentOperationState = { OperationCoordinatorState() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var afterUnlock: (() -> Unit)? = null
                            operationMutex.lock()
                            try {
                                try {
                                    block { cleanup -> afterUnlock = cleanup }
                                } finally {
                                    operationMutex.unlock()
                                }
                            } finally {
                                val cleanup = afterUnlock
                                if (cleanup != null) {
                                    if (holdNextAfterUnlock) {
                                        holdNextAfterUnlock = false
                                        heldAfterUnlocks += cleanup
                                    } else {
                                        cleanup()
                                    }
                                }
                            }
                        }
                    },
                    beginRefresh = { null },
                    releaseBusyToken = {},
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onFail = { _, _, _ -> },
                    activeSubmissionTokens = { activeSubmissions.value },
                )
            try {
                // Part 1: Predecessor's mutex token (900L) is still in viewModelBusyTokens (isRefreshing = true),
                // but activeSubmissionTokens is empty -> queued Storage and Catalog waiters MUST NOT be skipped.
                holdNextAfterUnlock = true
                reads.refreshStorage(queueIfBusy = true)
                runCurrent()
                assertEquals(1, storageCallCount.get())
                assertEquals(inventory, assertIs<ZephyrUiState.Ready>(state.value).storageInventory)
                assertTrue(
                    assertIs<ZephyrUiState.Ready>(state.value).storageScanInProgress,
                    "First scan's afterUnlock is held; storageLease must already be released before mutex unlock",
                )

                // Part 2: Re-navigating to Storage BEFORE the first scan's afterUnlock runs must claim storageLease
                // at the same storageInventoryGeneration and keep storageScanInProgress = true while active.
                reads.refreshStorage(queueIfBusy = true)
                runCurrent()
                secondStorageStarted.await()
                assertEquals(2, storageCallCount.get())
                // Running the first scan's delayed afterUnlock now must NOT clear the active second scan's flag.
                heldAfterUnlocks.single().invoke()
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).storageScanInProgress)
                secondStorageGate.complete(Unit)
                runCurrent()
                assertFalse(assertIs<ZephyrUiState.Ready>(state.value).storageScanInProgress)

                // Catalog waiter queued while predecessor's mutex token (900L) is still present refreshes metadata cleanly.
                reads.ensureCatalog()
                runCurrent()
                val afterCatalog = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(listOf(true), fake.catalogRefreshRequests)
                assertFalse(afterCatalog.catalogIsCached)
                assertEquals(1L, afterCatalog.catalogRefreshGeneration)

                // Part 3: When an OperationCoordinator submission token IS active, queued Storage & Catalog gate properly.
                activeSubmissions.value = setOf(901L)
                state.updateReady {
                    it.copy(
                        storageInventory = null,
                        catalogIsCached = true,
                        catalogCachedAtEpochMillis = 10L,
                    )
                }
                reads.refreshStorage(queueIfBusy = true)
                reads.ensureCatalog()
                runCurrent()
                assertEquals(2, storageCallCount.get(), "Active submission token must block queued Storage scan")
                assertEquals(listOf(true), fake.catalogRefreshRequests, "Active submission token must skip metadata refresh")
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).catalogIsCached)
            } finally {
                secondStorageGate.complete(Unit)
                scope.cancel()
            }

            // Part 4: Multi-threaded Dispatchers.Default interleaving with real ZephyrViewModel.
            val mtIntegrityStarted = CompletableDeferred<Unit>()
            val mtIntegrityGate = CompletableDeferred<Unit>()
            val mtIntegrityCalls = AtomicInteger()
            val mtStorageDone = CompletableDeferred<Unit>()
            val mtCatalogDone = CompletableDeferred<Unit>()
            val mtFake =
                FakeSdkmanRepository(
                    cachedCatalog = CandidateMetadataCache(10L, listOf(cachedItem)),
                    catalogItems = listOf(cachedItem),
                    storageInventory = inventory,
                )
            val mtRepo =
                object : SdkmanRepository by mtFake {
                    override suspend fun integrityChecks(): List<IntegrityCheck> {
                        if (mtIntegrityCalls.incrementAndGet() == 2) {
                            mtIntegrityStarted.complete(Unit)
                            mtIntegrityGate.await()
                        }
                        return mtFake.integrityChecks()
                    }

                    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory =
                        mtFake.storageInventory(candidates).also { mtStorageDone.complete(Unit) }

                    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> =
                        mtFake.catalog(refreshMetadata).also { mtCatalogDone.complete(Unit) }
                }
            val mtVm = ZephyrViewModel(mtRepo, Dispatchers.Default)
            try {
                while (
                    (mtVm.state.value as? ZephyrUiState.Ready)?.connectivityStatus?.diagnostic == null
                ) {
                    kotlinx.coroutines.yield()
                }
                while (!mtIntegrityStarted.isCompleted) {
                    mtVm.refreshIntegrity()
                    kotlinx.coroutines.yield()
                }
                mtIntegrityStarted.await()
                mtVm.navigate(ZephyrRoute.Storage)
                mtIntegrityGate.complete(Unit)
                mtStorageDone.await()

                mtVm.navigate(ZephyrRoute.BrowseSdks)
                mtCatalogDone.await()
                while (
                    (mtVm.state.value as? ZephyrUiState.Ready)?.let {
                        it.isCatalogLoading || it.storageScanInProgress || it.isRefreshing
                    } != false
                ) {
                    kotlinx.coroutines.yield()
                }
                val settled = assertIs<ZephyrUiState.Ready>(mtVm.state.value)
                assertEquals(inventory, settled.storageInventory)
                assertFalse(settled.catalogIsCached)
                assertEquals(1L, settled.catalogRefreshGeneration)
                assertTrue(settled.viewModelBusyTokens.isEmpty())
            } finally {
                mtIntegrityGate.complete(Unit)
                mtVm.close()
            }
        }

    @Test
    fun operationCompletedSkipsSdkmanMissingAbortsOnHydrationEpochAdvanceAndReclaimsPreClaimedToken() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val detectMode = AtomicInteger(1)
            val fake = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun detect(): SdkmanStatus =
                        when (detectMode.get()) {
                            1, 3 -> SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")
                            else -> SdkmanStatus(isInstalled = false, home = null, reason = "SDKMAN missing")
                        }
                }
            val vm = ZephyrViewModel(repository, dispatcher)
            runCurrent()
            try {
                // Part 1: Operation completes after state becomes SdkmanMissing.
                vm.install("gradle", "8.14")
                runCurrent()
                installStarted.await()

                detectMode.set(2)
                vm.refreshAll()
                runCurrent()
                assertIs<ZephyrUiState.SdkmanMissing>(vm.state.value)
                val candidatesCallsBeforeComplete = fake.installedCandidatesCalls

                installGate.complete(Unit)
                runCurrent()
                assertIs<ZephyrUiState.SdkmanMissing>(vm.state.value)
                assertEquals(
                    candidatesCallsBeforeComplete,
                    fake.installedCandidatesCalls,
                    "operationCompleted in SdkmanMissing must not trigger refreshAfterOperation reads",
                )

                // Recovering via refreshAll() must not project a stale pendingCompletedEntry staged during SdkmanMissing.
                detectMode.set(3)
                vm.refreshAll()
                runCurrent()
                val recovered = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(
                    "Loaded 0 installed SDKMAN package(s).",
                    recovered.lastOutcome,
                    "No stale pendingCompletedEntry should be staged while in SdkmanMissing",
                )
            } finally {
                installGate.complete(Unit)
                vm.close()
            }

            // Part 2: Direct TransactionCoordinator tests for hydrationEpoch abort & preClaimedToken re-claim.
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex()
            val tokenCounter = AtomicInteger(1)
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val observedTokensDuringRead = CopyOnWriteArrayList<Set<Long>>()
            val readCalls = AtomicInteger()
            val coordFake = FakeSdkmanRepository()
            val coordRepo =
                object : SdkmanRepository by coordFake {
                    override suspend fun installedCandidates(): List<Candidate> {
                        readCalls.incrementAndGet()
                        observedTokensDuringRead += assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens
                        return emptyList()
                    }
                }
            val coordinator =
                TransactionCoordinator(
                    repository = coordRepo,
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var afterUnlock: (() -> Unit)? = null
                            operationMutex.lock()
                            try {
                                try {
                                    block { afterUnlock = it }
                                } finally {
                                    operationMutex.unlock()
                                }
                            } finally {
                                afterUnlock?.invoke()
                            }
                        }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()

                // 2a: operationCompleted while operationMutex is held, then refreshAll/cancelPendingWork advances epoch.
                operationMutex.lock()
                coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isNotEmpty())

                coordinator.cancelPendingWork(previewGenerationUpTo = null)
                operationMutex.unlock()
                runCurrent()
                assertEquals(0, readCalls.get(), "Advancing hydrationEpoch via cancelPendingWork must abort queued refresh")
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())

                // 2b: preClaimedToken stripped before refreshAfterOperation runs must be atomically re-claimed before reads.
                operationMutex.lock()
                coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                val claimedRefreshToken = assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.single()
                state.updateReady { it.withDerivedRefreshing(busyTokens = emptySet(), liveOperationIds = emptySet()) }
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())

                operationMutex.unlock()
                runCurrent()
                assertEquals(1, readCalls.get())
                assertEquals(
                    listOf(setOf(claimedRefreshToken)),
                    observedTokensDuringRead.toList(),
                    "refreshAfterOperation must atomically re-claim preClaimedToken before calling repository reads",
                )
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())
            } finally {
                if (operationMutex.isLocked) operationMutex.unlock()
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun requestResumeOperationBlocksConcurrentScansHandsOffPreviewGenerationAndPreservesLedgerFailure() =
        runTest {
            val reviewStarted = CompletableDeferred<Unit>()
            val reviewGate = CompletableDeferred<Unit>()
            val estimateStarted = CompletableDeferred<Unit>()
            val estimateGate = CompletableDeferred<Unit>()
            val interrupted =
                OperationJournalEntry(
                    id = 51L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val gradleCandidate = remoteCandidate("gradle")
            val fake =
                FakeSdkmanRepository(
                    installedCandidate = gradleCandidate,
                    remoteDetail = gradleCandidate,
                    satisfactionReader = {
                        reviewStarted.complete(Unit)
                        reviewGate.await()
                        CommandSatisfaction.Unsatisfied
                    },
                )
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate {
                        estimateStarted.complete(Unit)
                        estimateGate.await()
                        return fake.estimateDiskImpact(transaction)
                    }
                }
            val vm =
                ZephyrViewModel(
                    repository = repository,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    operationStore = InMemoryOperationStore(listOf(interrupted)),
                )
            runCurrent()
            try {
                val initialGen = assertIs<ZephyrUiState.Ready>(vm.state.value).transactionPreviewGeneration
                vm.requestResumeOperation(51L)
                runCurrent()
                reviewStarted.await()

                val duringReview = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(duringReview.transactionPreviewLoading)
                assertEquals(initialGen + 1L, duringReview.transactionPreviewGeneration)

                // Concurrent scanLocalOnly() and refreshStorage() must be blocked during reviewRemaining().
                vm.scanLocalOnly()
                vm.refreshStorage()
                runCurrent()
                val afterBlockedScans = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterBlockedScans.localOnlyScanInProgress)
                assertFalse(afterBlockedScans.storageScanInProgress)
                assertEquals(0, fake.storageInventoryCalls)

                // Releasing review hands off the same previewGeneration directly into estimateDiskImpact without dropping loading.
                reviewGate.complete(Unit)
                runCurrent()
                estimateStarted.await()
                val duringEstimate = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertTrue(duringEstimate.transactionPreviewLoading)
                assertEquals(initialGen + 1L, duringEstimate.transactionPreviewGeneration)

                estimateGate.complete(Unit)
                runCurrent()
                val afterEstimate = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertFalse(afterEstimate.transactionPreviewLoading)
                assertEquals(SdkmanTransaction.Install("gradle", "8.14"), afterEstimate.pendingTransaction)
            } finally {
                reviewGate.complete(Unit)
                estimateGate.complete(Unit)
                vm.close()
            }

            // Verify resume rejection/failure clears transactionPreviewLoading and preserves currentState.ledgerFailure.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val state =
                MutableStateFlow<ZephyrUiState>(
                    ZephyrUiState.Ready(
                        sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                        route = ZephyrRoute.Overview,
                        previousRoute = null,
                        candidates = emptyList(),
                        catalog = emptyList(),
                        selectedCandidate = null,
                        isRefreshing = false,
                        isCatalogLoading = false,
                        localOnlyScanInProgress = false,
                        errorMessage = null,
                        lastOutcome = null,
                        operationLedgerError = null,
                    ),
                )
            val tokenCounter = AtomicInteger(1)
            val coordinator =
                TransactionCoordinator(
                    repository = FakeSdkmanRepository(),
                    operationStore = unreadableStore,
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block -> scope.launch(start = start) { block {} } },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()
                val liveLedgerError = requireNotNull(coordinator.currentState.ledgerFailure)
                // Entry 999 does not exist -> OperationReview.Rejected, must clear transactionPreviewLoading & preserve ledgerFailure.
                coordinator.requestResumeOperation(999L)
                runCurrent()
                val afterReject = assertIs<ZephyrUiState.Ready>(state.value)
                assertFalse(afterReject.transactionPreviewLoading)
                assertEquals(liveLedgerError, afterReject.errorMessage)
            } finally {
                coordinator.close()
                scope.cancel()
            }
        }

    @Test
    fun localOnlyAuditCancelUpToIsMonotonicAndBaselinePublicationGuardsActiveLeaseAndHigherGeneration() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex()
            val tokenCounter = AtomicInteger(1)
            val gradle = remoteCandidate("gradle")
            val detailAttempts = AtomicInteger()
            val failFirstDetail = AtomicReference(true)
            val firstInstalledStarted = CompletableDeferred<Unit>()
            val firstInstalledGate = CompletableDeferred<Unit>()
            val gateFirstInstalled = AtomicReference(false)
            val fake = FakeSdkmanRepository(installedCandidate = gradle, remoteDetail = gradle)
            val repository =
                object : SdkmanRepository by fake {
                    override suspend fun installedCandidates(): List<Candidate> {
                        if (gateFirstInstalled.getAndSet(false)) {
                            firstInstalledStarted.complete(Unit)
                            firstInstalledGate.await()
                        }
                        return listOf(gradle)
                    }

                    override suspend fun mergedCandidate(candidate: String): Candidate? {
                        val attempt = detailAttempts.incrementAndGet()
                        if (attempt == 1 && failFirstDetail.get()) {
                            error("transient detail failure")
                        }
                        return gradle
                    }
                }
            val state =
                MutableStateFlow<ZephyrUiState>(
                    ZephyrUiState.Ready(
                        sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                        route = ZephyrRoute.LocalOnly,
                        previousRoute = null,
                        candidates = listOf(gradle),
                        catalog = emptyList(),
                        selectedCandidate = null,
                        isRefreshing = false,
                        isCatalogLoading = false,
                        localOnlyScanInProgress = false,
                        errorMessage = null,
                        lastOutcome = null,
                        localOnlyAuditGeneration = 2L,
                    ),
                )
            val audits =
                LocalOnlyAuditCoordinator(
                    repository = repository,
                    state = state,
                    workScope = scope,
                    operationMutex = operationMutex,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    currentOperationState = { OperationCoordinatorState() },
                    checkOnline = { true },
                    onCancelStorageReadUpTo = {},
                    onFail = { message, _, shouldPublish ->
                        state.updateReady { ready ->
                            if (shouldPublish(ready)) ready.withErrorMessage(message) else ready
                        }
                    },
                )
            try {
                // Part 1: Complete an audit with a failed read at generation 2 so localOnlyBaseline is populated at gen 2.
                audits.scanLocalOnly()
                runCurrent()
                val afterInitialScan = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(1, afterInitialScan.localOnlyScanProgress?.failures?.size)

                // Out-of-order cancelUpTo(1L) must NOT clear gen-2 baseline.
                audits.cancelUpTo(1L)
                audits.retryFailedLocalOnlyReads()
                runCurrent()
                val afterRetry = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(0, afterRetry.localOnlyScanProgress?.failures?.size)
                assertEquals(null, afterRetry.errorMessage)

                // cancelUpTo(2L) DOES clear gen-2 baseline.
                audits.cancelUpTo(2L)
                state.updateReady {
                    it.copy(
                        localOnlyScanProgress = afterInitialScan.localOnlyScanProgress,
                        localOnlyAuditGeneration = 2L,
                    )
                }
                audits.retryFailedLocalOnlyReads()
                runCurrent()
                assertTrue(
                    assertIs<ZephyrUiState.Ready>(state.value).errorMessage.orEmpty().contains("no longer available"),
                )

                // Part 2: Guarded baseline publication when audit is cancelled while installedCandidates() is suspended.
                state.updateReady { it.copy(localOnlyAuditGeneration = 3L, errorMessage = null) }
                val attemptsBeforeStale = detailAttempts.get()
                gateFirstInstalled.set(true)
                audits.scanLocalOnly()
                runCurrent()
                firstInstalledStarted.await()

                // Cancel gen 3 before installedCandidates() returns.
                audits.cancelUpTo(3L)
                firstInstalledGate.complete(Unit)
                runCurrent()
                assertEquals(
                    attemptsBeforeStale,
                    detailAttempts.get(),
                    "Cancelled audit must not publish baseline or run mergedCandidate reads",
                )
            } finally {
                firstInstalledGate.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun detailRouteRenavigationLedgerRetryConcurrentFailureEmptyBufferedActivityAndNegativeClockSkew() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gradle = remoteCandidate("gradle")
            val java = remoteCandidate("java", CandidateKind.Jdk)

            // Part 1: Re-navigating to the same detail route preserves previousRoute so goBack() never self-loops.
            val vm =
                ZephyrViewModel(
                    repository = FakeSdkmanRepository(installedCandidate = gradle, remoteDetail = gradle),
                    dispatcher = dispatcher,
                )
            runCurrent()
            try {
                vm.navigate(ZephyrRoute.InstalledSdks)
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                vm.navigate(ZephyrRoute.SdkDetail("gradle"))
                val onDetail = assertIs<ZephyrUiState.Ready>(vm.state.value)
                assertEquals(ZephyrRoute.SdkDetail("gradle"), onDetail.route)
                assertEquals(ZephyrRoute.InstalledSdks, onDetail.previousRoute)
                vm.goBack()
                assertEquals(ZephyrRoute.InstalledSdks, assertIs<ZephyrUiState.Ready>(vm.state.value).route)

                vm.navigate(ZephyrRoute.InstalledJdk)
                vm.navigate(ZephyrRoute.JdkDetail("java"))
                vm.navigate(ZephyrRoute.JdkDetail("java"))
                assertEquals(ZephyrRoute.InstalledJdk, assertIs<ZephyrUiState.Ready>(vm.state.value).previousRoute)
                vm.goBack()
                assertEquals(ZephyrRoute.InstalledJdk, assertIs<ZephyrUiState.Ready>(vm.state.value).route)
            } finally {
                vm.close()
            }

            // Part 2: retryOperationLedgerSave gates success lastOutcome on saved && latest.ledgerFailure == null.
            val retrySaveStarted = CompletableDeferred<Unit>()
            val retrySaveGate = CompletableDeferred<Unit>()
            val saveCounter = AtomicInteger()
            val interruptedForRetry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = SdkmanTransaction.Install("gradle", "8.14"),
                    startedAtEpochMillis = 1L,
                    status = OperationStatus.Interrupted,
                )
            val retryDispatcher =
                object : CoroutineDispatcher() {
                    var inlineResume = false

                    override fun isDispatchNeeded(context: CoroutineContext): Boolean = !inlineResume

                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        dispatcher.dispatch(context, block)
                    }
                }
            val concurrentFailStore =
                object : OperationStore {
                    private val entries = AtomicReference(listOf(interruptedForRetry))

                    override suspend fun load(): List<OperationJournalEntry> = entries.get()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        when (saveCounter.incrementAndGet()) {
                            1 -> {
                                error("disk full #1")
                            }

                            2 -> {
                                retrySaveStarted.complete(Unit)
                                retrySaveGate.await()
                                this.entries.set(entries)
                                // Flip inline resumption while running on StandardTestDispatcher (outside any
                                // unconfined event loop) so lifecycle.unlock() executes queued reviewRemaining
                                // synchronously before retryPersistence() returns true.
                                retryDispatcher.inlineResume = true
                            }

                            else -> {
                                error("disk full #2")
                            }
                        }
                    }
                }
            val retryScope = CoroutineScope(SupervisorJob() + retryDispatcher)
            val retryState =
                MutableStateFlow<ZephyrUiState>(
                    ZephyrUiState.Ready(
                        sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                        route = ZephyrRoute.Overview,
                        previousRoute = null,
                        candidates = listOf(java),
                        catalog = emptyList(),
                        selectedCandidate = null,
                        isRefreshing = false,
                        isCatalogLoading = false,
                        localOnlyScanInProgress = false,
                        errorMessage = null,
                        lastOutcome = null,
                    ),
                )
            val tokenCounter = AtomicInteger(1)
            val retryCoordinator =
                TransactionCoordinator(
                    repository =
                        FakeSdkmanRepository(
                            installedCandidate = java,
                            satisfactionReader = { CommandSatisfaction.Satisfied },
                        ),
                    operationStore = concurrentFailStore,
                    dispatcher = retryDispatcher,
                    clock = { 1_000L },
                    state = retryState,
                    workScope = retryScope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block -> retryScope.launch(start = start) { block {} } },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                retryCoordinator.initialize()
                retryCoordinator.submitTransaction(SdkmanTransaction.Install("kotlin", "2.0.0"))
                runCurrent()
                retryCoordinator.projectOperationState()
                assertNotNull(assertIs<ZephyrUiState.Ready>(retryState.value).operationLedgerError)

                // Start retryOperationLedgerSave (holds OperationCoordinator.lifecycle during save #2).
                retryCoordinator.retryOperationLedgerSave()
                runCurrent()
                retrySaveStarted.await()

                // Queue reviewRemaining(1L) on OperationCoordinator.lifecycle while save #2 is suspended.
                retryCoordinator.requestResumeOperation(1L)
                runCurrent()
                retrySaveGate.complete(Unit)
                runCurrent()

                assertEquals(3, saveCounter.get())
                val afterRetry = assertIs<ZephyrUiState.Ready>(retryState.value)
                assertNotNull(afterRetry.operationLedgerError)
                assertFalse(
                    afterRetry.lastOutcome.orEmpty().contains("Task ledger saved"),
                    "Success outcome must not be published when latest.ledgerFailure is non-null",
                )
            } finally {
                retrySaveGate.complete(Unit)
                retryCoordinator.close()
                retryScope.cancel()
            }

            // Part 3: Empty-buffered mergeActivityEvents deduplicates by ID and orders by (timestamp desc, id desc),
            // and negative clock skew clamps timestampEpochMillis to 0L.
            val persistScope = CoroutineScope(SupervisorJob() + dispatcher)
            val duplicatedLoaded =
                listOf(
                    ActivityEvent(id = 1L, timestampEpochMillis = 500L, severity = ActivitySeverity.Info, message = "First #1"),
                    ActivityEvent(id = 2L, timestampEpochMillis = 500L, severity = ActivitySeverity.Info, message = "Event #2"),
                    ActivityEvent(id = 1L, timestampEpochMillis = 500L, severity = ActivitySeverity.Warning, message = "Duplicate #1"),
                    ActivityEvent(id = 3L, timestampEpochMillis = 600L, severity = ActivitySeverity.Info, message = "Newest #3"),
                )
            val activityStore = InMemoryActivityStore(duplicatedLoaded)
            val controller = ActivityLedgerController(activityStore, persistScope)
            try {
                val reloaded = controller.reload().value
                assertEquals(listOf(3L, 2L, 1L), reloaded.map(ActivityEvent::id))
                assertEquals("First #1", reloaded.last().message)

                val recorded = requireNotNull(controller.record("Negative clock skew", ActivitySeverity.Warning, -500L, null))
                val clamped = recorded.first { it.message == "Negative clock skew" }
                assertEquals(0L, clamped.timestampEpochMillis)
            } finally {
                persistScope.cancel()
            }

            // Part 4: SelfUpdate receipt with indeterminate step propagates indeterminate = true defensively.
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val selfUpdateWithIndeterminateStep =
                OperationJournalEntry(
                    id = 9L,
                    transaction = SdkmanTransaction.SelfUpdate,
                    startedAtEpochMillis = 1L,
                    completedAtEpochMillis = 2L,
                    status = OperationStatus.Failed,
                    outcome = "verification stalled",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = SdkmanTransaction.SelfUpdate.commands.single(),
                                status = OperationStepStatus.Indeterminate,
                                outcome = "timed out",
                            ),
                        ),
                )
            val projectedSelfUpdate =
                assertIs<SdkmanSelfUpdateStatus.Failed>(
                    baseReady.withOperationReceiptStatus(selfUpdateWithIndeterminateStep).sdkmanStatus.selfUpdateStatus,
                )
            assertTrue(projectedSelfUpdate.indeterminate)
        }

    @Test
    fun transactionCoordinatorReconcilesHydratedBusyTokensProjectsPendingEntryAndReleasesPreClaimedToken() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val operationMutex = Mutex()
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val tokenCounter = AtomicInteger(1)
            val baseReady =
                ZephyrUiState.Ready(
                    sdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman"),
                    route = ZephyrRoute.Overview,
                    previousRoute = null,
                    candidates = emptyList(),
                    catalog = emptyList(),
                    selectedCandidate = null,
                    isRefreshing = false,
                    isCatalogLoading = false,
                    localOnlyScanInProgress = false,
                    errorMessage = null,
                    lastOutcome = null,
                )
            val state = MutableStateFlow<ZephyrUiState>(baseReady)
            val coordinator =
                TransactionCoordinator(
                    repository = FakeSdkmanRepository(installStarted = installStarted, installGate = installGate),
                    operationStore = InMemoryOperationStore(),
                    dispatcher = dispatcher,
                    clock = { 1_000L },
                    state = state,
                    workScope = scope,
                    nextBusyToken = { tokenCounter.getAndIncrement().toLong() },
                    launchQueuedOperation = { start, block ->
                        scope.launch(start = start) {
                            var afterUnlock: (() -> Unit)? = null
                            operationMutex.lock()
                            try {
                                try {
                                    block { afterUnlock = it }
                                } finally {
                                    operationMutex.unlock()
                                }
                            } finally {
                                afterUnlock?.invoke()
                            }
                        }
                    },
                    checkOnline = { true },
                    onCancelLocalOnlyAuditUpTo = {},
                    onClearLocalOnlyBaseline = {},
                    onCancelStorageReadUpTo = {},
                    onRefreshSelectedDetailIfNeeded = {},
                    onRecordActivity = { _, _, _, _ -> },
                )
            try {
                coordinator.initialize()

                // 1. reconcileHydratedBusyTokens removes stale hydrated tokens and adds missing active submission tokens.
                coordinator.submitTransaction(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                installStarted.await()
                val liveSubmissionToken = coordinator.activeBusyTokensSnapshot().single()

                state.value = baseReady.withDerivedRefreshing(busyTokens = setOf(777L))
                coordinator.reconcileHydratedBusyTokens(hydratedTokens = setOf(777L))
                val reconciled = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals(setOf(liveSubmissionToken), reconciled.viewModelBusyTokens)
                assertTrue(reconciled.isRefreshing)

                // 2. operationCompleted while state is Loading stages pendingCompletedEntry,
                // and projectOperationState() projects it onto Ready and clears pendingCompletedEntry.
                state.value = ZephyrUiState.Loading
                operationMutex.lock()
                installGate.complete(Unit)
                runCurrent()
                val staged = requireNotNull(coordinator.peekPendingCompletedEntry())
                assertEquals(OperationStatus.Succeeded, staged.status)

                state.value = baseReady
                coordinator.projectOperationState()
                val projected = assertIs<ZephyrUiState.Ready>(state.value)
                assertEquals("Installed", projected.lastOutcome)
                assertEquals(null, coordinator.peekPendingCompletedEntry())
                operationMutex.unlock()
                runCurrent()

                // 3. Superseded refreshAfterOperation releases its preClaimedToken.
                operationMutex.lock()
                state.value = baseReady.withDerivedRefreshing(busyTokens = setOf(501L))
                coordinator.refreshAfterOperation(preClaimedToken = 501L)
                runCurrent()
                assertEquals(setOf(501L), assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens)

                coordinator.cancelPendingWork(previewGenerationUpTo = null)
                operationMutex.unlock()
                runCurrent()
                assertTrue(assertIs<ZephyrUiState.Ready>(state.value).viewModelBusyTokens.isEmpty())
                assertFalse(assertIs<ZephyrUiState.Ready>(state.value).isRefreshing)

                // 4. Closed workScope refreshAfterOperation immediately releases its preClaimedToken.
                state.value = baseReady.withDerivedRefreshing(busyTokens = setOf(502L))
                scope.cancel()
                coordinator.refreshAfterOperation(preClaimedToken = 502L)
                val afterClosedRefresh = assertIs<ZephyrUiState.Ready>(state.value)
                assertTrue(afterClosedRefresh.viewModelBusyTokens.isEmpty())
                assertFalse(afterClosedRefresh.isRefreshing)
            } finally {
                if (operationMutex.isLocked) operationMutex.unlock()
                installGate.complete(Unit)
                coordinator.close()
                scope.cancel()
            }
        }

    private fun testScope() = Dispatchers.Unconfined
}

private fun remoteCandidate(
    name: String,
    kind: CandidateKind = CandidateKind.Sdk,
) = Candidate(
    name = name,
    displayName = name,
    description = null,
    websiteUrl = null,
    kind = kind,
    installedVersions = emptyList(),
    defaultVersion = null,
    hasLocalOnlyVersions = false,
    localOnlyVersionCount = 0,
    localOnlyVersions = emptyList(),
)

private fun catalogItem(name: String) =
    CandidateCatalogItem(
        name = name,
        displayName = name,
        stableVersion = "1.0",
        description = null,
        websiteUrl = null,
        kind = CandidateKind.Sdk,
        isInstalled = false,
    )

private class FakeSdkmanRepository(
    private val catalogFailure: Throwable? = null,
    private val cachedCatalog: CandidateMetadataCache? = null,
    private val catalogItems: List<CandidateCatalogItem> = emptyList(),
    catalogFailuresBeforeSuccess: Int = 0,
    private val selfUpdateFailure: Throwable? = null,
    private val remoteDetail: Candidate? = null,
    private val installedCandidate: Candidate? = null,
    private val refreshStarted: CompletableDeferred<Unit>? = null,
    private val refreshGate: CompletableDeferred<Unit>? = null,
    private val refreshFailure: Throwable? = null,
    private val detailStarted: CompletableDeferred<Unit>? = null,
    private val detailGate: CompletableDeferred<Unit>? = null,
    private val detailCompleted: CompletableDeferred<Unit>? = null,
    private val detailReader: (suspend (String, Int) -> Candidate?)? = null,
    private val installOutcome: CommandOutcome = CommandOutcome(true, "Installed"),
    private val installOutcomes: Map<Pair<String, String>, CommandOutcome> = emptyMap(),
    private val installFailure: Throwable? = null,
    private val uninstallOutcomes: Map<String, CommandOutcome> = emptyMap(),
    private val defaultOutcome: CommandOutcome = CommandOutcome(true, "Default"),
    private val cleanupOutcomes: Map<String, CommandOutcome> = emptyMap(),
    private val installStarted: CompletableDeferred<Unit>? = null,
    private val installGate: CompletableDeferred<Unit>? = null,
    private val connectivity: ConnectivityStatus = testConnectivity(),
    private val connectivityResponses: List<ConnectivityStatus> = emptyList(),
    private val firstConnectivityStarted: CompletableDeferred<Unit>? = null,
    private val firstConnectivityGate: CompletableDeferred<Unit>? = null,
    private val commandSatisfaction: Map<PlannedSdkmanCommand, CommandSatisfaction> = emptyMap(),
    private val satisfactionReader: (suspend (PlannedSdkmanCommand) -> CommandSatisfaction)? = null,
    private val storageInventory: StorageInventory = StorageInventory.Empty,
) : SdkmanRepository {
    private val installedCandidatesCallsCounter = AtomicInteger()
    val installedCandidatesCalls: Int
        get() = installedCandidatesCallsCounter.get()
    private val catalogCallsCounter = AtomicInteger()
    val catalogCalls: Int
        get() = catalogCallsCounter.get()
    private val catalogFailuresRemaining = AtomicInteger(catalogFailuresBeforeSuccess)
    private val catalogRefreshRequestsQueue = CopyOnWriteArrayList<Boolean>()
    val catalogRefreshRequests: List<Boolean>
        get() = catalogRefreshRequestsQueue.toList()
    private val metadataRefreshCallsCounter = AtomicInteger()
    val metadataRefreshCalls: Int
        get() = metadataRefreshCallsCounter.get()
    private val mutationCallsQueue = CopyOnWriteArrayList<String>()
    val mutationCalls: List<String>
        get() = mutationCallsQueue.toList()
    private val commandSatisfactionCallsCounter = AtomicInteger()
    val commandSatisfactionCalls: Int
        get() = commandSatisfactionCallsCounter.get()
    private val connectivityCallsCounter = AtomicInteger()
    val connectivityCalls: Int
        get() = connectivityCallsCounter.get()
    private val storageInventoryCallsCounter = AtomicInteger()
    val storageInventoryCalls: Int
        get() = storageInventoryCallsCounter.get()
    private val protected: MutableSet<ProtectedVersion> = ConcurrentHashMap.newKeySet()
    private val setVersionProtectedCallsCounter = AtomicInteger()
    val setVersionProtectedCalls: Int
        get() = setVersionProtectedCallsCounter.get()
    private val detailCallsCounter = AtomicInteger()

    override suspend fun detect(): SdkmanStatus = SdkmanStatus(isInstalled = true, home = "/tmp/sdkman")

    override suspend fun cliVersion(): String = "SDKMAN 5"

    override suspend fun installedCandidates(): List<Candidate> {
        val call = installedCandidatesCallsCounter.incrementAndGet()
        if (call > 1) {
            refreshStarted?.complete(Unit)
            refreshGate?.await()
            refreshFailure?.let { throw it }
        }
        return listOfNotNull(installedCandidate)
    }

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> {
        catalogCallsCounter.incrementAndGet()
        catalogRefreshRequestsQueue += refreshMetadata
        catalogFailure?.let { throw it }
        if (catalogFailuresRemaining.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            throw IllegalStateException("temporary catalog failure")
        }
        return catalogItems
    }

    override suspend fun cachedCatalog(): CandidateMetadataCache? = cachedCatalog

    override suspend fun versions(candidate: String): List<CandidateVersion> = emptyList()

    override suspend fun mergedCandidate(candidate: String): Candidate? {
        val call = detailCallsCounter.incrementAndGet()
        detailReader?.let { return it(candidate, call) }
        detailStarted?.complete(Unit)
        try {
            detailGate?.await()
        } finally {
            detailCompleted?.complete(Unit)
        }
        return remoteDetail?.takeIf { it.name == candidate }
    }

    override suspend fun checkConnectivity(): ConnectivityStatus {
        val call = connectivityCallsCounter.incrementAndGet()
        if (call == 1) {
            firstConnectivityStarted?.complete(Unit)
            firstConnectivityGate?.await()
        }
        return connectivityResponses.getOrNull(call - 1) ?: connectivity
    }

    override suspend fun integrityChecks(): List<IntegrityCheck> =
        listOf(
            IntegrityCheck(
                IntegrityCheckId.RequiredScripts,
                "Required scripts",
                IntegrityStatus.Passed,
                "Available",
            ),
        )

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
        DiskImpactEstimate(
            kind = DiskImpactKind.None,
            bytes = 0,
            confidence = EstimateConfidence.Exact,
            explanation = "No test disk impact.",
        )

    override suspend fun storageInventory(candidates: List<Candidate>): StorageInventory {
        storageInventoryCallsCounter.incrementAndGet()
        return storageInventory
    }

    override suspend fun protectedVersions(): Set<ProtectedVersion> = protected.toSet()

    override suspend fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ): CommandOutcome {
        setVersionProtectedCallsCounter.incrementAndGet()
        val target = ProtectedVersion(candidate, version)
        if (protected) this.protected += target else this.protected -= target
        return CommandOutcome(true, if (protected) "Protected" else "Unprotected")
    }

    override suspend fun refreshCandidateMetadata(): CommandOutcome {
        metadataRefreshCallsCounter.incrementAndGet()
        return CommandOutcome(true, "Metadata refreshed")
    }

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
        selfUpdateFailure?.let { throw it }
        return SdkmanSelfUpdateStatus.UpToDate
    }

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCallsQueue += "install:$candidate:$version"
        installStarted?.complete(Unit)
        installGate?.await()
        installFailure?.let { throw it }
        return installOutcomes[candidate to version] ?: installOutcome
    }

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCallsQueue += "uninstall:$candidate:$version"
        return uninstallOutcomes[version] ?: CommandOutcome(true, "Uninstalled")
    }

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCallsQueue += "default:$candidate:$version"
        return defaultOutcome
    }

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome {
        mutationCallsQueue += "clean:$candidate:${versions.joinToString(",")}"
        return cleanupOutcomes[versions.singleOrNull()] ?: CommandOutcome(true, "Cleaned")
    }

    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction {
        commandSatisfactionCallsCounter.incrementAndGet()
        satisfactionReader?.let { return it(command) }
        return commandSatisfaction[command] ?: CommandSatisfaction.Indeterminate
    }
}

private class InMemoryOperationStore(
    initial: List<OperationJournalEntry> = emptyList(),
) : OperationStore {
    private val entries = AtomicReference(initial)
    private val savedEntries = CopyOnWriteArrayList<List<OperationJournalEntry>>()
    val saved: List<List<OperationJournalEntry>>
        get() = savedEntries.toList()

    override suspend fun load(): List<OperationJournalEntry> = entries.get()

    override suspend fun save(entries: List<OperationJournalEntry>) {
        this.entries.set(entries)
        savedEntries += entries
    }
}

private class FailingOperationStore(
    private val failOnSaveCalls: Set<Int>,
) : OperationStore {
    private val entries = AtomicReference<List<OperationJournalEntry>>(emptyList())
    private val saveCalls = AtomicInteger()

    override suspend fun load(): List<OperationJournalEntry> = entries.get()

    override suspend fun save(entries: List<OperationJournalEntry>) {
        if (saveCalls.incrementAndGet() in failOnSaveCalls) error("ledger unavailable")
        this.entries.set(entries)
    }
}

private class InMemoryActivityStore(
    initial: List<ActivityEvent> = emptyList(),
) : ActivityStore {
    private val currentEvents = AtomicReference(initial)
    val events: List<ActivityEvent>
        get() = currentEvents.get()

    override suspend fun load(): List<ActivityEvent> = currentEvents.get()

    override suspend fun save(events: List<ActivityEvent>) {
        currentEvents.set(events)
    }
}

private class FakeOperationJournalExporter : OperationJournalExporter {
    private val exportedEntries = CopyOnWriteArrayList<List<OperationJournalEntry>>()
    val exported: List<List<OperationJournalEntry>>
        get() = exportedEntries.toList()

    override suspend fun export(entries: List<OperationJournalEntry>): JournalExportResult {
        exportedEntries += entries
        return JournalExportResult("/tmp/zephyr-journal.csv", entries.size)
    }
}

private class FakeDiagnosticsExporter : DiagnosticsExporter {
    private val exportedSnapshots = CopyOnWriteArrayList<DiagnosticsSnapshot>()
    val exported: List<DiagnosticsSnapshot>
        get() = exportedSnapshots.toList()

    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult {
        exportedSnapshots += snapshot
        return SupportBundleExportResult("/tmp/zephyr-support.txt")
    }
}

private fun testConnectivity(
    outcome: ConnectivityOutcome = ConnectivityOutcome.Online,
    route: ConnectivityRouteKind = ConnectivityRouteKind.Direct,
): ConnectivityStatus =
    ConnectivityStatus.from(
        ConnectivityDiagnostic(
            route = route,
            checkedAtEpochMillis = 1_000,
            latencyMillis = 12,
            outcome = outcome,
        ),
    )
