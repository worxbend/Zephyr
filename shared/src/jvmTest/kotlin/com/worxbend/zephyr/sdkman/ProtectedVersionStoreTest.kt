package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.InMemoryPreferences
import com.worxbend.zephyr.domain.ProtectedVersion
import java.util.prefs.BackingStoreException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ProtectedVersionStoreTest {
    @Test
    fun persistsAndReloadsAcrossStoreInstances() {
        val preferences = InMemoryPreferences()
        val writer = PreferencesProtectedVersionStore(preferences)
        val expected =
            setOf(
                ProtectedVersion("java", "21.0.5-tem"),
                ProtectedVersion("kotlin", "2.5.0"),
                ProtectedVersion("gradle", "9.0"),
            )

        writer.save(expected)

        val reader = PreferencesProtectedVersionStore(preferences)
        assertEquals(expected, reader.load())

        writer.save(emptySet())
        assertEquals(emptySet(), reader.load())
    }

    @Test
    fun loadFiltersBlankAndCorruptLinesWhilePreservingValidEntries() {
        val preferences = InMemoryPreferences()
        preferences.put(
            "protected-versions",
            listOf(
                "",
                "   ",
                "java\t21.0.5-tem",
                "missing-tab-delimiter",
                "java\t21.0.5-tem\textra-column",
                "../java\t21.0.5-tem",
                "BAD_CANDIDATE\t1.0.0",
                "java\tcurrent",
                "java\t../escape",
                "kotlin\t2.5.0",
            ).joinToString("\n"),
        )

        val store = PreferencesProtectedVersionStore(preferences)
        assertEquals(
            setOf(
                ProtectedVersion("java", "21.0.5-tem"),
                ProtectedVersion("kotlin", "2.5.0"),
            ),
            store.load(),
        )
    }

    @Test
    fun saveRejectsValuesExceedingMaxPreferencesValueLengthWithoutMutatingPriorState() {
        val preferences = InMemoryPreferences()
        val store = PreferencesProtectedVersionStore(preferences)
        val initial = setOf(ProtectedVersion("java", "21.0.5-tem"))
        store.save(initial)

        val oversized =
            (1..300)
                .map { index ->
                    ProtectedVersion("java", "21.0.$index-temurin-extended-version-identifier")
                }.toSet()

        assertFailsWith<IllegalArgumentException> {
            store.save(oversized)
        }
        assertEquals(initial, store.load())
    }

    @Test
    fun saveRollsBackToPriorValueWhenFlushFails() {
        val preferences = InMemoryPreferences()
        val store = PreferencesProtectedVersionStore(preferences)
        val initial = setOf(ProtectedVersion("java", "21.0.5-tem"))
        store.save(initial)

        preferences.flushCalls = 0
        preferences.failOnFlush = 1

        assertFailsWith<BackingStoreException> {
            store.save(setOf(ProtectedVersion("kotlin", "2.5.0")))
        }
        assertEquals(initial, store.load())
        assertEquals(2, preferences.flushCalls)
    }

    @Test
    fun saveRemovesKeyOnRollbackWhenNoPriorValueExisted() {
        val preferences = InMemoryPreferences()
        val store = PreferencesProtectedVersionStore(preferences)
        preferences.failOnFlush = 1

        assertFailsWith<BackingStoreException> {
            store.save(setOf(ProtectedVersion("kotlin", "2.5.0")))
        }
        assertFalse("protected-versions" in preferences.values)
        assertEquals(emptySet(), store.load())
        assertEquals(2, preferences.flushCalls)
    }

    @Test
    fun savePreservesSuppressedRollbackExceptionWhenRollbackFlushAlsoFails() {
        val preferences = InMemoryPreferences()
        val store = PreferencesProtectedVersionStore(preferences)
        val initial = setOf(ProtectedVersion("java", "21.0.5-tem"))
        store.save(initial)

        preferences.failFlush = true

        val primaryFailure =
            assertFailsWith<BackingStoreException> {
                store.save(setOf(ProtectedVersion("kotlin", "2.5.0")))
            }
        assertEquals(1, primaryFailure.suppressed.size)
        assertIs<BackingStoreException>(primaryFailure.suppressed.single())
        assertEquals(initial, store.load())
    }

    @Test
    fun inMemoryStoreDefensivelyCopiesSets() {
        val mutableInput = mutableSetOf(ProtectedVersion("java", "21.0.5-tem"))
        val store = InMemoryProtectedVersionStore(mutableInput)
        mutableInput += ProtectedVersion("kotlin", "2.5.0")

        assertEquals(setOf(ProtectedVersion("java", "21.0.5-tem")), store.load())

        val next = mutableSetOf(ProtectedVersion("gradle", "9.0"))
        store.save(next)
        next.clear()

        assertEquals(setOf(ProtectedVersion("gradle", "9.0")), store.load())
    }
}
