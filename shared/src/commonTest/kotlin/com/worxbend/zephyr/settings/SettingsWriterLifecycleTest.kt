package com.worxbend.zephyr.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsWriterLifecycleTest {
    @Test
    fun shutdownDrainsBlockedSaveAndAllPreviouslyAcceptedEdits() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val saved = mutableListOf<AppSettings>()
            val repository =
                repository(save = {
                    release.await()
                    saved += it
                })
            val store = AppSettingsStore(repository, StandardTestDispatcher(testScheduler))
            runCurrent()
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertEquals(SettingsSaveStatus.Saving(1, 0), store.saveStatus.value)
            store.update { it.copy(uiDensity = UiDensity.Comfortable) }
            val closing = async { store.flushAndClose() }
            runCurrent()
            assertFalse(closing.isCompleted)
            store.update { it.copy(themePreference = ThemePreference.Light) }
            release.complete(Unit)
            runCurrent()
            assertEquals(SettingsCloseResult.Saved(2), closing.await())
            assertEquals(2, saved.size)
            assertEquals(ThemePreference.Dark, saved.last().themePreference)
            assertEquals(UiDensity.Comfortable, saved.last().uiDensity)
            assertEquals(SettingsSaveStatus.Saved(2), store.saveStatus.value)
            assertEquals(SettingsCloseResult.Saved(2), store.flushAndClose())
        }

    @Test
    fun failedDrainRetainsDirtyRevisionAndCanBeRetriedWithoutChangingValues() =
        runTest {
            var fail = true
            var attempts = 0
            var durable = AppSettings()
            val store =
                AppSettingsStore(
                    repository(save = {
                        attempts++
                        if (fail) error("injected")
                        durable = it
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            val failed = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save)
            assertEquals(failed, store.saveStatus.value)
            assertEquals(SettingsCloseResult.Failed(failed), store.flushAndClose())
            assertEquals(1, attempts)
            fail = false
            store.retry()
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(store.state.value, durable)
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
        }

    @Test
    fun timeoutReturnsWithoutClaimingDurabilityOrCancellingAnInFlightWrite() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var persisted = false
            val store =
                AppSettingsStore(
                    repository(save = {
                        release.await()
                        persisted = true
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertIs<SettingsCloseResult.TimedOut>(store.flushAndClose(timeoutMillis = 50))
            assertFalse(persisted)
            assertIs<SettingsCloseResult.TimedOut>(store.flushAndClose(timeoutMillis = 50))
            release.complete(Unit)
            runCurrent()
            assertTrue(persisted)
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
        }

    @Test
    fun loadFailureCannotReplaceUnreadableSettingsAndRetryReloads() =
        runTest {
            var unreadable = true
            var saves = 0
            val initial = AppSettings(themePreference = ThemePreference.Dark)
            val store =
                AppSettingsStore(
                    repository(load = {
                        if (unreadable) error("corrupt") else initial
                    }, save = { saves++ }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            store.update { it.copy(themePreference = ThemePreference.Light) }
            runCurrent()
            val failed = SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Load)
            assertEquals(SettingsCloseResult.Failed(failed), store.flushAndClose())
            assertEquals(0, saves)
            unreadable = false
            store.retry()
            runCurrent()
            assertEquals(initial, store.state.value)
            assertEquals(SettingsCloseResult.Saved(0), store.flushAndClose())
        }

    @Test
    fun closeCompatibilityApiDrainsRatherThanCancelsQueuedStartupUpdates() =
        runTest {
            val loaded = CompletableDeferred<AppSettings>()
            val saved = mutableListOf<AppSettings>()
            val store =
                AppSettingsStore(
                    repository(load = { loaded.await() }, save = { saved += it }),
                    StandardTestDispatcher(testScheduler),
                )
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            store.update { it.copy(uiDensity = UiDensity.Comfortable) }
            store.close()
            runCurrent()
            loaded.complete(AppSettings(textScale = TextScale.Percent150))
            runCurrent()
            assertEquals(2, saved.size)
            assertEquals(TextScale.Percent150, saved.last().textScale)
            assertEquals(SettingsCloseResult.Saved(2), store.flushAndClose())
        }

    @Test
    fun cancellingFlushCallerDoesNotCancelWriterOrLoseItsAcknowledgement() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val store = AppSettingsStore(repository(save = { release.await() }), StandardTestDispatcher(testScheduler))
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            val close = async { store.flushAndClose() }
            runCurrent()
            close.cancel()
            release.complete(Unit)
            runCurrent()
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
        }

    @Test
    fun invalidEditCanBeAcknowledgedAfterExplicitRetryWithoutWritingUnchangedSettings() =
        runTest {
            var saves = 0
            val store = AppSettingsStore(repository(save = { saves++ }), StandardTestDispatcher(testScheduler))
            runCurrent()
            store.update { error("invalid edit") }
            runCurrent()
            assertIs<SettingsSaveStatus.Failed>(store.saveStatus.value)
            store.retry()
            runCurrent()
            assertEquals(SettingsSaveStatus.Saved(0), store.saveStatus.value)
            assertEquals(0, saves)
            assertEquals(SettingsCloseResult.Saved(0), store.flushAndClose())
        }

    @Test
    fun retryFlushAndCloseDuringSlowSaveWaitsWithinNewTimeoutAndSucceeds() =
        runTest {
            val saveGate = CompletableDeferred<Unit>()
            var persisted = AppSettings()
            val store =
                AppSettingsStore(
                    repository(save = { settings ->
                        saveGate.await()
                        persisted = settings
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertEquals(SettingsSaveStatus.Saving(1, 0), store.saveStatus.value)

            val firstClose = async { store.flushAndClose(timeoutMillis = 50) }
            runCurrent()
            advanceTimeBy(50)
            runCurrent()
            assertIs<SettingsCloseResult.TimedOut>(firstClose.await())

            // Retrying while the slow save is still running must wait up to the new budget rather than returning TimedOut in 0ms.
            val retryClose = async { store.flushAndClose(timeoutMillis = 500) }
            runCurrent()
            assertFalse(retryClose.isCompleted)

            advanceTimeBy(100)
            saveGate.complete(Unit)
            runCurrent()

            assertEquals(SettingsCloseResult.Saved(1), retryClose.await())
            assertEquals(ThemePreference.Dark, persisted.themePreference)
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
        }

    @Test
    fun retryDuringRecoverableTimedOutCloseIsNotLostWhenInFlightSaveFails() =
        runTest {
            val firstSaveGate = CompletableDeferred<Unit>()
            var attempts = 0
            var durable = AppSettings()
            val store =
                AppSettingsStore(
                    repository(save = { settings ->
                        attempts++
                        if (attempts == 1) {
                            firstSaveGate.await()
                            error("transient storage failure")
                        }
                        durable = settings
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()

            val firstClose = async { store.flushAndClose(timeoutMillis = 50) }
            runCurrent()
            advanceTimeBy(50)
            runCurrent()
            assertIs<SettingsCloseResult.TimedOut>(firstClose.await())

            // Mirror AppRuntime.requestClose(retry = true) while the first slow save is still running.
            store.retry()
            val retryClose = async { store.flushAndClose(timeoutMillis = 500) }
            runCurrent()
            assertFalse(retryClose.isCompleted)

            firstSaveGate.complete(Unit)
            runCurrent()

            assertEquals(SettingsCloseResult.Saved(1), retryClose.await())
            assertEquals(2, attempts)
            assertEquals(ThemePreference.Dark, durable.themePreference)
        }

    @Test
    fun retryDuringRecoverableTimedOutCloseRunsAfterInFlightSaveFailsWithoutNewClose() =
        runTest {
            val firstSaveGate = CompletableDeferred<Unit>()
            var attempts = 0
            var durable = AppSettings()
            val store =
                AppSettingsStore(
                    repository(save = { settings ->
                        attempts++
                        if (attempts == 1) {
                            firstSaveGate.await()
                            error("transient storage failure")
                        }
                        durable = settings
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()

            val firstClose = async { store.flushAndClose(timeoutMillis = 50) }
            runCurrent()
            advanceTimeBy(50)
            runCurrent()
            assertIs<SettingsCloseResult.TimedOut>(firstClose.await())

            store.retry()
            firstSaveGate.complete(Unit)
            runCurrent()

            assertEquals(2, attempts)
            assertEquals(SettingsSaveStatus.Saved(1), store.saveStatus.value)
            assertEquals(ThemePreference.Dark, durable.themePreference)

            // Store reopened because no closer was active; subsequent updates and close still work.
            store.update { it.copy(uiDensity = UiDensity.Comfortable) }
            runCurrent()
            assertEquals(SettingsCloseResult.Saved(2), store.flushAndClose())
            assertEquals(UiDensity.Comfortable, durable.uiDensity)
        }

    @Test
    fun staggeredConcurrentFlushAndCloseCallersRespectIndependentTimeouts() =
        runTest {
            val saveGate = CompletableDeferred<Unit>()
            var persisted = false
            val store =
                AppSettingsStore(
                    repository(save = {
                        saveGate.await()
                        persisted = true
                    }),
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()

            val shortWaiter = async { store.flushAndClose(timeoutMillis = 50) }
            val longWaiter = async { store.flushAndClose(timeoutMillis = 500) }
            runCurrent()
            assertFalse(shortWaiter.isCompleted)
            assertFalse(longWaiter.isCompleted)

            advanceTimeBy(50)
            runCurrent()
            assertTrue(shortWaiter.isCompleted)
            assertIs<SettingsCloseResult.TimedOut>(shortWaiter.await())
            assertFalse(longWaiter.isCompleted)
            assertFalse(persisted)

            advanceTimeBy(100)
            saveGate.complete(Unit)
            runCurrent()

            assertTrue(persisted)
            assertEquals(SettingsCloseResult.Saved(1), longWaiter.await())
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
        }

    @Test
    fun closeAfterLoadFailureTerminatesScopeRejectsUpdatesAndReturnsFailed() =
        runTest {
            var unreadable = true
            var loadAttempts = 0
            var saves = 0
            val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
            val store =
                AppSettingsStore(
                    repository(
                        load = {
                            loadAttempts++
                            if (unreadable) error("corrupt") else AppSettings(themePreference = ThemePreference.Dark)
                        },
                        save = { saves++ },
                    ),
                    dispatcher,
                )
            runCurrent()

            val expectedFailed = SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Load)
            assertEquals(expectedFailed, store.saveStatus.value)
            assertScopeActive(dispatcher)

            store.close()
            runCurrent()

            assertScopeTerminated(dispatcher)

            unreadable = false
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            store.retry()
            runCurrent()

            assertEquals(AppSettings(), store.state.value)
            assertEquals(1, loadAttempts)
            assertEquals(0, saves)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())

            store.close()
            runCurrent()
            assertScopeTerminated(dispatcher)
        }

    @Test
    fun closeAfterSaveFailureTerminatesScopeRejectsUpdatesAndReturnsFailed() =
        runTest {
            var failSave = true
            var saveAttempts = 0
            val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
            val store =
                AppSettingsStore(
                    repository(save = {
                        saveAttempts++
                        if (failSave) error("disk full")
                    }),
                    dispatcher,
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()

            val expectedFailed = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save)
            assertEquals(expectedFailed, store.saveStatus.value)
            assertScopeActive(dispatcher)

            store.close()
            runCurrent()

            assertScopeTerminated(dispatcher)

            failSave = false
            store.update { it.copy(uiDensity = UiDensity.Comfortable) }
            store.retry()
            runCurrent()

            assertEquals(ThemePreference.Dark, store.state.value.themePreference)
            assertEquals(UiDensity.Compact, store.state.value.uiDensity)
            assertEquals(1, saveAttempts)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
        }

    @Test
    fun closeAfterTransformFailureTerminatesScopeRejectsUpdatesAndReturnsFailed() =
        runTest {
            var saves = 0
            val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
            val store =
                AppSettingsStore(
                    repository(save = { saves++ }),
                    dispatcher,
                )
            runCurrent()

            store.update { error("invalid transform") }
            runCurrent()

            val expectedFailed = SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Transform)
            assertEquals(expectedFailed, store.saveStatus.value)
            assertScopeActive(dispatcher)

            store.close()
            runCurrent()

            assertScopeTerminated(dispatcher)

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            store.retry()
            runCurrent()

            assertEquals(AppSettings(), store.state.value)
            assertEquals(0, saves)
            assertEquals(expectedFailed, store.saveStatus.value)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
        }

    @Test
    fun concurrentFlushAndCloseReceivesFailedAndTerminatesScopeWhenCloseIsCalledDuringFailingSave() =
        runTest {
            val saveGate = CompletableDeferred<Unit>()
            var failSave = true
            var saveAttempts = 0
            val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
            val store =
                AppSettingsStore(
                    repository(save = {
                        saveAttempts++
                        saveGate.await()
                        if (failSave) error("injected save failure")
                    }),
                    dispatcher,
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertEquals(SettingsSaveStatus.Saving(1, 0), store.saveStatus.value)

            val firstWaiter = async { store.flushAndClose() }
            runCurrent()
            assertFalse(firstWaiter.isCompleted)

            store.close()
            val secondWaiter = async { store.flushAndClose() }
            runCurrent()
            assertFalse(firstWaiter.isCompleted)
            assertFalse(secondWaiter.isCompleted)

            saveGate.complete(Unit)
            runCurrent()

            val expectedFailed = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), firstWaiter.await())
            assertEquals(SettingsCloseResult.Failed(expectedFailed), secondWaiter.await())
            assertScopeTerminated(dispatcher)

            failSave = false
            store.update { it.copy(uiDensity = UiDensity.Comfortable) }
            store.retry()
            runCurrent()

            assertEquals(1, saveAttempts)
            assertEquals(UiDensity.Compact, store.state.value.uiDensity)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
        }

    @Test
    fun flushAndCloseAfterFailureWithoutCloseKeepsScopeAliveForRetry() =
        runTest {
            var failSave = true
            var durable = AppSettings()
            val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
            val store =
                AppSettingsStore(
                    repository(save = { settings ->
                        if (failSave) error("transient failure")
                        durable = settings
                    }),
                    dispatcher,
                )
            runCurrent()

            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            val expectedFailed = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save)
            assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
            assertScopeActive(dispatcher)

            failSave = false
            store.retry()
            runCurrent()
            assertEquals(SettingsCloseResult.Saved(1), store.flushAndClose())
            assertEquals(ThemePreference.Dark, durable.themePreference)
            assertScopeTerminated(dispatcher)
        }

    @Test
    fun fatalErrorDuringInFlightSaveCompletesFlushAndCloseWithFailedAndTerminatesScope() {
        val fatalError = AssertionError("simulated fatal save error")
        val thrown =
            assertFailsWith<AssertionError> {
                runTest {
                    val saveGate = CompletableDeferred<Unit>()
                    val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
                    val store =
                        AppSettingsStore(
                            repository(save = {
                                saveGate.await()
                                throw fatalError
                            }),
                            dispatcher,
                        )
                    runCurrent()

                    store.update { it.copy(themePreference = ThemePreference.Dark) }
                    runCurrent()
                    assertEquals(SettingsSaveStatus.Saving(1, 0), store.saveStatus.value)

                    val closing = async { store.flushAndClose(timeoutMillis = 500) }
                    runCurrent()
                    assertFalse(closing.isCompleted)

                    saveGate.complete(Unit)
                    runCurrent()

                    val expectedFailed = SettingsSaveStatus.Failed(1, 0, SettingsFailureReason.Save)
                    assertEquals(expectedFailed, store.saveStatus.value)
                    assertEquals(SettingsCloseResult.Failed(expectedFailed), closing.await())
                    assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
                    assertScopeTerminated(dispatcher)

                    // Post-fatal operations must be rejected cleanly without hanging or mutating state.
                    store.update { it.copy(uiDensity = UiDensity.Comfortable) }
                    store.retry()
                    runCurrent()
                    assertEquals(UiDensity.Compact, store.state.value.uiDensity)
                    assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose())
                }
            }
        assertSame(fatalError, thrown)
    }

    @Test
    fun fatalErrorDuringLoadTransitionsToClosedFailedAndDoesNotHangFutureFlushAndClose() {
        val fatalError = AssertionError("simulated fatal load error")
        val thrown =
            assertFailsWith<AssertionError> {
                runTest {
                    val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
                    val store =
                        AppSettingsStore(
                            repository(
                                load = { throw fatalError },
                                save = {},
                            ),
                            dispatcher,
                        )

                    runCurrent()

                    val expectedFailed = SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Load)
                    assertEquals(expectedFailed, store.saveStatus.value)
                    assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose(timeoutMillis = 500))
                    assertScopeTerminated(dispatcher)
                }
            }
        assertSame(fatalError, thrown)
    }

    @Test
    fun fatalErrorDuringTransformTransitionsToClosedFailedAndTerminatesScope() {
        val fatalError = AssertionError("simulated fatal transform error")
        val thrown =
            assertFailsWith<AssertionError> {
                runTest {
                    val dispatcher = JobTrackingDispatcher(StandardTestDispatcher(testScheduler))
                    val store = AppSettingsStore(repository(save = {}), dispatcher)
                    runCurrent()

                    store.update { throw fatalError }
                    runCurrent()

                    val expectedFailed = SettingsSaveStatus.Failed(0, 0, SettingsFailureReason.Transform)
                    assertEquals(expectedFailed, store.saveStatus.value)
                    assertEquals(SettingsCloseResult.Failed(expectedFailed), store.flushAndClose(timeoutMillis = 500))
                    assertScopeTerminated(dispatcher)
                }
            }
        assertSame(fatalError, thrown)
    }

    private fun assertScopeActive(dispatcher: JobTrackingDispatcher) {
        assertTrue(dispatcher.parentJobs.isNotEmpty(), "Expected store actor scope job to be captured.")
        assertTrue(dispatcher.parentJobs.any { it.isActive }, "Expected store actor scope to remain active.")
    }

    private fun assertScopeTerminated(dispatcher: JobTrackingDispatcher) {
        assertTrue(dispatcher.dispatchedJobs.isNotEmpty(), "Expected store actor jobs to be captured.")
        assertTrue(dispatcher.parentJobs.isNotEmpty(), "Expected store actor scope job to be captured.")
        assertTrue(
            dispatcher.dispatchedJobs.all { !it.isActive && it.isCompleted },
            "Expected all store actor coroutines to complete cleanly.",
        )
        assertTrue(
            dispatcher.parentJobs.all { !it.isActive && it.isCancelled && it.isCompleted },
            "Expected store actor scope to be cancelled cleanly.",
        )
    }

    private class JobTrackingDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        val dispatchedJobs = mutableListOf<Job>()
        val parentJobs = mutableListOf<Job>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            context[Job]?.let { job ->
                if (dispatchedJobs.none { it === job }) dispatchedJobs += job
                job.parent?.let { parent ->
                    if (parentJobs.none { it === parent }) parentJobs += parent
                }
            }
            delegate.dispatch(context, block)
        }
    }

    private fun repository(
        load: suspend () -> AppSettings = { AppSettings() },
        save: suspend (AppSettings) -> Unit,
    ) = object : AppSettingsRepository {
        override suspend fun load() = load.invoke()

        override suspend fun save(settings: AppSettings) = save.invoke(settings)
    }
}
