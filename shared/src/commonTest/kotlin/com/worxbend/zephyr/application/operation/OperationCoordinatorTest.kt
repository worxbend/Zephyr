package com.worxbend.zephyr.application.operation

import com.worxbend.zephyr.data.CommandSatisfaction
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanCommandExecutor
import com.worxbend.zephyr.data.SdkmanPostconditionVerifier
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.CommandOutcome
import com.worxbend.zephyr.domain.CommandOutcomeStatus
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
import com.worxbend.zephyr.domain.UpdateActivationTarget
import com.worxbend.zephyr.domain.resumeTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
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
    fun ledgerIsReadableOnlyAfterASuccessfulStartupLoad() =
        runTest {
            fun coordinatorFor(storedEntries: () -> List<OperationJournalEntry>) =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store =
                        object : OperationStore {
                            override suspend fun load(): List<OperationJournalEntry> = storedEntries()

                            override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                        },
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            val readable = coordinatorFor { emptyList() }
            val unreadable = coordinatorFor { error("permission denied") }

            assertFalse(readable.state.value.ledgerReadable)
            assertTrue(readable.initialize().ledgerReadable)
            assertFalse(unreadable.initialize().ledgerReadable)
            assertFalse(unreadable.state.value.ledgerReadable)

            assertTrue(readable.shutdownAndJoin())
            assertTrue(unreadable.shutdownAndJoin())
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
    fun typedSelfUpdateStatusMapsIndeterminateFailedBlankFallbackAndNativeUpToDateMessage() =
        runTest {
            val indeterminateEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("Metadata refresh interrupted.", indeterminate = true),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Indeterminate, indeterminateEntry.status)
            assertEquals(OperationStepStatus.Indeterminate, indeterminateEntry.steps.single().status)
            assertEquals("Metadata refresh interrupted.", indeterminateEntry.outcome)

            val definiteTimedOutMessageEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("Command timed out after 2m.", indeterminate = false),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Failed, definiteTimedOutMessageEntry.status)
            assertEquals(OperationStepStatus.Failed, definiteTimedOutMessageEntry.steps.single().status)
            assertEquals("Command timed out after 2m.", definiteTimedOutMessageEntry.outcome)
            assertEquals(SdkmanTransaction.SelfUpdate, definiteTimedOutMessageEntry.resumeTransaction())

            val definiteTruncatedMessageEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("Command output was truncated.", indeterminate = false),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Failed, definiteTruncatedMessageEntry.status)
            assertEquals(OperationStepStatus.Failed, definiteTruncatedMessageEntry.steps.single().status)
            assertEquals("Command output was truncated.", definiteTruncatedMessageEntry.outcome)

            val blankFailedEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed("   ", indeterminate = false),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Failed, blankFailedEntry.status)
            assertEquals(OperationStepStatus.Failed, blankFailedEntry.steps.single().status)
            assertTrue(blankFailedEntry.outcome?.isNotBlank() == true)
            assertEquals(SdkmanTransaction.SelfUpdate, blankFailedEntry.resumeTransaction())

            val blankIndeterminateEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Failed(" \t ", indeterminate = true),
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Indeterminate, blankIndeterminateEntry.status)
            assertEquals(OperationStepStatus.Indeterminate, blankIndeterminateEntry.steps.single().status)
            assertTrue(blankIndeterminateEntry.outcome?.isNotBlank() == true)

            val upToDateEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.UpToDate,
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Succeeded, upToDateEntry.status)
            assertTrue(upToDateEntry.outcome.orEmpty().contains("pure-Kotlin core"))
            assertTrue(upToDateEntry.outcome.orEmpty().contains("candidate metadata"))

            val updatedEntry =
                runSingleSelfUpdate(
                    status = SdkmanSelfUpdateStatus.Updated,
                    scheduler = testScheduler,
                )
            assertEquals(OperationStatus.Succeeded, updatedEntry.status)
            assertEquals(SDKMAN_UPDATED_OUTCOME, updatedEntry.outcome)
        }

    @Test
    fun cancellationDuringInitializeReconciliationPreservesDiskEntriesAcrossRetryPersistence() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val stored =
                OperationJournalEntry(
                    id = 42L,
                    transaction = transaction,
                    startedAtEpochMillis = 10L,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Running)),
                )
            val reconcileStarted = CompletableDeferred<Unit>()
            var saveCalls = 0
            var persisted = listOf(stored)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    satisfactionReader = {
                        reconcileStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        CommandSatisfaction.Unsatisfied
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )

            val initJob = async { coordinator.initialize() }
            runCurrent()
            reconcileStarted.await()

            initJob.cancel()
            assertFailsWith<CancellationException> { initJob.await() }

            assertFalse(coordinator.state.value.initialized)
            assertTrue(
                coordinator.state.value.entries
                    .isEmpty(),
            )
            assertFalse(coordinator.retryPersistence())
            assertEquals(0, saveCalls)
            assertEquals(listOf(stored), persisted)

            val admission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(admission.await())
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun cancellationDuringInitializeReconciliationSaveBlocksShutdownUntilRetrySucceeds() =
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
            val saveStarted = CompletableDeferred<Unit>()
            var saveAttempts = 0
            var persisted = listOf(stored)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveAttempts += 1
                        if (saveAttempts == 1) {
                            saveStarted.complete(Unit)
                            CompletableDeferred<Unit>().await()
                        }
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

            val initJob = async { coordinator.initialize() }
            runCurrent()
            saveStarted.await()

            initJob.cancel()
            assertFailsWith<CancellationException> { initJob.await() }

            val state = coordinator.state.value
            assertTrue(state.initialized)
            assertNotNull(state.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, state.entries.single().status)
            assertEquals(OperationStatus.Running, persisted.single().status)
            assertFalse(coordinator.shutdownAndJoin())

            assertTrue(coordinator.retryPersistence())
            assertNull(coordinator.state.value.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, persisted.single().status)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun nonExceptionErrorInExecutorTransitionsRunningEntryCleanlyAndRethrows() =
        runTest {
            val fatalError = AssertionError("fatal executor crash")
            val uncaught = mutableListOf<Throwable>()
            val completions = mutableListOf<OperationJournalEntry>()
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ -> throw fatalError },
                        ),
                    store = store,
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = { 200L },
                    onCompletion = { completions += it },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            assertEquals(1, uncaught.size)
            assertSame(fatalError, uncaught.single())
            val state = coordinator.state.value
            assertTrue(state.liveOperationIds.isEmpty())
            val entry = state.entries.single()
            assertEquals(OperationStatus.Indeterminate, entry.status)
            assertEquals("Task execution stopped due to a fatal error.", entry.outcome)
            assertEquals(OperationStepStatus.Indeterminate, entry.steps.single().status)
            assertEquals(200L, entry.completedAtEpochMillis)
            assertEquals(listOf(entry), store.entries)
            assertEquals(listOf(entry), completions)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun nonExceptionErrorBeforeAdmissionRollsBackWithoutLeavingRunningEntryAndRethrows() =
        runTest {
            val fatalError = AssertionError("fatal pre-admission store crash")
            val uncaught = mutableListOf<Throwable>()
            val completions = mutableListOf<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>): Unit = throw fatalError
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = { 200L },
                    onCompletion = { completions += it },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(admission.await())

            assertEquals(1, uncaught.size)
            assertSame(fatalError, uncaught.single())
            assertTrue(
                coordinator.state.value.entries
                    .isEmpty(),
            )
            assertTrue(
                coordinator.state.value.liveOperationIds
                    .isEmpty(),
            )
            assertTrue(completions.isEmpty())
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun cancellationDuringFinalStepPersistencePreservesTerminalSucceededAndFailedReceipts() =
        runTest {
            for (expectedSuccess in listOf(true, false)) {
                val finalSaveStarted = CompletableDeferred<Unit>()
                val completions = mutableListOf<OperationJournalEntry>()
                val expectedStepStatus =
                    if (expectedSuccess) OperationStepStatus.Succeeded else OperationStepStatus.Failed
                val expectedEntryStatus =
                    if (expectedSuccess) OperationStatus.Succeeded else OperationStatus.Failed
                val expectedOutcome = if (expectedSuccess) "installed cleanly" else "checksum mismatch"
                var finalSaveAttempts = 0
                var persisted = emptyList<OperationJournalEntry>()
                val store =
                    object : OperationStore {
                        override suspend fun load(): List<OperationJournalEntry> = persisted

                        override suspend fun save(entries: List<OperationJournalEntry>) {
                            val savedStepStatus =
                                entries
                                    .singleOrNull()
                                    ?.steps
                                    ?.singleOrNull()
                                    ?.status
                            if (savedStepStatus == expectedStepStatus) {
                                finalSaveAttempts += 1
                                if (finalSaveAttempts == 1) {
                                    finalSaveStarted.complete(Unit)
                                    CompletableDeferred<Unit>().await()
                                }
                            }
                            persisted = entries
                        }
                    }
                val coordinator =
                    OperationCoordinator(
                        repository =
                            StubOperationRepository(
                                installHandler = { _, _ -> CommandOutcome(expectedSuccess, expectedOutcome) },
                            ),
                        store = store,
                        dispatcher = StandardTestDispatcher(testScheduler),
                        clock = { 300L },
                        onCompletion = { completions += it },
                    )
                coordinator.initialize()

                val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                finalSaveStarted.await()
                assertIs<OperationAdmission.Accepted>(admission.await())
                assertEquals(
                    expectedEntryStatus,
                    coordinator.state.value.entries
                        .single()
                        .status,
                )

                val shutdown = async { coordinator.shutdownAndJoin() }
                runCurrent()
                assertTrue(shutdown.await())

                val finalEntry =
                    coordinator.state.value.entries
                        .single()
                assertEquals(expectedEntryStatus, finalEntry.status)
                assertEquals(expectedStepStatus, finalEntry.steps.single().status)
                assertEquals(expectedOutcome, finalEntry.outcome)
                assertEquals(300L, finalEntry.completedAtEpochMillis)
                assertEquals(listOf(finalEntry), persisted)
                assertEquals(listOf(finalEntry), completions)
            }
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

    @Test
    fun backwardWallClockStepsAreClampedDuringCompletionAndInterruption() =
        runTest {
            val timestamps = ArrayDeque(listOf(-50L, 1_000L, 800L, 700L))
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { timestamps.removeFirst() },
                )
            coordinator.initialize()

            // Negative initial clock coerces startedAtEpochMillis to 0L.
            val firstAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(firstAdmission.await())
            val firstEntry = store.entries.single()
            assertEquals(0L, firstEntry.startedAtEpochMillis)
            assertTrue((firstEntry.completedAtEpochMillis ?: -1L) >= firstEntry.startedAtEpochMillis)
            assertTrue((firstEntry.steps.single().completedAtEpochMillis ?: -1L) >= firstEntry.startedAtEpochMillis)

            // Backward wall-clock jump after start clamps both step and entry completedAtEpochMillis.
            val backwardTimes = ArrayDeque(listOf(5_000L, 4_000L, 3_000L))
            val backwardStore = MemoryOperationStore()
            val backwardCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = backwardStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { backwardTimes.removeFirst() },
                )
            backwardCoordinator.initialize()
            val secondAdmission = backwardCoordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(secondAdmission.await())
            val secondEntry = backwardStore.entries.single()
            assertEquals(5_000L, secondEntry.startedAtEpochMillis)
            assertEquals(5_000L, secondEntry.steps.single().completedAtEpochMillis)
            assertEquals(5_000L, secondEntry.completedAtEpochMillis)
            assertTrue(backwardCoordinator.shutdownAndJoin())

            // Backward wall-clock jump during interruption clamps interrupted timestamps.
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val interruptTimes = ArrayDeque(listOf(9_000L, 1_000L))
            val interruptStore = MemoryOperationStore()
            val interruptCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                installStarted.complete(Unit)
                                installGate.await()
                                CommandOutcome(true, "installed")
                            },
                        ),
                    store = interruptStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { interruptTimes.removeFirst() },
                )
            interruptCoordinator.initialize()
            val thirdAdmission = interruptCoordinator.submit(SdkmanTransaction.Install("java", "21.0.5-tem"))
            runCurrent()
            installStarted.await()
            assertIs<OperationAdmission.Accepted>(thirdAdmission.await())

            val shutdown = async { interruptCoordinator.shutdownAndJoin() }
            runCurrent()
            assertTrue(shutdown.await())
            val interruptedEntry = interruptStore.entries.single()
            assertEquals(OperationStatus.Indeterminate, interruptedEntry.status)
            assertEquals(OperationStepStatus.Indeterminate, interruptedEntry.steps.single().status)
            assertEquals(9_000L, interruptedEntry.startedAtEpochMillis)
            assertEquals(9_000L, interruptedEntry.completedAtEpochMillis)
            assertEquals(9_000L, interruptedEntry.steps.single().completedAtEpochMillis)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun shutdownAndJoinWaitsForConcurrentInitializeAndObservesPersistFailure() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val runningEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Running)),
                )
            val loadStarted = CompletableDeferred<Unit>()
            val loadGate = CompletableDeferred<Unit>()
            var failSave = true
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> {
                        loadStarted.complete(Unit)
                        loadGate.await()
                        return listOf(runningEntry)
                    }

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSave) error("disk unavailable")
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfaction = mapOf(transaction.commands.single() to CommandSatisfaction.Unsatisfied),
                        ),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )

            val initJob = async { coordinator.initialize() }
            runCurrent()
            loadStarted.await()

            val shutdownJob = async { coordinator.shutdownAndJoin(timeoutMillis = 1_000L) }
            runCurrent()
            assertFalse(shutdownJob.isCompleted)

            loadGate.complete(Unit)
            runCurrent()
            initJob.await()
            assertFalse(shutdownJob.await())
            assertNotNull(coordinator.state.value.ledgerFailure)

            failSave = false
            assertTrue(coordinator.retryPersistence())
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun shutdownAndJoinWaitsForConcurrentReviewRemainingWhichRejectsAfterCloseWithoutMutating() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val interruptedEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Interrupted)),
                )
            val evidenceStarted = CompletableDeferred<Unit>()
            val evidenceGate = CompletableDeferred<Unit>()
            var saveCalls = 0
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(interruptedEntry)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = {
                                evidenceStarted.complete(Unit)
                                evidenceGate.await()
                                CommandSatisfaction.Satisfied
                            },
                        ),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            coordinator.initialize()

            val reviewJob = async { coordinator.reviewRemaining(1L) }
            runCurrent()
            evidenceStarted.await()

            val shutdownJob = async { coordinator.shutdownAndJoin(timeoutMillis = 1_000L) }
            runCurrent()
            assertFalse(shutdownJob.isCompleted)

            evidenceGate.complete(Unit)
            runCurrent()
            assertIs<OperationReview.Rejected>(reviewJob.await())
            assertTrue(shutdownJob.await())
            assertEquals(0, saveCalls)
            assertEquals(
                interruptedEntry,
                coordinator.state.value.entries
                    .single(),
            )
        }

    @Test
    fun shutdownAndJoinTimesOutWhenConcurrentReviewHoldsLifecyclePastDeadline() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val interruptedEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Interrupted)),
                )
            val evidenceStarted = CompletableDeferred<Unit>()
            val evidenceGate = CompletableDeferred<Unit>()
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = {
                                evidenceStarted.complete(Unit)
                                evidenceGate.await()
                                CommandSatisfaction.Unsatisfied
                            },
                        ),
                    store = MemoryOperationStore(listOf(interruptedEntry)),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            coordinator.initialize()

            val reviewJob = async { coordinator.reviewRemaining(1L) }
            runCurrent()
            evidenceStarted.await()

            val shutdownJob = async { coordinator.shutdownAndJoin(timeoutMillis = 50L) }
            runCurrent()
            advanceTimeBy(50L)
            runCurrent()
            assertFalse(shutdownJob.await())

            evidenceGate.complete(Unit)
            runCurrent()
            assertIs<OperationReview.Rejected>(reviewJob.await())
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun finalStepPostPersistFailurePreservesTerminalStatusNotifiesCompletionAndRequiresRetry() =
        runTest {
            var failPostExecutionSaves = false
            var persisted = emptyList<OperationJournalEntry>()
            val completions = mutableListOf<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failPostExecutionSaves) error("disk full")
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        failPostExecutionSaves = true
                        CommandOutcome(true, "installed")
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 250L },
                    onCompletion = { completions += it },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            val entry =
                coordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Succeeded, entry.status)
            assertEquals(OperationStepStatus.Succeeded, entry.steps.single().status)
            assertEquals("installed", entry.outcome)
            assertEquals(listOf(entry), completions)
            assertNotNull(coordinator.state.value.ledgerFailure)
            assertFalse(coordinator.shutdownAndJoin())

            failPostExecutionSaves = false
            assertTrue(coordinator.retryPersistence())
            assertTrue(coordinator.shutdownAndJoin())
            assertEquals(OperationStatus.Succeeded, persisted.single().status)
        }

    @Test
    fun finalSkippedStepPostPersistFailurePreservesFailedTerminalStatus() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            var failFinalStepSave = false
            var persisted = emptyList<OperationJournalEntry>()
            val completions = mutableListOf<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failFinalStepSave && entries.single().steps[1].status == OperationStepStatus.Skipped) {
                            error("disk full")
                        }
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        failFinalStepSave = true
                        CommandOutcome(false, "download failed")
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                    onCompletion = { completions += it },
                )
            coordinator.initialize()

            val admission = coordinator.submit(transaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            val entry =
                coordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Failed, entry.status)
            assertEquals(
                listOf(OperationStepStatus.Failed, OperationStepStatus.Skipped),
                entry.steps.map { it.status },
            )
            assertEquals("0 of 2 stable update steps succeeded.", entry.outcome)
            assertEquals(listOf(entry), completions)
            assertFalse(coordinator.shutdownAndJoin())

            failFinalStepSave = false
            assertTrue(coordinator.retryPersistence())
            assertTrue(coordinator.shutdownAndJoin())
            assertEquals(OperationStatus.Failed, persisted.single().status)
        }

    @Test
    fun narrowExecutorAndVerifierConstructorDrivesExecutionAndReview() =
        runTest {
            val installCommand = SdkmanTransaction.Install("gradle", "8.14")
            val interruptedEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = installCommand,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps = listOf(OperationStep(0, installCommand.commands.single(), OperationStepStatus.Interrupted)),
                )
            val executed = mutableListOf<String>()
            val executor =
                object : SdkmanCommandExecutor {
                    override suspend fun refreshCandidateMetadata(): CommandOutcome = CommandOutcome(true, "refreshed")

                    override suspend fun selfUpdate(): SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.UpToDate

                    override suspend fun install(
                        candidate: String,
                        version: String,
                    ): CommandOutcome {
                        executed += "install:$candidate:$version"
                        return CommandOutcome(true, "installed")
                    }

                    override suspend fun uninstall(
                        candidate: String,
                        version: String,
                    ): CommandOutcome = CommandOutcome(true, "uninstalled")

                    override suspend fun setDefault(
                        candidate: String,
                        version: String,
                    ): CommandOutcome = CommandOutcome(true, "defaulted")

                    override suspend fun cleanLocalOnly(
                        candidate: String,
                        versions: List<String>,
                    ): CommandOutcome = CommandOutcome(true, "cleaned")
                }
            var verifiedCalls = 0
            val verifier =
                object : SdkmanPostconditionVerifier {
                    override suspend fun commandSatisfaction(command: PlannedSdkmanCommand): CommandSatisfaction {
                        verifiedCalls += 1
                        return CommandSatisfaction.Satisfied
                    }
                }
            val store = MemoryOperationStore(listOf(interruptedEntry))
            val coordinator =
                OperationCoordinator(
                    executor = executor,
                    verifier = verifier,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )

            coordinator.initialize()

            val reviewed = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(interruptedEntry.id))
            assertEquals(1, verifiedCalls)
            assertEquals(OperationStatus.Succeeded, reviewed.entry.status)
            assertEquals(null, reviewed.transaction)

            val admission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())
            assertEquals(listOf("install:kotlin:2.2.0"), executed)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun reviewRemainingNoOpSkipsPersistence() =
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
            var saveCalls = 0
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(refreshEntry)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )

            coordinator.initialize()

            val reviewed = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(refreshEntry.id))
            assertEquals(refreshEntry, reviewed.entry)
            assertEquals(SdkmanTransaction.RefreshMetadata, reviewed.transaction)
            assertEquals(0, saveCalls)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun failedReviewRemainingSaveLeavesMemoryUnchangedAndDoesNotBlockShutdown() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val interruptedEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps = listOf(OperationStep(0, transaction.commands.single(), OperationStepStatus.Interrupted)),
                )
            var saveCalls = 0
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(interruptedEntry)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        error("disk full")
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfaction = mapOf(transaction.commands.single() to CommandSatisfaction.Satisfied),
                        ),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )

            coordinator.initialize()

            val review = assertIs<OperationReview.Rejected>(coordinator.reviewRemaining(interruptedEntry.id))
            assertEquals("Task reconciliation could not be saved.", review.reason)
            assertEquals(1, saveCalls)
            assertEquals(
                interruptedEntry,
                coordinator.state.value.entries
                    .single(),
            )
            assertNotNull(coordinator.state.value.ledgerFailure)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun reviewRemainingRejectsBeforeInitializeWithoutReadingEvidenceOrSaving() =
        runTest {
            var saveCalls = 0
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                    }
                }
            val repository = StubOperationRepository()
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )

            val review = assertIs<OperationReview.Rejected>(coordinator.reviewRemaining(1L))
            assertEquals("Operation coordinator is not ready.", review.reason)
            assertEquals(0, saveCalls)
            assertEquals(0, repository.commandSatisfactionCalls)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun submitOnAdmittedRunsAfterDurableAdmissionAndStrictlyBeforeExecutionAndCompletion() =
        runTest {
            val events = mutableListOf<String>()
            var failSaves = false
            val store =
                object : OperationStore {
                    var entries: List<OperationJournalEntry> = emptyList()

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSaves) error("read-only")
                        val latest = entries.first()
                        val stepStatus = latest.steps.single().status
                        events += "save:${latest.id}:${latest.status}:$stepStatus"
                        this.entries = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    installHandler = { candidate, version ->
                        events += "execute:$candidate:$version"
                        CommandOutcome(true, "installed")
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 250L },
                    onCompletion = { entry -> events += "complete:${entry.id}:${entry.status}" },
                )

            coordinator.initialize()

            val admittedIds = mutableListOf<Long>()
            val admission =
                coordinator.submit(SdkmanTransaction.Install("gradle", "8.14")) { id ->
                    admittedIds += id
                    events += "admitted:$id"
                    val state = coordinator.state.value
                    assertTrue(state.entries.any { it.id == id })
                    assertEquals(setOf(id), state.liveOperationIds)
                }
            runCurrent()
            val accepted = assertIs<OperationAdmission.Accepted>(admission.await())
            assertEquals(listOf(accepted.operationId), admittedIds)

            val admissionSaveIndex = events.indexOf("save:1:Running:Pending")
            val admittedIndex = events.indexOf("admitted:1")
            val executeIndex = events.indexOf("execute:gradle:8.14")
            val completeIndex = events.indexOf("complete:1:Succeeded")
            assertTrue(admissionSaveIndex >= 0, "Expected durable pre-admission save in $events")
            assertTrue(admittedIndex > admissionSaveIndex, "Expected onAdmitted after durable admission in $events")
            assertTrue(executeIndex > admittedIndex, "Expected execution after onAdmitted in $events")
            assertTrue(completeIndex > executeIndex, "Expected completion after execution in $events")

            // Rejected submissions must never invoke onAdmitted.
            failSaves = true
            var rejectedAdmittedCalled = false
            val rejected =
                coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0")) {
                    rejectedAdmittedCalled = true
                }
            runCurrent()
            assertIs<OperationAdmission.Rejected>(rejected.await())
            assertFalse(rejectedAdmittedCalled)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun observerNeverSeesPhantomEntryWhilePreAdmissionSaveSuspendsOrFails() =
        runTest {
            val saveStarted = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            var failNextSave = false
            var persisted = emptyList<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failNextSave) error("read-only ledger")
                        if (!saveStarted.isCompleted) {
                            saveStarted.complete(Unit)
                            releaseSave.await()
                        }
                        persisted = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            coordinator.initialize()

            val observedStates = mutableListOf<OperationCoordinatorState>()
            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    coordinator.state.collect { observedStates += it }
                }

            val firstAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            saveStarted.await()

            assertFalse(firstAdmission.isCompleted)
            assertTrue(
                coordinator.state.value.entries
                    .isEmpty(),
            )
            assertTrue(
                coordinator.state.value.liveOperationIds
                    .isEmpty(),
            )
            assertTrue(observedStates.all { it.entries.isEmpty() && it.liveOperationIds.isEmpty() })

            releaseSave.complete(Unit)
            runCurrent()
            val accepted = assertIs<OperationAdmission.Accepted>(firstAdmission.await())
            assertEquals(1, coordinator.state.value.entries.size)
            assertTrue(observedStates.any { accepted.operationId in it.liveOperationIds && it.entries.size == 1 })

            observedStates.clear()
            failNextSave = true
            val rejectedAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(rejectedAdmission.await())
            assertTrue(observedStates.all { it.entries.size == 1 && it.liveOperationIds.isEmpty() })

            collector.cancel()
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun cancellationCleanupFailureMarksUnpersistedAndAttachesSuppressedToPrimaryCancellation() =
        runTest {
            val primaryCancellation = CancellationException("cancelled externally")
            val cleanupCrash = AssertionError("cleanup save crash")
            val uncaught = mutableListOf<Throwable>()
            var crashOnSave = false
            var persisted = emptyList<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (crashOnSave) throw cleanupCrash
                        persisted = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                crashOnSave = true
                                throw primaryCancellation
                            },
                        ),
                    store = store,
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = { 200L },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            assertTrue(uncaught.isEmpty())
            val suppressed = primaryCancellation.suppressedExceptions.single()
            assertIs<AssertionError>(suppressed)
            assertEquals("cleanup save crash", suppressed.message)
            assertTrue(suppressed === cleanupCrash || suppressed.cause === cleanupCrash)
            assertTrue(
                coordinator.state.value.liveOperationIds
                    .isEmpty(),
            )
            assertEquals(
                OperationStatus.Indeterminate,
                coordinator.state.value.entries
                    .single()
                    .status,
            )
            assertEquals(
                OperationStepStatus.Indeterminate,
                coordinator.state.value.entries
                    .single()
                    .steps
                    .single()
                    .status,
            )
            assertNotNull(coordinator.state.value.ledgerFailure)
            assertTrue(coordinator.state.value.ledgerReadable)

            val blockedAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(blockedAdmission.await())

            assertFalse(coordinator.shutdownAndJoin())

            crashOnSave = false
            assertTrue(coordinator.retryPersistence())
            assertNull(coordinator.state.value.ledgerFailure)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun fatalErrorCleanupFailureMarksUnpersistedAndAttachesSuppressedToPrimaryError() =
        runTest {
            val primaryError = AssertionError("primary fatal error")
            val cleanupCrash = AssertionError("cleanup clock crash")
            val uncaught = mutableListOf<Throwable>()
            var failClock = false
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                failClock = true
                                throw primaryError
                            },
                        ),
                    store = store,
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = {
                        if (failClock) throw cleanupCrash
                        200L
                    },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            assertEquals(1, uncaught.size)
            assertSame(primaryError, uncaught.single())
            val suppressed = primaryError.suppressedExceptions.single()
            assertIs<AssertionError>(suppressed)
            assertEquals("cleanup clock crash", suppressed.message)
            assertTrue(suppressed === cleanupCrash || suppressed.cause === cleanupCrash)
            val state = coordinator.state.value
            assertTrue(state.liveOperationIds.isEmpty())
            val entry = state.entries.single()
            assertEquals(OperationStatus.Indeterminate, entry.status)
            assertEquals(200L, entry.completedAtEpochMillis)
            assertEquals(OperationStepStatus.Indeterminate, entry.steps.single().status)
            assertNotNull(state.ledgerFailure)
            assertTrue(state.ledgerReadable)

            val blockedAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(blockedAdmission.await())
            assertFalse(coordinator.shutdownAndJoin())

            assertTrue(coordinator.retryPersistence())
            assertNull(coordinator.state.value.ledgerFailure)
            assertEquals(OperationStatus.Indeterminate, store.entries.single().status)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun exceptionCleanupFailureTransitionsOutOfRunningSetsLedgerFailureAndBlocksNewSubmissions() =
        runTest {
            val uncaught = mutableListOf<Throwable>()
            var failClock = false
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = {
                        if (failClock) throw IllegalStateException("clock unavailable")
                        300L
                    },
                )
            coordinator.initialize()

            val admission =
                coordinator.submit(SdkmanTransaction.Install("gradle", "8.14")) {
                    failClock = true
                    throw IllegalStateException("admitted callback boom")
                }
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            assertTrue(uncaught.isEmpty())
            val state = coordinator.state.value
            assertTrue(state.liveOperationIds.isEmpty())
            val entry = state.entries.single()
            assertEquals(OperationStatus.Interrupted, entry.status)
            assertEquals(300L, entry.completedAtEpochMillis)
            assertNotNull(state.ledgerFailure)
            assertTrue(state.ledgerReadable)

            val blocked = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(blocked.await())
            assertFalse(coordinator.shutdownAndJoin())

            assertTrue(coordinator.retryPersistence())
            assertNull(coordinator.state.value.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, store.entries.single().status)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun onCompletionRunsAfterLifecycleLockReleasesAndIsolatesCallbackFailures() =
        runTest {
            val uncaught = mutableListOf<Throwable>()
            var reviewDuringCallback: OperationReview? = null
            var callbackCompletedSynchronously = false
            lateinit var coordinator: OperationCoordinator
            coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = MemoryOperationStore(),
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { uncaught += it },
                    clock = { 100L },
                    onCompletion = { entry ->
                        val probe =
                            CoroutineScope(UnconfinedTestDispatcher(testScheduler)).launch {
                                reviewDuringCallback = coordinator.reviewRemaining(entry.id)
                            }
                        callbackCompletedSynchronously = probe.isCompleted
                        throw IllegalStateException("non-fatal listener crash")
                    },
                )
            coordinator.initialize()

            val firstAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(firstAdmission.await())

            assertTrue(callbackCompletedSynchronously)
            assertIs<OperationReview.Reviewed>(reviewDuringCallback)
            assertTrue(uncaught.isEmpty())
            assertTrue(
                coordinator.state.value.liveOperationIds
                    .isEmpty(),
            )
            assertEquals(
                OperationStatus.Succeeded,
                coordinator.state.value.entries
                    .single()
                    .status,
            )
            assertTrue(coordinator.shutdownAndJoin())

            // When an abort Throwable is already in flight, callback failures attach via addSuppressed instead of replacing it.
            val primaryError = AssertionError("primary fatal error")
            val callbackError = IllegalStateException("callback blew up")
            val abortUncaught = mutableListOf<Throwable>()
            val abortCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ -> throw primaryError },
                        ),
                    store = MemoryOperationStore(),
                    dispatcher = CapturingTestDispatcher(StandardTestDispatcher(testScheduler)) { abortUncaught += it },
                    clock = { 200L },
                    onCompletion = { throw callbackError },
                )
            abortCoordinator.initialize()

            val abortAdmission = abortCoordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(abortAdmission.await())

            assertEquals(1, abortUncaught.size)
            assertSame(primaryError, abortUncaught.single())
            assertTrue(primaryError.suppressedExceptions.any { it === callbackError })
            assertTrue(abortCoordinator.shutdownAndJoin())
        }

    @Test
    fun blankExceptionMessagesUseFallbackTextAcrossLedgerAdmissionAndExecution() =
        runTest {
            // 1. Blank load failure falls back to "storage unavailable".
            val unreadableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = throw IllegalStateException("   ")

                    override suspend fun save(entries: List<OperationJournalEntry>) = Unit
                }
            val unreadableCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = unreadableStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            val unreadableState = unreadableCoordinator.initialize()
            assertEquals(
                "Task ledger could not be loaded: storage unavailable. " +
                    "Mutations are blocked; the original ledger is preserved.",
                unreadableState.ledgerFailure,
            )
            assertTrue(unreadableCoordinator.shutdownAndJoin())

            // 2. Blank save failure falls back to "storage unavailable".
            val unwritableStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = emptyList()

                    override suspend fun save(entries: List<OperationJournalEntry>): Unit = throw IllegalStateException(" \t\n ")
                }
            val unwritableCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = unwritableStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            unwritableCoordinator.initialize()
            val saveRejected = unwritableCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(saveRejected.await())
            assertEquals(
                "Task ledger could not be saved: storage unavailable.",
                unwritableCoordinator.state.value.ledgerFailure,
            )
            assertTrue(unwritableCoordinator.shutdownAndJoin())

            // 3. Blank pre-admission failure falls back to "unexpected failure".
            val preAdmissionCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = MemoryOperationStore(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { throw IllegalStateException("   ") },
                )
            preAdmissionCoordinator.initialize()
            val clockRejected = preAdmissionCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertEquals(
                OperationAdmission.Rejected("Task admission failed: unexpected failure."),
                clockRejected.await(),
            )
            assertTrue(preAdmissionCoordinator.shutdownAndJoin())

            // 4. Blank post-admission unexpected failure falls back to "unexpected failure".
            val postAdmissionCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = MemoryOperationStore(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            postAdmissionCoordinator.initialize()
            val postAdmission =
                postAdmissionCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14")) {
                    throw IllegalStateException("   ")
                }
            runCurrent()
            assertIs<OperationAdmission.Accepted>(postAdmission.await())
            val interrupted =
                postAdmissionCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Interrupted, interrupted.status)
            assertEquals("Task execution stopped: unexpected failure.", interrupted.outcome)
            assertTrue(postAdmissionCoordinator.shutdownAndJoin())

            // 5. Blank executor exception falls back to "Task outcome could not be verified.".
            val executionCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ -> throw IllegalStateException("   ") },
                        ),
                    store = MemoryOperationStore(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            executionCoordinator.initialize()
            val executed = executionCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(executed.await())
            val indeterminate =
                executionCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Indeterminate, indeterminate.status)
            assertEquals("Task outcome could not be verified.", indeterminate.outcome)
            assertEquals("Task outcome could not be verified.", indeterminate.steps.single().outcome)
            assertTrue(executionCoordinator.shutdownAndJoin())
        }

    @Test
    fun postExecutionClockFailurePreservesStepReceiptsWithoutDowngradingToInterrupted() =
        runTest {
            // 1. Final-step clock failure preserves terminal Succeeded receipt and persists it.
            var failFinalClock = false
            val finalStore = MemoryOperationStore()
            val finalCompletions = mutableListOf<OperationJournalEntry>()
            val finalCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                failFinalClock = true
                                CommandOutcome(true, "installed cleanly")
                            },
                        ),
                    store = finalStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = {
                        if (failFinalClock) throw IllegalStateException("clock unavailable")
                        200L
                    },
                    onCompletion = { finalCompletions += it },
                )
            finalCoordinator.initialize()

            val finalAdmission = finalCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Accepted>(finalAdmission.await())

            val finalEntry =
                finalCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Succeeded, finalEntry.status)
            assertEquals(OperationStepStatus.Succeeded, finalEntry.steps.single().status)
            assertEquals("installed cleanly", finalEntry.outcome)
            assertEquals(200L, finalEntry.completedAtEpochMillis)
            assertNull(finalEntry.resumeTransaction())
            assertEquals(listOf(finalEntry), finalStore.entries)
            assertEquals(listOf(finalEntry), finalCompletions)
            assertTrue(finalCoordinator.shutdownAndJoin())

            // 2. Non-final-step clock failure keeps the executed step Succeeded and never marks it resumable Interrupted.
            val multiTransaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            var failMultiClock = false
            val multiStore = MemoryOperationStore()
            val multiRepository =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        failMultiClock = true
                        CommandOutcome(true, "installed step 1")
                    },
                )
            val multiCoordinator =
                OperationCoordinator(
                    repository = multiRepository,
                    store = multiStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = {
                        if (failMultiClock) throw IllegalStateException("clock unavailable")
                        300L
                    },
                )
            multiCoordinator.initialize()

            val multiAdmission = multiCoordinator.submit(multiTransaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(multiAdmission.await())

            val multiEntry =
                multiCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Interrupted, multiEntry.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Pending),
                multiEntry.steps.map { it.status },
            )
            assertEquals("installed step 1", multiEntry.steps[0].outcome)
            assertEquals(300L, multiEntry.steps[0].completedAtEpochMillis)
            assertEquals(listOf("install:gradle:8.14"), multiRepository.mutationCalls)
            assertEquals(
                SdkmanTransaction.UpdateActivation(listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = false))),
                multiEntry.resumeTransaction(),
            )
            assertNotNull(multiCoordinator.state.value.ledgerFailure)
            assertFalse(multiCoordinator.shutdownAndJoin())

            assertTrue(multiCoordinator.retryPersistence())
            assertEquals(listOf(multiEntry), multiStore.entries)
            assertTrue(multiCoordinator.shutdownAndJoin())
        }

    @Test
    fun reviewRemainingFastRejectsWhenAnotherOperationIsLiveOrCoordinatorIsShuttingDown() =
        runTest {
            val historicalTx = SdkmanTransaction.Install("java", "21.0.5-tem")
            val historicalEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = historicalTx,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped earlier.",
                    steps =
                        listOf(
                            OperationStep(0, historicalTx.commands.single(), OperationStepStatus.Interrupted, "Stopped earlier.", 120L),
                        ),
                )
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            var saveCalls = 0
            var persisted = listOf(historicalEntry)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    satisfaction = mapOf(historicalTx.commands.single() to CommandSatisfaction.Unsatisfied),
                    installHandler = { _, _ ->
                        installStarted.complete(Unit)
                        installGate.await()
                        CommandOutcome(true, "installed")
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            coordinator.initialize()

            // No-op review on already-interrupted unsatisfied entry skips save and preserves diagnostics.
            val noOpReview = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(1L))
            assertEquals(historicalEntry, noOpReview.entry)
            assertEquals(0, saveCalls)

            // Start a second live operation holding the lifecycle mutex.
            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            installStarted.await()
            val accepted = assertIs<OperationAdmission.Accepted>(admission.await())
            val callsBeforeBusy = repository.commandSatisfactionCalls

            // Reviewing another entry (1L) and the live entry both fast-reject as Busy without blocking on lifecycle.
            val reviewOther = async { coordinator.reviewRemaining(1L) }
            val reviewLive = async { coordinator.reviewRemaining(accepted.operationId) }
            runCurrent()
            assertTrue(reviewOther.isCompleted)
            assertTrue(reviewLive.isCompleted)
            assertEquals(OperationReview.Busy, reviewOther.await())
            assertEquals(OperationReview.Busy, reviewLive.await())
            assertEquals(callsBeforeBusy, repository.commandSatisfactionCalls)

            // Once close() is called while still draining, reviewRemaining fast-rejects as shutting down.
            coordinator.close()
            val reviewDuringShutdown = async { coordinator.reviewRemaining(1L) }
            runCurrent()
            assertTrue(reviewDuringShutdown.isCompleted)
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                reviewDuringShutdown.await(),
            )
            assertEquals(callsBeforeBusy, repository.commandSatisfactionCalls)

            installGate.complete(Unit)
            runCurrent()
            assertTrue(coordinator.shutdownAndJoin())

            // After shutdown completes, reviewRemaining still fast-rejects as shutting down.
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                coordinator.reviewRemaining(1L),
            )
        }

    @Test
    fun fatalErrorDuringStartupReconciliationSaveMarksUnpersistedSetsLedgerFailureAndAllowsRetry() =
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
            val fatalError = AssertionError("fatal startup save crash")
            var failFirstSave = true
            var persisted = listOf(stored)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failFirstSave) {
                            failFirstSave = false
                            throw fatalError
                        }
                        persisted = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfaction = mapOf(transaction.commands.single() to CommandSatisfaction.Unsatisfied),
                        ),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 50L },
                )

            val thrown = assertFailsWith<AssertionError> { coordinator.initialize() }
            assertSame(fatalError, thrown)

            val state = coordinator.state.value
            assertTrue(state.initialized)
            assertTrue(state.ledgerReadable)
            assertEquals("Task ledger startup reconciliation failed due to a fatal error.", state.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, state.entries.single().status)
            assertEquals(OperationStatus.Running, persisted.single().status)

            val blockedAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(blockedAdmission.await())
            assertFalse(coordinator.shutdownAndJoin(timeoutMillis = 0L))

            assertTrue(coordinator.retryPersistence())
            assertNull(coordinator.state.value.ledgerFailure)
            assertEquals(OperationStatus.Interrupted, persisted.single().status)
            assertTrue(coordinator.shutdownAndJoin(timeoutMillis = 0L))
        }

    @Test
    fun shutdownAndJoinRespectsNonPositiveTimeoutsForIdleAndBusyCoordinators() =
        runTest {
            // 1. Idle coordinator succeeds immediately even with 0 or negative timeout.
            val idleCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = MemoryOperationStore(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            idleCoordinator.initialize()
            assertTrue(idleCoordinator.shutdownAndJoin(timeoutMillis = 0L))
            assertTrue(idleCoordinator.shutdownAndJoin(timeoutMillis = -1L))

            // 2. Busy coordinator (lifecycle held by reviewRemaining) returns false immediately on non-positive timeout.
            val tx = SdkmanTransaction.Install("gradle", "8.14")
            val interrupted =
                OperationJournalEntry(
                    id = 1L,
                    transaction = tx,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps = listOf(OperationStep(0, tx.commands.single(), OperationStepStatus.Interrupted, "Interrupted.", 120L)),
                )
            val evidenceStarted = CompletableDeferred<Unit>()
            val evidenceGate = CompletableDeferred<Unit>()
            val busyCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = {
                                evidenceStarted.complete(Unit)
                                evidenceGate.await()
                                CommandSatisfaction.Unsatisfied
                            },
                        ),
                    store = MemoryOperationStore(listOf(interrupted)),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            busyCoordinator.initialize()

            val reviewJob = async { busyCoordinator.reviewRemaining(1L) }
            runCurrent()
            evidenceStarted.await()

            assertFalse(busyCoordinator.shutdownAndJoin(timeoutMillis = 0L))
            assertFalse(busyCoordinator.shutdownAndJoin(timeoutMillis = -5L))

            evidenceGate.complete(Unit)
            runCurrent()
            assertIs<OperationReview.Rejected>(reviewJob.await())
            assertTrue(busyCoordinator.shutdownAndJoin(timeoutMillis = 0L))
        }

    @Test
    fun cancellationBetweenStepsLeavesNextStepPendingWithoutMarkingRunningOrSkipped() =
        runTest {
            // 1. Cancellation after a succeeded step leaves the following step Pending (never Running or Interrupted).
            val succeededTx =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            lateinit var succeededCoordinator: OperationCoordinator
            val succeededRepo =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        succeededCoordinator.close()
                        CommandOutcome(true, "installed")
                    },
                )
            val succeededStore = MemoryOperationStore()
            succeededCoordinator =
                OperationCoordinator(
                    repository = succeededRepo,
                    store = succeededStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            succeededCoordinator.initialize()

            val succeededAdmission = succeededCoordinator.submit(succeededTx)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(succeededAdmission.await())
            assertTrue(succeededCoordinator.shutdownAndJoin())

            val succeededEntry = succeededStore.entries.single()
            assertEquals(OperationStatus.Interrupted, succeededEntry.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Pending),
                succeededEntry.steps.map { it.status },
            )
            assertEquals(listOf("install:gradle:8.14"), succeededRepo.mutationCalls)

            // 2. Cancellation after a failed install leaves the dependent SetDefault Pending (not Skipped).
            lateinit var failedCoordinator: OperationCoordinator
            val failedRepo =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        failedCoordinator.close()
                        CommandOutcome(false, "download failed")
                    },
                )
            val failedStore = MemoryOperationStore()
            failedCoordinator =
                OperationCoordinator(
                    repository = failedRepo,
                    store = failedStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            failedCoordinator.initialize()

            val failedAdmission = failedCoordinator.submit(succeededTx)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(failedAdmission.await())
            assertTrue(failedCoordinator.shutdownAndJoin())

            val failedEntry = failedStore.entries.single()
            assertEquals(OperationStatus.Interrupted, failedEntry.status)
            assertEquals(
                listOf(OperationStepStatus.Failed, OperationStepStatus.Pending),
                failedEntry.steps.map { it.status },
            )
            assertEquals(listOf("install:gradle:8.14"), failedRepo.mutationCalls)
        }

    @Test
    fun indeterminateInstallSkipsDependentSetDefaultWithHonestCopyAndAllowsLaterIndependentTargets() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(
                        UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                        UpdateActivationTarget("kotlin", "2.2.0", requiresInstall = true),
                    ),
                )
            val repository =
                StubOperationRepository(
                    installHandler = { candidate, _ ->
                        if (candidate == "gradle") {
                            CommandOutcome(
                                success = false,
                                message = "Install verification timed out.",
                                status = CommandOutcomeStatus.Indeterminate,
                            )
                        } else {
                            CommandOutcome(true, "installed kotlin")
                        }
                    },
                )
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            coordinator.initialize()

            val admission = coordinator.submit(transaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            val entry = store.entries.single()
            assertEquals(OperationStatus.Indeterminate, entry.status)
            assertEquals(
                listOf(
                    OperationStepStatus.Indeterminate,
                    OperationStepStatus.Succeeded,
                    OperationStepStatus.Skipped,
                    OperationStepStatus.Succeeded,
                ),
                entry.steps.map { it.status },
            )
            assertEquals(
                "Skipped because the required install could not be verified.",
                entry.steps[2].outcome,
            )
            assertEquals("2 of 4 stable update steps succeeded.", entry.outcome)
            assertEquals(
                listOf("install:gradle:8.14", "install:kotlin:2.2.0", "default:kotlin:2.2.0"),
                repository.mutationCalls,
            )

            // Definite install failure preserves the definite skip explanation.
            val failedRepo =
                StubOperationRepository(
                    installHandler = { _, _ -> CommandOutcome(false, "checksum mismatch") },
                )
            val failedStore = MemoryOperationStore()
            val failedCoordinator =
                OperationCoordinator(
                    repository = failedRepo,
                    store = failedStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 400L },
                )
            failedCoordinator.initialize()
            val failedAdmission =
                failedCoordinator.submit(
                    SdkmanTransaction.UpdateActivation(
                        listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                    ),
                )
            runCurrent()
            assertIs<OperationAdmission.Accepted>(failedAdmission.await())
            val failedEntry = failedStore.entries.single()
            assertEquals(OperationStatus.Failed, failedEntry.status)
            assertEquals(
                "Skipped because the required install did not succeed.",
                failedEntry.steps[1].outcome,
            )

            assertTrue(coordinator.shutdownAndJoin())
            assertTrue(failedCoordinator.shutdownAndJoin())
        }

    @Test
    fun reviewRemainingImmediatelyReturnsBusyWhileSubmitSuspendsInPreAdmissionSave() =
        runTest {
            val historicalTx = SdkmanTransaction.Install("java", "21.0.5-tem")
            val historicalEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = historicalTx,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped earlier.",
                    steps =
                        listOf(
                            OperationStep(0, historicalTx.commands.single(), OperationStepStatus.Interrupted, "Stopped earlier.", 120L),
                        ),
                )
            val saveStarted = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            var failFirstSave = false
            var persisted = listOf(historicalEntry)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (!saveStarted.isCompleted) {
                            saveStarted.complete(Unit)
                            releaseSave.await()
                            if (failFirstSave) error("read-only")
                        }
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    satisfaction = mapOf(historicalTx.commands.single() to CommandSatisfaction.Unsatisfied),
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            coordinator.initialize()

            val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            saveStarted.await()

            // No phantom entry or live ID is published while pre-admission save is in flight.
            assertFalse(admission.isCompleted)
            assertEquals(listOf(historicalEntry), coordinator.state.value.entries)
            assertTrue(
                coordinator.state.value.liveOperationIds
                    .isEmpty(),
            )

            // reviewRemaining fast-rejects as Busy without suspending on lifecycle.
            val busyReview = async { coordinator.reviewRemaining(historicalEntry.id) }
            runCurrent()
            assertTrue(busyReview.isCompleted)
            assertEquals(OperationReview.Busy, busyReview.await())
            assertEquals(0, repository.commandSatisfactionCalls)

            // Once pre-admission save fails and lifecycle releases, reviewRemaining is no longer Busy.
            failFirstSave = true
            releaseSave.complete(Unit)
            runCurrent()
            assertIs<OperationAdmission.Rejected>(admission.await())
            assertTrue(coordinator.retryPersistenceIfNeeded())
            val reviewedAfter = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(historicalEntry.id))
            assertEquals(historicalEntry, reviewedAfter.entry)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun orphanedRunningStepOnNonRunningEntryIsReconciledAndPersistedOnStartup() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )
            val orphanedUnsatisfied =
                OperationJournalEntry(
                    id = 7L,
                    transaction = transaction,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 150L,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted earlier.",
                    steps =
                        listOf(
                            OperationStep(0, transaction.commands[0], OperationStepStatus.Succeeded, "installed", 120L),
                            OperationStep(1, transaction.commands[1], OperationStepStatus.Running),
                        ),
                )
            val orphanedSatisfied =
                OperationJournalEntry(
                    id = 8L,
                    transaction = SdkmanTransaction.Install("kotlin", "2.2.0"),
                    startedAtEpochMillis = 200L,
                    completedAtEpochMillis = 220L,
                    status = OperationStatus.Failed,
                    outcome = "Recorded partial failure.",
                    steps =
                        listOf(
                            OperationStep(
                                0,
                                SdkmanTransaction.Install("kotlin", "2.2.0").commands.single(),
                                OperationStepStatus.Running,
                            ),
                        ),
                )
            var saveCalls = 0
            var persisted = listOf(orphanedUnsatisfied, orphanedSatisfied)
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        persisted = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    satisfaction =
                        mapOf(
                            transaction.commands[1] to CommandSatisfaction.Unsatisfied,
                            orphanedSatisfied.steps
                                .single()
                                .command to CommandSatisfaction.Satisfied,
                        ),
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )

            val initialized = coordinator.initialize()
            assertEquals(1, saveCalls)
            assertNull(initialized.ledgerFailure)
            assertFalse(initialized.hasUnpersistedChanges)
            assertFalse(initialized.hasPendingPersistenceRetry)

            val reconciledFirst = initialized.entries.first { it.id == 7L }
            assertEquals(OperationStatus.Interrupted, reconciledFirst.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Interrupted),
                reconciledFirst.steps.map { it.status },
            )

            val reconciledSecond = initialized.entries.first { it.id == 8L }
            assertEquals(OperationStatus.Succeeded, reconciledSecond.status)
            assertEquals(OperationStepStatus.Succeeded, reconciledSecond.steps.single().status)
            assertEquals(initialized.entries, persisted)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun cleanLocalOnlyDispatchesSingletonCallsPerVersionAndRecordsStepReceipts() =
        runTest {
            val repository = StubOperationRepository()
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            coordinator.initialize()

            val admission =
                coordinator.submit(
                    SdkmanTransaction.CleanLocalOnly("java", listOf("17.0.1-tem", "21.0.5-tem")),
                )
            runCurrent()
            assertIs<OperationAdmission.Accepted>(admission.await())

            assertEquals(
                listOf("clean:java:17.0.1-tem", "clean:java:21.0.5-tem"),
                repository.mutationCalls,
            )
            val entry = store.entries.single()
            assertEquals(OperationStatus.Succeeded, entry.status)
            assertEquals("2 of 2 cleanup steps succeeded.", entry.outcome)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Succeeded),
                entry.steps.map { it.status },
            )
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun concurrentQueuedSubmitsSerializeUnderSingleLifecycleOwner() =
        runTest {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var activeExecutions = 0
            var maxConcurrentExecutions = 0
            val events = mutableListOf<String>()
            val repository =
                StubOperationRepository(
                    installHandler = { candidate, version ->
                        activeExecutions += 1
                        maxConcurrentExecutions = maxOf(maxConcurrentExecutions, activeExecutions)
                        events += "start:$candidate:$version"
                        if (candidate == "gradle") {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        events += "end:$candidate:$version"
                        activeExecutions -= 1
                        CommandOutcome(true, "installed $candidate")
                    },
                )
            val store = MemoryOperationStore()
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                    onCompletion = { entry -> events += "complete:${entry.id}" },
                )
            coordinator.initialize()

            val firstAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            firstStarted.await()
            val firstAccepted = assertIs<OperationAdmission.Accepted>(firstAdmission.await())
            assertEquals(1L, firstAccepted.operationId)

            val secondAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertFalse(secondAdmission.isCompleted)
            assertEquals(setOf(1L), coordinator.state.value.liveOperationIds)

            releaseFirst.complete(Unit)
            runCurrent()
            val secondAccepted = assertIs<OperationAdmission.Accepted>(secondAdmission.await())
            assertEquals(2L, secondAccepted.operationId)
            assertEquals(1, maxConcurrentExecutions)
            assertTrue(
                events.indexOf("end:gradle:8.14") < events.indexOf("start:kotlin:2.2.0"),
                "Expected first operation to finish before second started in $events",
            )
            assertEquals(listOf(2L, 1L), store.entries.map { it.id })
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun nonPositiveReceiptTimeoutIsRejectedByBothConstructors() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repo = StubOperationRepository()
            val store = MemoryOperationStore()

            for (invalidTimeout in listOf(0L, -1L, Long.MIN_VALUE)) {
                val primaryError =
                    assertFailsWith<IllegalArgumentException> {
                        OperationCoordinator(
                            executor = repo,
                            verifier = repo,
                            store = store,
                            dispatcher = dispatcher,
                            clock = { 100L },
                            receiptTimeoutMillis = invalidTimeout,
                        )
                    }
                assertEquals("Receipt timeout must be positive.", primaryError.message)

                val secondaryError =
                    assertFailsWith<IllegalArgumentException> {
                        OperationCoordinator(
                            repository = repo,
                            store = store,
                            dispatcher = dispatcher,
                            clock = { 100L },
                            receiptTimeoutMillis = invalidTimeout,
                        )
                    }
                assertEquals("Receipt timeout must be positive.", secondaryError.message)
            }
        }

    @Test
    fun retryPersistenceIfNeededNoOpsWhenCleanUninitializedOrUnreadableAndRetriesOnlyWhenPending() =
        runTest {
            // 1. Uninitialized and clean ledgers skip store.save().
            var saveCalls = 0
            var failSaves = false
            var persisted = emptyList<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        if (failSaves) error("disk full")
                        persisted = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )

            assertFalse(coordinator.hasPendingPersistenceRetry)
            assertFalse(coordinator.state.value.hasUnpersistedChanges)
            assertTrue(coordinator.retryPersistenceIfNeeded())
            assertEquals(0, saveCalls)
            assertFalse(coordinator.retryPersistence())
            assertEquals(0, saveCalls)

            coordinator.initialize()
            assertFalse(coordinator.hasPendingPersistenceRetry)
            assertTrue(coordinator.retryPersistenceIfNeeded())
            assertEquals(0, saveCalls)

            // 2. Rolled-back pre-admission save failure sets ledgerFailure (hasPendingPersistenceRetry = true, hasUnpersistedChanges = false).
            failSaves = true
            val rejected = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(rejected.await())
            assertEquals(1, saveCalls)
            assertFalse(coordinator.state.value.hasUnpersistedChanges)
            assertTrue(coordinator.hasPendingPersistenceRetry)
            assertTrue(coordinator.state.value.hasPendingPersistenceRetry)

            // Retry while failing returns false and keeps pending flag set.
            assertFalse(coordinator.retryPersistenceIfNeeded())
            assertEquals(2, saveCalls)
            assertTrue(coordinator.hasPendingPersistenceRetry)

            // Retry after recovery saves once, clears pending flag, and subsequent calls no-op.
            failSaves = false
            assertTrue(coordinator.retryPersistenceIfNeeded())
            assertEquals(3, saveCalls)
            assertFalse(coordinator.hasPendingPersistenceRetry)
            assertNull(coordinator.state.value.ledgerFailure)

            assertTrue(coordinator.retryPersistenceIfNeeded())
            assertEquals(3, saveCalls)
            assertTrue(coordinator.shutdownAndJoin())

            // 3. Unreadable startup ledger does not mark retryable and never invokes store.save().
            var unreadableSaveCalls = 0
            val unreadableCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store =
                        object : OperationStore {
                            override suspend fun load(): List<OperationJournalEntry> = error("corrupt")

                            override suspend fun save(entries: List<OperationJournalEntry>) {
                                unreadableSaveCalls += 1
                            }
                        },
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            unreadableCoordinator.initialize()
            assertFalse(unreadableCoordinator.hasPendingPersistenceRetry)
            assertFalse(unreadableCoordinator.state.value.hasUnpersistedChanges)
            assertTrue(unreadableCoordinator.retryPersistenceIfNeeded())
            assertFalse(unreadableCoordinator.retryPersistence())
            assertEquals(0, unreadableSaveCalls)
            assertTrue(unreadableCoordinator.shutdownAndJoin())
        }

    @Test
    fun midStepLedgerSaveFailureStopsExecutionBeforeLaterMutationsAndRequiresRetry() =
        runTest {
            val transaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(UpdateActivationTarget("gradle", "8.14", requiresInstall = true)),
                )

            // 1. Pre-dispatch Running save failure stops before executing step 0.
            var failPreDispatchSave = false
            var preDispatchPersisted = emptyList<OperationJournalEntry>()
            val preDispatchStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = preDispatchPersisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failPreDispatchSave && entries.single().steps[0].status == OperationStepStatus.Running) {
                            error("disk full")
                        }
                        if (failPreDispatchSave && entries.single().status == OperationStatus.Interrupted) {
                            error("disk full")
                        }
                        preDispatchPersisted = entries
                    }
                }
            val preDispatchRepo = StubOperationRepository()
            val preDispatchCoordinator =
                OperationCoordinator(
                    repository = preDispatchRepo,
                    store = preDispatchStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            preDispatchCoordinator.initialize()
            failPreDispatchSave = true

            val preAdmission = preDispatchCoordinator.submit(transaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(preAdmission.await())

            val preEntry =
                preDispatchCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Interrupted, preEntry.status)
            assertEquals(
                listOf(OperationStepStatus.Interrupted, OperationStepStatus.Pending),
                preEntry.steps.map { it.status },
            )
            assertEquals(
                "Task ledger could not record step 1; execution stopped before any later mutation.",
                preEntry.outcome,
            )
            assertTrue(preDispatchRepo.mutationCalls.isEmpty())
            assertTrue(preDispatchCoordinator.state.value.hasUnpersistedChanges)
            assertTrue(preDispatchCoordinator.hasPendingPersistenceRetry)
            assertFalse(preDispatchCoordinator.shutdownAndJoin())

            failPreDispatchSave = false
            assertTrue(preDispatchCoordinator.retryPersistenceIfNeeded())
            assertFalse(preDispatchCoordinator.state.value.hasUnpersistedChanges)
            assertEquals(listOf(preEntry), preDispatchPersisted)
            assertTrue(preDispatchCoordinator.shutdownAndJoin())

            // 2. Post-execution non-final step save failure preserves step 0 Succeeded receipt and stops before step 1.
            var failAfterStepZero = false
            var postStepPersisted = emptyList<OperationJournalEntry>()
            val postStepStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = postStepPersisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failAfterStepZero) error("disk full")
                        postStepPersisted = entries
                    }
                }
            val postStepRepo =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        failAfterStepZero = true
                        CommandOutcome(true, "installed gradle")
                    },
                )
            val postStepCoordinator =
                OperationCoordinator(
                    repository = postStepRepo,
                    store = postStepStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            postStepCoordinator.initialize()

            val postAdmission = postStepCoordinator.submit(transaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(postAdmission.await())

            val postEntry =
                postStepCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Interrupted, postEntry.status)
            assertEquals(
                listOf(OperationStepStatus.Succeeded, OperationStepStatus.Pending),
                postEntry.steps.map { it.status },
            )
            assertEquals("installed gradle", postEntry.steps[0].outcome)
            assertEquals(listOf("install:gradle:8.14"), postStepRepo.mutationCalls)
            assertTrue(postStepCoordinator.state.value.hasUnpersistedChanges)
            assertTrue(postStepCoordinator.hasPendingPersistenceRetry)
            assertFalse(postStepCoordinator.shutdownAndJoin())

            failAfterStepZero = false
            assertTrue(postStepCoordinator.retryPersistenceIfNeeded())
            assertEquals(listOf(postEntry), postStepPersisted)
            assertTrue(postStepCoordinator.shutdownAndJoin())
        }

    @Test
    fun submitAndReviewRemainingRejectDuringShutdownAndForUnknownTaskId() =
        runTest {
            val installStarted = CompletableDeferred<Unit>()
            val releaseInstall = CompletableDeferred<Unit>()
            var saveCalls = 0
            val store =
                object : OperationStore {
                    var entries: List<OperationJournalEntry> = emptyList()

                    override suspend fun load(): List<OperationJournalEntry> = entries

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        saveCalls += 1
                        this.entries = entries
                    }
                }
            val repository =
                StubOperationRepository(
                    installHandler = { _, _ ->
                        installStarted.complete(Unit)
                        releaseInstall.await()
                        CommandOutcome(true, "installed")
                    },
                )
            val coordinator =
                OperationCoordinator(
                    repository = repository,
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 100L },
                )
            coordinator.initialize()

            // Unknown task ID is rejected without reading evidence or writing the ledger.
            assertEquals(
                OperationReview.Rejected("Task not found."),
                coordinator.reviewRemaining(999L),
            )
            assertEquals(0, saveCalls)
            assertEquals(0, repository.commandSatisfactionCalls)

            // Start an active operation and queue a second submit behind it, then close().
            val firstAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            installStarted.await()
            assertIs<OperationAdmission.Accepted>(firstAdmission.await())

            val queuedAdmission = coordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertFalse(queuedAdmission.isCompleted)

            coordinator.close()

            // New submissions immediately reject as shutting down.
            val afterCloseAdmission = coordinator.submit(SdkmanTransaction.Install("maven", "3.9.9"))
            assertTrue(afterCloseAdmission.isCompleted)
            assertEquals(
                OperationAdmission.Rejected("Operation coordinator is shutting down."),
                afterCloseAdmission.await(),
            )
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                coordinator.reviewRemaining(999L),
            )

            releaseInstall.complete(Unit)
            runCurrent()
            assertIs<OperationAdmission.Rejected>(queuedAdmission.await())
            assertEquals(listOf("install:gradle:8.14"), repository.mutationCalls)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun reviewRemainingFastReturnsBusyDuringPreDispatchAndQueuedSubmitHandoffWindows() =
        runTest {
            val historicalTx = SdkmanTransaction.Install("java", "21.0.5-tem")
            val historicalEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = historicalTx,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped earlier.",
                    steps =
                        listOf(
                            OperationStep(0, historicalTx.commands.single(), OperationStepStatus.Interrupted, "Stopped earlier.", 120L),
                        ),
                )

            // 1. Pre-dispatch window: submit() was called on StandardTestDispatcher but its coroutine has not run yet.
            val preDispatchRepo =
                StubOperationRepository(
                    satisfaction = mapOf(historicalTx.commands.single() to CommandSatisfaction.Unsatisfied),
                )
            val preDispatchCoordinator =
                OperationCoordinator(
                    repository = preDispatchRepo,
                    store = MemoryOperationStore(listOf(historicalEntry)),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            preDispatchCoordinator.initialize()

            val preDispatchAdmission = preDispatchCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            // Without runCurrent(), the submitted coroutine has not acquired lifecycle yet,
            // yet reviewRemaining must immediately return Busy and never read satisfaction evidence.
            assertEquals(OperationReview.Busy, preDispatchCoordinator.reviewRemaining(historicalEntry.id))
            assertEquals(0, preDispatchRepo.commandSatisfactionCalls)

            runCurrent()
            assertIs<OperationAdmission.Accepted>(preDispatchAdmission.await())
            // Once the submission finishes, pendingSubmissions returns to 0 and reviewRemaining succeeds.
            assertIs<OperationReview.Reviewed>(preDispatchCoordinator.reviewRemaining(historicalEntry.id))
            assertEquals(1, preDispatchRepo.commandSatisfactionCalls)
            assertTrue(preDispatchCoordinator.shutdownAndJoin())

            // 2. Queued-submit handoff window: while op 1 unlocks lifecycle and fires onCompletion,
            //    op 2 is queued waiting on lifecycle; reviewRemaining must return Busy during the handoff.
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val handoffReviews = mutableMapOf<Long, OperationReview>()
            lateinit var handoffCoordinator: OperationCoordinator
            val handoffRepo =
                StubOperationRepository(
                    satisfaction = mapOf(historicalTx.commands.single() to CommandSatisfaction.Unsatisfied),
                    installHandler = { candidate, _ ->
                        if (candidate == "gradle") {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        CommandOutcome(true, "installed $candidate")
                    },
                )
            handoffCoordinator =
                OperationCoordinator(
                    repository = handoffRepo,
                    store = MemoryOperationStore(listOf(historicalEntry)),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                    onCompletion = { entry ->
                        val probe =
                            CoroutineScope(UnconfinedTestDispatcher(testScheduler)).launch {
                                handoffReviews[entry.id] = handoffCoordinator.reviewRemaining(historicalEntry.id)
                            }
                        assertTrue(probe.isCompleted)
                    },
                )
            handoffCoordinator.initialize()

            val firstAdmission = handoffCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            firstStarted.await()
            val firstAccepted = assertIs<OperationAdmission.Accepted>(firstAdmission.await())

            val queuedAdmission = handoffCoordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            assertFalse(queuedAdmission.isCompleted)

            releaseFirst.complete(Unit)
            runCurrent()
            val secondAccepted = assertIs<OperationAdmission.Accepted>(queuedAdmission.await())

            assertEquals(OperationReview.Busy, handoffReviews[firstAccepted.operationId])
            assertIs<OperationReview.Reviewed>(handoffReviews[secondAccepted.operationId])
            assertTrue(handoffCoordinator.shutdownAndJoin())
        }

    @Test
    fun maxLongOperationIdPreventsWraparoundAndRejectsNewAdmissionsCleanly() =
        runTest {
            val existingTx = SdkmanTransaction.Install("java", "21.0.5-tem")

            // 1. Ledger already containing Long.MAX_VALUE initializes cleanly, blocks new admissions, and allows review.
            val maxIdEntry =
                OperationJournalEntry(
                    id = Long.MAX_VALUE,
                    transaction = existingTx,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped earlier.",
                    steps =
                        listOf(
                            OperationStep(0, existingTx.commands.single(), OperationStepStatus.Interrupted, "Stopped earlier.", 120L),
                        ),
                )
            var exhaustedSaveCalls = 0
            val exhaustedStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(maxIdEntry)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        exhaustedSaveCalls += 1
                    }
                }
            val exhaustedRepo =
                StubOperationRepository(
                    satisfaction = mapOf(existingTx.commands.single() to CommandSatisfaction.Unsatisfied),
                )
            val exhaustedCoordinator =
                OperationCoordinator(
                    repository = exhaustedRepo,
                    store = exhaustedStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )

            val initialized = exhaustedCoordinator.initialize()
            assertTrue(initialized.initialized)
            assertTrue(initialized.ledgerReadable)
            assertNull(initialized.ledgerFailure)

            val rejected = exhaustedCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            val rejectedOutcome = assertIs<OperationAdmission.Rejected>(rejected.await())
            assertTrue(rejectedOutcome.reason.contains("exhausted", ignoreCase = true))
            assertEquals(0, exhaustedSaveCalls)
            assertTrue(exhaustedRepo.mutationCalls.isEmpty())
            assertEquals(listOf(maxIdEntry), exhaustedCoordinator.state.value.entries)
            // Reviewing existing entries remains available even when no new IDs can be allocated.
            assertIs<OperationReview.Reviewed>(exhaustedCoordinator.reviewRemaining(Long.MAX_VALUE))
            assertTrue(exhaustedCoordinator.shutdownAndJoin())

            // 2. Ledger containing Long.MAX_VALUE - 1 admits Long.MAX_VALUE once, then rejects the next admission without wrapping.
            val penultimateEntry = maxIdEntry.copy(id = Long.MAX_VALUE - 1L)
            val boundaryStore = MemoryOperationStore(listOf(penultimateEntry))
            val boundaryRepo = StubOperationRepository()
            val boundaryCoordinator =
                OperationCoordinator(
                    repository = boundaryRepo,
                    store = boundaryStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            boundaryCoordinator.initialize()

            val finalValidAdmission = boundaryCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            val accepted = assertIs<OperationAdmission.Accepted>(finalValidAdmission.await())
            assertEquals(Long.MAX_VALUE, accepted.operationId)

            val wrappedAdmission = boundaryCoordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            val wrappedRejected = assertIs<OperationAdmission.Rejected>(wrappedAdmission.await())
            assertTrue(wrappedRejected.reason.contains("exhausted", ignoreCase = true))
            assertEquals(listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1L), boundaryStore.entries.map { it.id })
            assertEquals(listOf("install:gradle:8.14"), boundaryRepo.mutationCalls)
            assertTrue(boundaryCoordinator.shutdownAndJoin())
        }

    @Test
    fun interruptionAfterEarlierIndeterminateStepClassifiesAsIndeterminateAndReviewNoOpsWithoutSaving() =
        runTest {
            val multiTransaction =
                SdkmanTransaction.UpdateActivation(
                    listOf(
                        UpdateActivationTarget("gradle", "8.14", requiresInstall = true),
                        UpdateActivationTarget("kotlin", "2.2.0", requiresInstall = true),
                    ),
                )

            // 1. Mid-step ledger failure after step 0 ended Indeterminate classifies the entry as Indeterminate.
            var failAfterStepZero = false
            var ledgerPersisted = emptyList<OperationJournalEntry>()
            val ledgerStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = ledgerPersisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failAfterStepZero) error("disk full")
                        ledgerPersisted = entries
                    }
                }
            val ledgerCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                failAfterStepZero = true
                                CommandOutcome(
                                    success = false,
                                    message = "Install timed out before verification.",
                                    status = CommandOutcomeStatus.Indeterminate,
                                )
                            },
                        ),
                    store = ledgerStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            ledgerCoordinator.initialize()

            val ledgerAdmission = ledgerCoordinator.submit(multiTransaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(ledgerAdmission.await())

            val ledgerEntry =
                ledgerCoordinator.state.value.entries
                    .single()
            assertEquals(OperationStatus.Indeterminate, ledgerEntry.status)
            assertEquals(
                listOf(
                    OperationStepStatus.Indeterminate,
                    OperationStepStatus.Pending,
                    OperationStepStatus.Pending,
                    OperationStepStatus.Pending,
                ),
                ledgerEntry.steps.map { it.status },
            )
            assertEquals("Install timed out before verification.", ledgerEntry.steps[0].outcome)
            assertFalse(ledgerCoordinator.shutdownAndJoin())

            failAfterStepZero = false
            assertTrue(ledgerCoordinator.retryPersistence())
            assertEquals(OperationStatus.Indeterminate, ledgerPersisted.single().status)
            assertTrue(ledgerCoordinator.shutdownAndJoin())

            // 2. Cancellation between steps after an earlier Indeterminate step classifies the entry as Indeterminate.
            lateinit var cancelCoordinator: OperationCoordinator
            val cancelStore = MemoryOperationStore()
            cancelCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                cancelCoordinator.close()
                                CommandOutcome(
                                    success = false,
                                    message = "Install verification timed out.",
                                    status = CommandOutcomeStatus.Indeterminate,
                                )
                            },
                        ),
                    store = cancelStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 300L },
                )
            cancelCoordinator.initialize()

            val cancelAdmission = cancelCoordinator.submit(multiTransaction)
            runCurrent()
            assertIs<OperationAdmission.Accepted>(cancelAdmission.await())
            assertTrue(cancelCoordinator.shutdownAndJoin())

            val cancelEntry = cancelStore.entries.single()
            assertEquals(OperationStatus.Indeterminate, cancelEntry.status)
            assertEquals(
                listOf(
                    OperationStepStatus.Indeterminate,
                    OperationStepStatus.Pending,
                    OperationStepStatus.Pending,
                    OperationStepStatus.Pending,
                ),
                cancelEntry.steps.map { it.status },
            )
            assertEquals("Install verification timed out.", cancelEntry.steps[0].outcome)

            // 3. In-flight interruption is classified Indeterminate and a subsequent no-op reviewRemaining preserves
            //    the original diagnostic outcome without saving.
            val installStarted = CompletableDeferred<Unit>()
            val installGate = CompletableDeferred<Unit>()
            val inflightStore = MemoryOperationStore()
            val inflightCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            installHandler = { _, _ ->
                                installStarted.complete(Unit)
                                installGate.await()
                                CommandOutcome(true, "installed")
                            },
                        ),
                    store = inflightStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 400L },
                )
            inflightCoordinator.initialize()
            val inflightAdmission = inflightCoordinator.submit(SdkmanTransaction.Install("java", "21.0.5-tem"))
            runCurrent()
            installStarted.await()
            assertIs<OperationAdmission.Accepted>(inflightAdmission.await())
            assertTrue(inflightCoordinator.shutdownAndJoin())

            val interruptedInflight = inflightStore.entries.single()
            assertEquals(OperationStatus.Indeterminate, interruptedInflight.status)
            assertEquals(OperationStepStatus.Indeterminate, interruptedInflight.steps.single().status)
            assertEquals(
                "Task execution was interrupted; any in-flight outcome must be verified.",
                interruptedInflight.outcome,
            )

            var reviewSaveCalls = 0
            val reviewStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = listOf(interruptedInflight)

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        reviewSaveCalls += 1
                    }
                }
            val reviewCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    interruptedInflight.steps.single().command to CommandSatisfaction.Indeterminate,
                                ),
                        ),
                    store = reviewStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )
            reviewCoordinator.initialize()

            val reviewed = assertIs<OperationReview.Reviewed>(reviewCoordinator.reviewRemaining(interruptedInflight.id))
            assertEquals(interruptedInflight, reviewed.entry)
            assertNull(reviewed.transaction)
            assertEquals(0, reviewSaveCalls)
            assertTrue(reviewCoordinator.shutdownAndJoin())
        }

    @Test
    fun failedOrCancelledPreAdmissionSavePreservesNextIdIncludingMaxLongBoundary() =
        runTest {
            // 1. Transient disk and clock failures before durable admission do not leak ID 1.
            var failSave = true
            var failClock = false
            var persisted = emptyList<OperationJournalEntry>()
            val store =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = persisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        if (failSave) error("transient disk failure")
                        persisted = entries
                    }
                }
            val coordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = {
                        if (failClock) throw IllegalStateException("clock unavailable")
                        100L
                    },
                )
            coordinator.initialize()

            val failedSaveAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(failedSaveAdmission.await())

            failSave = false
            assertTrue(coordinator.retryPersistenceIfNeeded())

            failClock = true
            val failedClockAdmission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(failedClockAdmission.await())

            failClock = false
            val firstSuccess = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertEquals(OperationAdmission.Accepted(1L), firstSuccess.await())
            assertEquals(listOf(1L), persisted.map { it.id })
            assertTrue(coordinator.shutdownAndJoin())

            // 2. At id == Long.MAX_VALUE, both a failed save and a cancelled save preserve Long.MAX_VALUE for retry.
            val existingTx = SdkmanTransaction.Install("java", "21.0.5-tem")
            val penultimateEntry =
                OperationJournalEntry(
                    id = Long.MAX_VALUE - 1L,
                    transaction = existingTx,
                    startedAtEpochMillis = 50L,
                    completedAtEpochMillis = 60L,
                    status = OperationStatus.Succeeded,
                    outcome = "installed",
                    steps =
                        listOf(
                            OperationStep(0, existingTx.commands.single(), OperationStepStatus.Succeeded, "installed", 60L),
                        ),
                )
            var boundaryAction = "fail"
            var boundaryPersisted = listOf(penultimateEntry)
            val boundaryStore =
                object : OperationStore {
                    override suspend fun load(): List<OperationJournalEntry> = boundaryPersisted

                    override suspend fun save(entries: List<OperationJournalEntry>) {
                        when (boundaryAction) {
                            "fail" -> error("disk temporarily full")
                            "cancel" -> throw CancellationException("pre-admission save cancelled")
                            else -> boundaryPersisted = entries
                        }
                    }
                }
            val boundaryCoordinator =
                OperationCoordinator(
                    repository = StubOperationRepository(),
                    store = boundaryStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 200L },
                )
            boundaryCoordinator.initialize()

            val failedMax = boundaryCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(failedMax.await())

            boundaryAction = "ok"
            assertTrue(boundaryCoordinator.retryPersistenceIfNeeded())

            boundaryAction = "cancel"
            val cancelledMax = boundaryCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertIs<OperationAdmission.Rejected>(cancelledMax.await())
            assertNull(boundaryCoordinator.state.value.ledgerFailure)

            boundaryAction = "ok"
            val admittedMax = boundaryCoordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
            runCurrent()
            assertEquals(OperationAdmission.Accepted(Long.MAX_VALUE), admittedMax.await())
            assertEquals(listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1L), boundaryPersisted.map { it.id })

            val exhaustedAfterMax = boundaryCoordinator.submit(SdkmanTransaction.Install("kotlin", "2.2.0"))
            runCurrent()
            val exhaustedRejection = assertIs<OperationAdmission.Rejected>(exhaustedAfterMax.await())
            assertTrue(exhaustedRejection.reason.contains("exhausted", ignoreCase = true))
            assertTrue(boundaryCoordinator.shutdownAndJoin())
        }

    @Test
    fun clockFailureDuringInitializeAndReviewRemainingPreservesReadableLedgerAndStartTimeFallback() =
        runTest {
            val transaction = SdkmanTransaction.Install("gradle", "8.14")
            val command = transaction.commands.single()
            val runningEntry =
                OperationJournalEntry(
                    id = 1L,
                    transaction = transaction,
                    startedAtEpochMillis = 420L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Running,
                    steps = listOf(OperationStep(0, command, OperationStepStatus.Running)),
                )
            val interruptedEntry =
                OperationJournalEntry(
                    id = 2L,
                    transaction = SdkmanTransaction.Install("kotlin", "2.2.0"),
                    startedAtEpochMillis = 550L,
                    completedAtEpochMillis = null,
                    status = OperationStatus.Interrupted,
                    outcome = "Interrupted.",
                    steps =
                        listOf(
                            OperationStep(
                                index = 0,
                                command = SdkmanTransaction.Install("kotlin", "2.2.0").commands.single(),
                                status = OperationStepStatus.Interrupted,
                                outcome = "Interrupted.",
                                completedAtEpochMillis = null,
                            ),
                        ),
                )
            val store = MemoryOperationStore(listOf(runningEntry, interruptedEntry))
            val coordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfaction =
                                mapOf(
                                    command to CommandSatisfaction.Unsatisfied,
                                    interruptedEntry.steps.single().command to CommandSatisfaction.Satisfied,
                                ),
                        ),
                    store = store,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { throw IllegalStateException("system clock unavailable") },
                )

            val initialized = coordinator.initialize()
            assertTrue(initialized.initialized)
            assertTrue(initialized.ledgerReadable)
            assertNull(initialized.ledgerFailure)
            assertFalse(initialized.hasUnpersistedChanges)
            val reconciledStartup = initialized.entries.first { it.id == 1L }
            assertEquals(OperationStatus.Interrupted, reconciledStartup.status)
            assertEquals(420L, reconciledStartup.completedAtEpochMillis)
            assertEquals(initialized.entries, store.entries)

            val reviewed = assertIs<OperationReview.Reviewed>(coordinator.reviewRemaining(interruptedEntry.id))
            assertEquals(OperationStatus.Succeeded, reviewed.entry.status)
            assertEquals(550L, reviewed.entry.completedAtEpochMillis)
            assertEquals(
                550L,
                reviewed.entry.steps
                    .single()
                    .completedAtEpochMillis,
            )
            assertNull(reviewed.transaction)
            assertTrue(coordinator.state.value.ledgerReadable)
            assertNull(coordinator.state.value.ledgerFailure)
            assertEquals(coordinator.state.value.entries, store.entries)
            assertTrue(coordinator.shutdownAndJoin())
        }

    @Test
    fun blankNonSucceededCommandOutcomesAreNormalizedAcrossAllCommandsWhilePreservingStatus() =
        runTest {
            val cases =
                listOf(
                    SdkmanTransaction.Install("gradle", "8.14"),
                    SdkmanTransaction.Uninstall("gradle", "8.14"),
                    SdkmanTransaction.CleanLocalOnly("java", listOf("21.0.5-tem")),
                    SdkmanTransaction.SetDefault("gradle", "8.14"),
                    SdkmanTransaction.RefreshMetadata,
                )

            for (statusCase in listOf(
                Triple(CommandOutcomeStatus.Failed, false, "Task execution failed."),
                Triple(CommandOutcomeStatus.Indeterminate, false, "Task outcome could not be verified."),
            )) {
                val (outcomeStatus, success, expectedMessage) = statusCase
                val blankOutcome = CommandOutcome(success = success, message = " \t\n ", status = outcomeStatus)
                val executor =
                    object : SdkmanCommandExecutor {
                        override suspend fun refreshCandidateMetadata(): CommandOutcome = blankOutcome

                        override suspend fun selfUpdate(): SdkmanSelfUpdateStatus =
                            SdkmanSelfUpdateStatus.Failed("   ", indeterminate = outcomeStatus == CommandOutcomeStatus.Indeterminate)

                        override suspend fun install(
                            candidate: String,
                            version: String,
                        ): CommandOutcome = blankOutcome

                        override suspend fun uninstall(
                            candidate: String,
                            version: String,
                        ): CommandOutcome = blankOutcome

                        override suspend fun setDefault(
                            candidate: String,
                            version: String,
                        ): CommandOutcome = blankOutcome

                        override suspend fun cleanLocalOnly(
                            candidate: String,
                            versions: List<String>,
                        ): CommandOutcome = blankOutcome
                    }
                val execution = OperationExecution(executor)

                for (transaction in cases) {
                    val result = execution.execute(transaction, transaction.commands.single())
                    assertEquals(outcomeStatus, result.status)
                    assertEquals(false, result.success)
                    assertEquals(expectedMessage, result.message)
                }

                // End-to-end through OperationCoordinator records normalized step and entry outcomes.
                val store = MemoryOperationStore()
                val coordinator =
                    OperationCoordinator(
                        executor = executor,
                        verifier = StubOperationRepository(),
                        store = store,
                        dispatcher = StandardTestDispatcher(testScheduler),
                        clock = { 100L },
                    )
                coordinator.initialize()
                val admission = coordinator.submit(SdkmanTransaction.Install("gradle", "8.14"))
                runCurrent()
                assertIs<OperationAdmission.Accepted>(admission.await())
                val entry = store.entries.single()
                val expectedEntryStatus =
                    if (outcomeStatus == CommandOutcomeStatus.Indeterminate) {
                        OperationStatus.Indeterminate
                    } else {
                        OperationStatus.Failed
                    }
                val expectedStepStatus =
                    if (outcomeStatus == CommandOutcomeStatus.Indeterminate) {
                        OperationStepStatus.Indeterminate
                    } else {
                        OperationStepStatus.Failed
                    }
                assertEquals(expectedEntryStatus, entry.status)
                assertEquals(expectedMessage, entry.outcome)
                assertEquals(expectedStepStatus, entry.steps.single().status)
                assertEquals(expectedMessage, entry.steps.single().outcome)
                assertTrue(coordinator.shutdownAndJoin())
            }

            // Succeeded statuses keep their status and are not rewritten to failure fallback copy.
            for (succeededStatus in listOf(
                CommandOutcomeStatus.Applied,
                CommandOutcomeStatus.AppliedWithWarning,
                CommandOutcomeStatus.AlreadySatisfied,
            )) {
                val blankSuccess = CommandOutcome(success = true, message = "   ", status = succeededStatus)
                val execution =
                    OperationExecution(
                        StubOperationRepository(installHandler = { _, _ -> blankSuccess }),
                    )
                val tx = SdkmanTransaction.Install("gradle", "8.14")
                val result = execution.execute(tx, tx.commands.single())
                assertEquals(succeededStatus, result.status)
                assertEquals(true, result.success)
                assertEquals("   ", result.message)
            }
        }

    @Test
    fun concurrentReviewRemainingSerializesUnderLifecycleLockAndFastRejectsOnShutdownOrPendingSubmit() =
        runTest {
            val tx1 = SdkmanTransaction.Install("gradle", "8.14")
            val tx2 = SdkmanTransaction.Install("kotlin", "2.2.0")
            val entry1 =
                OperationJournalEntry(
                    id = 1L,
                    transaction = tx1,
                    startedAtEpochMillis = 100L,
                    completedAtEpochMillis = 120L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped 1.",
                    steps = listOf(OperationStep(0, tx1.commands.single(), OperationStepStatus.Interrupted, "Stopped 1.", 120L)),
                )
            val entry2 =
                OperationJournalEntry(
                    id = 2L,
                    transaction = tx2,
                    startedAtEpochMillis = 200L,
                    completedAtEpochMillis = 220L,
                    status = OperationStatus.Interrupted,
                    outcome = "Stopped 2.",
                    steps = listOf(OperationStep(0, tx2.commands.single(), OperationStepStatus.Interrupted, "Stopped 2.", 220L)),
                )

            // 1. Two concurrent reviewRemaining calls serialize cleanly under the lifecycle mutex.
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var activeChecks = 0
            var maxConcurrentChecks = 0
            val events = mutableListOf<String>()
            val serialStore = MemoryOperationStore(listOf(entry1, entry2))
            val serialCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = { command ->
                                activeChecks += 1
                                maxConcurrentChecks = maxOf(maxConcurrentChecks, activeChecks)
                                events += "start:${command.candidate}"
                                if (command == tx1.commands.single()) {
                                    firstStarted.complete(Unit)
                                    releaseFirst.await()
                                }
                                events += "end:${command.candidate}"
                                activeChecks -= 1
                                CommandSatisfaction.Satisfied
                            },
                        ),
                    store = serialStore,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 400L },
                )
            serialCoordinator.initialize()

            val firstReview = async { serialCoordinator.reviewRemaining(1L) }
            runCurrent()
            firstStarted.await()

            val secondReview = async { serialCoordinator.reviewRemaining(2L) }
            runCurrent()
            assertFalse(secondReview.isCompleted)
            assertEquals(1, activeChecks)

            releaseFirst.complete(Unit)
            runCurrent()

            val firstResult = assertIs<OperationReview.Reviewed>(firstReview.await())
            val secondResult = assertIs<OperationReview.Reviewed>(secondReview.await())
            assertEquals(OperationStatus.Succeeded, firstResult.entry.status)
            assertEquals(OperationStatus.Succeeded, secondResult.entry.status)
            assertEquals(1, maxConcurrentChecks)
            assertEquals(listOf("start:gradle", "end:gradle", "start:kotlin", "end:kotlin"), events)
            assertTrue(serialCoordinator.shutdownAndJoin())

            // 2. Contended reviewRemaining waiting on lifecycle rejects as Busy once a submit arrives,
            //    and a new reviewRemaining after submit fast-rejects without suspending.
            val busyFirstStarted = CompletableDeferred<Unit>()
            val releaseBusyFirst = CompletableDeferred<Unit>()
            val checkedCandidates = mutableListOf<String>()
            val busyCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = { command ->
                                checkedCandidates += command.candidate.orEmpty()
                                if (command == tx1.commands.single()) {
                                    busyFirstStarted.complete(Unit)
                                    releaseBusyFirst.await()
                                }
                                CommandSatisfaction.Satisfied
                            },
                        ),
                    store = MemoryOperationStore(listOf(entry1, entry2)),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 500L },
                )
            busyCoordinator.initialize()

            val busyReview1 = async { busyCoordinator.reviewRemaining(1L) }
            runCurrent()
            busyFirstStarted.await()

            val contendedReview2 = async { busyCoordinator.reviewRemaining(2L) }
            runCurrent()
            assertFalse(contendedReview2.isCompleted)

            val queuedSubmit = busyCoordinator.submit(SdkmanTransaction.Install("maven", "3.9.9"))
            val fastBusyReview = async { busyCoordinator.reviewRemaining(2L) }
            runCurrent()
            assertTrue(fastBusyReview.isCompleted)
            assertEquals(OperationReview.Busy, fastBusyReview.await())
            assertFalse(queuedSubmit.isCompleted)

            releaseBusyFirst.complete(Unit)
            runCurrent()
            assertIs<OperationReview.Reviewed>(busyReview1.await())
            assertEquals(OperationReview.Busy, contendedReview2.await())
            assertIs<OperationAdmission.Accepted>(queuedSubmit.await())
            assertEquals(listOf("gradle"), checkedCandidates)
            assertTrue(busyCoordinator.shutdownAndJoin())

            // 3. Contended reviewRemaining waiting on lifecycle rejects on shutdown without reading evidence or saving,
            //    and a new reviewRemaining after close() fast-rejects immediately.
            val shutdownFirstStarted = CompletableDeferred<Unit>()
            val releaseShutdownFirst = CompletableDeferred<Unit>()
            var shutdownSaveCalls = 0
            val shutdownChecked = mutableListOf<String>()
            val shutdownCoordinator =
                OperationCoordinator(
                    repository =
                        StubOperationRepository(
                            satisfactionReader = { command ->
                                shutdownChecked += command.candidate.orEmpty()
                                if (command == tx1.commands.single()) {
                                    shutdownFirstStarted.complete(Unit)
                                    releaseShutdownFirst.await()
                                }
                                CommandSatisfaction.Satisfied
                            },
                        ),
                    store =
                        object : OperationStore {
                            override suspend fun load(): List<OperationJournalEntry> = listOf(entry1, entry2)

                            override suspend fun save(entries: List<OperationJournalEntry>) {
                                shutdownSaveCalls += 1
                            }
                        },
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clock = { 600L },
                )
            shutdownCoordinator.initialize()

            val shutdownReview1 = async { shutdownCoordinator.reviewRemaining(1L) }
            runCurrent()
            shutdownFirstStarted.await()

            val contendedShutdownReview2 = async { shutdownCoordinator.reviewRemaining(2L) }
            runCurrent()
            assertFalse(contendedShutdownReview2.isCompleted)

            shutdownCoordinator.close()
            val fastShutdownReview = async { shutdownCoordinator.reviewRemaining(2L) }
            runCurrent()
            assertTrue(fastShutdownReview.isCompleted)
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                fastShutdownReview.await(),
            )

            releaseShutdownFirst.complete(Unit)
            runCurrent()
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                shutdownReview1.await(),
            )
            assertEquals(
                OperationReview.Rejected("Operation coordinator is shutting down."),
                contendedShutdownReview2.await(),
            )
            assertEquals(listOf("gradle"), shutdownChecked)
            assertEquals(0, shutdownSaveCalls)
            assertTrue(shutdownCoordinator.shutdownAndJoin())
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

private class CapturingTestDispatcher(
    private val delegate: CoroutineDispatcher,
    private val onUncaught: (Throwable) -> Unit,
) : CoroutineDispatcher() {
    private val exceptionHandler =
        CoroutineExceptionHandler { _, throwable ->
            onUncaught(throwable)
        }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        delegate.dispatch(context, block)
    }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = delegate.isDispatchNeeded(context)

    @Suppress("UNCHECKED_CAST")
    override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? =
        if (key == CoroutineExceptionHandler) {
            exceptionHandler as E
        } else {
            super.get(key)
        }
}

internal class StubOperationRepository(
    private val selfUpdateResult: SdkmanSelfUpdateStatus = SdkmanSelfUpdateStatus.UpToDate,
    private val satisfaction: Map<PlannedSdkmanCommand, CommandSatisfaction> = emptyMap(),
    private val satisfactionReader: (suspend (PlannedSdkmanCommand) -> CommandSatisfaction)? = null,
    private val installHandler: (suspend (String, String) -> CommandOutcome)? = null,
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
        installHandler?.let { return it(candidate, version) }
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
