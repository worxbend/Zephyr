package com.worxbend.zephyr.settings

import com.worxbend.zephyr.InMemoryPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SettingsSnapshotPersistenceTest {
    @Test
    fun commitRollsBackActiveKeyWhenActivePointerFlushThrowsNonExceptionThrowable() {
        val preferences =
            flushControlledPreferences { flushNumber ->
                if (flushNumber == 4) {
                    throw AssertionError("fatal active key flush")
                }
            }
        val persistence = PreferencesSettingsPersistence(preferences)
        persistence.commit("first-snapshot")
        assertEquals("a", preferences.get(PreferencesSettingsPersistence.ACTIVE_KEY, null))

        // First commit consumed 2 flushes (generation + ACTIVE_KEY); second commit's 4th flush is ACTIVE_KEY.
        val failure = assertFailsWith<AssertionError> { persistence.commit("second-snapshot") }
        assertEquals("fatal active key flush", failure.message)
        assertEquals("a", preferences.get(PreferencesSettingsPersistence.ACTIVE_KEY, null))
        assertEquals("first-snapshot", persistence.readSnapshot())
    }

    @Test
    fun commitAttachesDistinctRollbackThrowableAsSuppressedAndGuardsSelfSuppression() {
        val distinctPrefs =
            flushControlledPreferences { flushNumber ->
                when (flushNumber) {
                    4 -> throw AssertionError("primary commit error")
                    5 -> throw AssertionError("rollback flush error")
                }
            }
        val distinctPersistence = PreferencesSettingsPersistence(distinctPrefs)
        distinctPersistence.commit("initial")
        val distinctFailure = assertFailsWith<AssertionError> { distinctPersistence.commit("updated") }
        assertEquals("primary commit error", distinctFailure.message)
        assertEquals(listOf("rollback flush error"), distinctFailure.suppressed.map { it.message })

        val sharedError = AssertionError("shared fatal error")
        val sharedPrefs =
            flushControlledPreferences { flushNumber ->
                if (flushNumber >= 4) {
                    throw sharedError
                }
            }
        val sharedPersistence = PreferencesSettingsPersistence(sharedPrefs)
        sharedPersistence.commit("initial")
        val caughtShared = assertFailsWith<AssertionError> { sharedPersistence.commit("updated") }
        assertSame(sharedError, caughtShared)
        assertTrue(caughtShared.suppressed.isEmpty())
    }

    private fun flushControlledPreferences(onFlush: (Int) -> Unit): InMemoryPreferences {
        var lastSeenFlush = 0
        lateinit var preferences: InMemoryPreferences
        preferences =
            InMemoryPreferences(
                failure = {
                    if (preferences.flushCalls != lastSeenFlush) {
                        lastSeenFlush = preferences.flushCalls
                        onFlush(lastSeenFlush)
                    }
                },
            )
        return preferences
    }
}
