package com.worxbend.zephyr.settings

import com.worxbend.zephyr.InMemoryPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SettingsPersistenceReliabilityTest {
    @Test
    fun oversizedSnapshotNeverChangesPreviouslySavedSettings() =
        runBlocking {
            val preferences = InMemoryPreferences()
            val repository = JvmAppSettingsRepository(preferences)
            val previous = AppSettings(themePreference = ThemePreference.Dark)
            repository.save(previous)
            val oversized =
                previous.copy(
                    themePreference = ThemePreference.Light,
                    favoriteCandidates = setOf("x".repeat(Preferences.MAX_VALUE_LENGTH + 1)),
                )
            assertFailsWith<IllegalArgumentException> { repository.save(oversized) }
            assertEquals(previous, repository.load())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unchangedUpdateRetriesFailedSave() =
        runTest {
            var attempts = 0
            var durable = AppSettings()
            val repository =
                object : AppSettingsRepository {
                    override suspend fun load() = durable

                    override suspend fun save(settings: AppSettings) {
                        attempts++
                        if (attempts == 1) error("injected failure")
                        durable = settings
                    }
                }
            val store = AppSettingsStore(repository, StandardTestDispatcher(testScheduler))
            try {
                runCurrent()
                store.update { it.copy(themePreference = ThemePreference.Dark) }
                runCurrent()
                assertEquals(1, attempts)
                store.update { it.copy(themePreference = ThemePreference.Dark) }
                runCurrent()
                assertEquals(2, attempts)
                assertEquals(store.state.value, durable)
            } finally {
                store.close()
                runCurrent()
            }
        }
}
