package com.worxbend.zephyr.data

import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.portablePreferences
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JvmPortablePreferencesServiceTest {
    @Test
    fun chooseAndWriteValidatesPayloadBeforeOpeningSaveDialog() =
        runBlocking {
            var saveDialogCalls = 0
            val dialogs =
                object : DocumentDialogs {
                    override fun chooseOpen(
                        title: String,
                        extension: String,
                    ): Path? = null

                    override fun chooseSave(
                        title: String,
                        suggestedName: String,
                        extension: String,
                    ): Path {
                        saveDialogCalls++
                        error("Save dialog must not open for invalid portable preferences.")
                    }

                    override fun confirmOverwrite(path: Path): Boolean = false
                }
            val service = JvmPortablePreferencesService(dialogs)
            val invalidPreferences =
                AppSettings()
                    .portablePreferences()
                    .copy(favoriteCandidates = setOf("   "))

            assertFailsWith<IllegalArgumentException> { service.chooseAndWrite(invalidPreferences) }
            assertEquals(0, saveDialogCalls)
        }
}
