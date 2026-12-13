package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.ConnectivityState
import com.worxbend.zephyr.domain.ConnectivityStatus
import com.worxbend.zephyr.domain.DiskImpactEstimate
import com.worxbend.zephyr.domain.DiskImpactKind
import com.worxbend.zephyr.domain.EstimateConfidence
import com.worxbend.zephyr.domain.IntegrityCheck
import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.domain.OperationStep
import com.worxbend.zephyr.domain.OperationStepStatus
import com.worxbend.zephyr.domain.PlannedSdkmanCommand
import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.domain.SdkmanSelfUpdateStatus
import com.worxbend.zephyr.domain.SdkmanStatus
import com.worxbend.zephyr.domain.SdkmanTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OperationCoordinatorTest {
    @Test
    fun shutdownSucceedsWhenStartupLedgerWasUnreadableAndBlockedMutations() =
        runTest {
            var saveCalls = 0
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = error("corrupt ledger")

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )

            val initialized = coordinator.initialize()
            assertTrue(initialized.initialized)
            assertNotNull(initialized.ledgerFailure)
            assertTrue(initialized.entries.isEmpty())

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(admission.await())
            assertIs<OperationReview.Rejected>(coordinator.reviewRemaining(1L))
            assertFalse(coordinator.retryPersistence())
            assertEquals(0, saveCalls)

            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun shutdownFailsWhenStartupReconciliationSaveFailsUntilRetrySucceeds() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val stored =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 10L,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Running)),
                )
            var failSave = true
            var persisted = listOf(stored)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSave) error("disk full")
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    satisfaction = mapOf(transaction.commands.single() to CommandSatisfaction.Unsatisfied),
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 50L },
                )

            val initialized = coordinator.initialize()
            assertNotNull(initialized.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, initialized.entries.single().status)
            assertEquals(50L, initialized.entries.single().completedAtEpochMillis)
            assertFalse(coordinator.shutdownAndJoin())

            failSave = false
            assertTrue(coordinator.retryPersistence())
            assertTrue(coordinator.shutdownAndJoin())
            assertEquals(OperationStatus.Interrupted, persisted.single().status)
        }

    @Test
    fun cancellationDuringPreAdmissionPersistRollsBackWithoutPhantomReceiptOrCompletion() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            var saveCalls = 0
            val completions = mutableListOf<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        saveStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
            val repository = StubOperationRepository()
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                    onCompletion = { completions += it },
                )

            coordinator.initialize()
            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            saveStarted.await()
            assertFalse(admission.isCompleted)

            val shutdown = async { coordinator.shutdownAndJoin() }
            runCurrent()

            assertTrue(shutdown.await())
            assertIs<OperationAdmission.Rejected>(admission.await())
            val state = coordinator.state.value
            assertTrue(state.entries.isEmpty())
            assertTrue(state.liveOperationIds.isEmpty())
            assertEquals(1, saveCalls)
            assertTrue(completions.isEmpty())
            assertTrue(repository.mutationCalls.isEmpty())
        }

    @Test
    fun preAdmissionPersistFailureRollsBackEntryAndAllowsGracefulShutdown() =
        runTest {
            val completions = mutableListOf<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        error("read-only filesystem")
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                    onCompletion = { completions += it },
                )

            coordinator.initialize()
            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()

            assertIs<OperationAdmission.Rejected>(admission.await())
            val state = coordinator.state.value
            assertTrue(state.entries.isEmpty())
            assertNotNull(state.ledgerFailure)
            assertTrue(completions.isEmpty())
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun timedOutSelfUpdateMapsToIndeterminateWhileRegularFailureStaysFailed() =
        runTest {
            val timedOutEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("Command timed out after 2m."),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Indeterminate, timedOutEntry.status)
            assertEquals(OperationStepStatus.Indeterminate, timedOutEntry.steps.single().status)
            assertEquals("Command timed out after 2m.", timedOutEntry.outcome)

            val failedEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("SDKMAN mirror returned 503."),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Failed, failedEntry.status)
            assertEquals(OperationStepStatus.Failed, failedEntry.steps.single().status)
            assertEquals("SDKMAN mirror returned 503.", failedEntry.outcome)

            val updatedEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Updated,
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Succeeded, updatedEntry.status)
            assertEquals(SDKMAN_UPDATED_OUTCOME, updatedEntry.outcome)
        }

    @Test
    fun reviewRemainingPreservesFailedRefreshMetadataAndSelfUpdateReceipts() =
        runTest {
            val refreshEntry =
                OperationJournalEntry(
                    id = 10L,
                    transaction = SdkmanTransaction.RefreshMetadata,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Failed,
                    outcome = "Metadata endpoint returned 503.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = SdkmanTransaction.RefreshMetadata.commands.single(),
                                status = OperationStepStatus.Failed,
                                outcome = "Metadata endpoint returned 503.",
                                completedAtEpochMillis = 120L,
                            ),
                        ),
                )
            val selfUpdateEntry =
                OperationJournalEntry(
                    id = 11L,
                    transaction = SdkmanTransaction.SelfUpdate,
                    startedAtEpochMillis = 200L,
                    completedAtEpochMillis = 230L,
                    status = OperationStatus.Failed,
                    outcome = "Self-update checksum mismatch.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = SdkmanTransaction.SelfUpdate.commands.single(),
                                status = OperationStepStatus.Failed,
                                outcome = "Self-update checksum mismatch.",
                                completedAtEpochMillis = 230L,
                            ),
                        ),
                )
            val store = MemoryOperationStore(listOf(refreshEntry, selfUpdateEntry))
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )

            coordinator.initialize()

            val reviewedRefresh = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(refreshEntry.id))
            assertEquals(refreshEntry, reviewedRefresh.entry)
            assertEquals(SdkmanTransaction.RefreshMetadata, reviewedRefresh.transaction)

            val reviewedSelfUpdate = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(selfUpdateEntry.id))
            assertEquals(selfUpdateEntry, reviewedSelfUpdate.entry)
            assertEquals(SdkmanTransaction.SelfUpdate, reviewedSelfUpdate.transaction)

            assertTrue(coordinator.shutdownAndJoin())
        }

    private suspend fun runSingleSelfUpdate(
        status: SdkmanSelfUpdateStatus,
        scheduler: kotlinx.coroutines.test.TestCoroutineScheduler,
    ): OperationJournalEntry {
        val store = MemoryOperationStore()
        val coordinator =
            OperationCoordinator(
                repository = StubOperationRepository(selfUpdateResult = status),
                store = store,
                dispatcher = StandardTestDispatcher(scheduler),
                clock = { 100L },
            )
        coordinator.initialize()
        val admission = coordinator.submit(SdkmanTransaction.SelfUpdate)
        scheduler.runCurrent()
        assertIs<OperationAdmission.Accepted>(admission.await())
        assertTrue(coordinator.shutdownAndJoin())
        return store.entries.single()
    }
}

