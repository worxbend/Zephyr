package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.ThemePreference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class AppShutdownCoordinatorTest {
    @Test
    fun failedSettingsSaveNeverAcknowledgesExitAndCanBeRetried() =
        runTest {
            var fail = true
            val store =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) {
                            if (fail) error("injected save failure")
                        }
                    },
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            var quiesced = 0
            val shutdown = AppShutdownCoordinator(store, { quiesced++ })
            assertIs<SettingsCloseResult.Failed>(shutdown.requestClose())
            assertFalse(shutdown.isClosed)
            fail = false
            store.retry()
            runCurrent()
            assertIs<SettingsCloseResult.Saved>(shutdown.requestClose())
            assertEquals(2, quiesced)
            assertEquals(true, shutdown.isClosed)
        }

    @Test
    fun operationShutdownFailureDoesNotCloseTheSettingsWriter() =
        runTest {
            val store =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            val shutdown = AppShutdownCoordinator(store, { error("operation shutdown failed") })
            kotlin.test.assertFailsWith<IllegalStateException> { shutdown.requestClose() }
            store.update { it.copy(themePreference = ThemePreference.Dark) }
            runCurrent()
            assertEquals(ThemePreference.Dark, store.state.value.themePreference)
            assertFalse(shutdown.isClosed)
            store.close()
            runCurrent()
        }

    @Test
    fun beforeQuiesceRunsSerializedBeforeQuiesceAndSkipsOnceClosed() =
        runTest {
            val store =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) = Unit
                    },
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            val order = mutableListOf<String>()
            val shutdown =
                AppShutdownCoordinator(store) {
                    order += "quiesce"
                }

            assertIs<SettingsCloseResult.Saved>(shutdown.requestClose(beforeQuiesce = { order += "before" }))
            assertIs<SettingsCloseResult.Saved>(shutdown.requestClose(beforeQuiesce = { order += "before-again" }))
            assertEquals(listOf("before", "quiesce"), order)
            assertEquals(true, shutdown.isClosed)
        }

    @Test
    fun nonPositiveTimeoutFailsBeforeRunningBeforeQuiesceOrQuiesce() =
        runTest {
            var saveCalls = 0
            val store =
                AppSettingsStore(
                    object : AppSettingsRepository {
                        override suspend fun load() = AppSettings()

                        override suspend fun save(settings: AppSettings) {
                            saveCalls++
                        }
                    },
                    StandardTestDispatcher(testScheduler),
                )
            runCurrent()
            var beforeQuiesceCalls = 0
            var quiesceCalls = 0
            val shutdown =
                AppShutdownCoordinator(store) {
                    quiesceCalls++
                }

            assertFailsWith<IllegalArgumentException> {
                shutdown.requestClose(
                    timeoutMillis = 0L,
                    beforeQuiesce = { beforeQuiesceCalls++ },
                )
            }
            assertFailsWith<IllegalArgumentException> {
                shutdown.requestClose(
                    timeoutMillis = -25L,
                    beforeQuiesce = { beforeQuiesceCalls++ },
                )
            }
            assertEquals(0, beforeQuiesceCalls)
            assertEquals(0, quiesceCalls)
            assertEquals(0, saveCalls)
            assertFalse(shutdown.isClosed)

            assertIs<SettingsCloseResult.Saved>(shutdown.requestClose(beforeQuiesce = { beforeQuiesceCalls++ }))
            assertEquals(1, beforeQuiesceCalls)
            assertEquals(1, quiesceCalls)
            assertEquals(true, shutdown.isClosed)

            assertFailsWith<IllegalArgumentException> {
                shutdown.requestClose(timeoutMillis = 0L, beforeQuiesce = { beforeQuiesceCalls++ })
            }
            assertEquals(1, beforeQuiesceCalls)
            assertEquals(1, quiesceCalls)
        }
}