internal class MemoryOperationStore(
    initial: List<OperationJournalEntry> = emptyList(),
) : OperationStore {
    var entries: List<OperationJournalEntry> = initial

    override suspend fun load(): List<OperationJournalEntry> = entries

    override suspend fun save(entries: List<OperationJournalEntry>) {
        this.entries = entries
    }
}

internal class StubOperationRepository(
    private val selfUpdateResult: SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.UpToDate,
    private val satisfaction: Map<PlannedSdkmanCommand, CommandSatisfaction> = emptyMap(),
    private val satisfactionReader: (suspend (PlannedSdkmanCommand) -> CommandSatisfaction)? = null,
) : SdkmanRepository {
    val mutationCalls = mutableListOf<String>()
    var commandSatisfactionCalls = 0

    override suspend fun detect(): SdkmanStatus = SdkmanStatus(true, "fixture")

    override suspend fun cliVersion(): String? = "5.19.0"

    override suspend fun installedCandidates(): List<Candidate> = emptyList()

    override suspend fun catalog(refreshMetadata: Boolean): List<CandidateCatalogItem> = emptyList()

    override suspend fun versions(candidate: String): List<CandidateVersion> = emptyList()

    override suspend fun mergedCandidate(candidate: String): Candidate? = null

    override suspend fun checkConnectivity(): ConnectivityStatus = ConnectivityStatus(ConnectivityState.Online)

    override suspend fun integrityChecks(): List<IntegrityCheck> = emptyList()

    override suspend fun estimateDiskImpact(transaction: SdkmanTransaction): DiskImpactEstimate =
        DiskImpactEstimate(DiskImpactKind.Unknown, confidence = EstimateConfidence.Unknown, explanation = "Stub estimate")

    override suspend fun protectedVersions(): Set<ProtectedVersion> = emptySet()

    override suspend fun setVersionProtected(
        candidate: String,
        version: String,
        protected: Boolean,
    ): CommandOutcome = CommandOutcome(true, "updated")

    override suspend fun refreshCandidateMetadata(): CommandOutcome {
        mutationCalls += "refresh-metadata"
        return CommandOutcome(true, "refreshed")
    }

    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus {
        mutationCalls += "self-update"
        return selfUpdateResult
    }

    override suspend fun install(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCalls += "install:$candidate:$version"
        return CommandOutcome(true, "installed")
    }

    override suspend fun uninstall(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCalls += "uninstall:$candidate:$version"
        return CommandOutcome(true, "uninstalled")
    }

    override suspend fun setDefault(
        candidate: String,
        version: String,
    ): CommandOutcome {
        mutationCalls += "default:$candidate:$version"
        return CommandOutcome(true, "defaulted")
    }

    override suspend fun cleanLocalOnly(
        candidate: String,
        versions: List<String>,
    ): CommandOutcome {
        mutationCalls += "clean:$candidate:${versions.joinToString(",")}"
        return CommandOutcome(true, "cleaned")
    }

    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction {
        commandSatisfactionCalls += 1
        satisfactionReader?.let { return it(command) }
        return satisfaction[command] ?: CommandSatisfaction.Indeterminate
    }
}
