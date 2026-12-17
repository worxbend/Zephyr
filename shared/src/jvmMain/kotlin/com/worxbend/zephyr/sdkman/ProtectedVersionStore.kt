package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.ProtectedVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.storage.restoreKeyAfterFailure
import java.util.concurrent.atomic.AtomicReference
import java.util.prefs.Preferences

interface ProtectedVersionStore {
    fun load(): Set<ProtectedVersion>

    fun save(versions: Set<ProtectedVersion>)
}

internal class InMemoryProtectedVersionStore(
    initial: Set<ProtectedVersion> = emptySet(),
) : ProtectedVersionStore {
    private val versions = AtomicReference(initial.toSet())

    override fun load(): Set<ProtectedVersion> = versions.get()

    override fun save(versions: Set<ProtectedVersion>) {
        this.versions.set(versions.toSet())
    }
}

internal class PreferencesProtectedVersionStore(
    private val preferences: Preferences = Preferences.userNodeForPackage(PreferencesProtectedVersionStore::class.java),
) : ProtectedVersionStore {
    override fun load(): Set<ProtectedVersion> {
        var ignoredCount = 0
        val loaded =
            preferences
                .get(PROTECTED_VERSIONS_KEY, "")
                .lineSequence()
                .filter(String::isNotBlank)
                .mapNotNull { line ->
                    val fields = line.split('\t')
                    if (fields.size != 2) {
                        ignoredCount += 1
                        return@mapNotNull null
                    }
                    try {
                        ProtectedVersion(fields[0], fields[1])
                    } catch (_: IllegalArgumentException) {
                        ignoredCount += 1
                        null
                    }
                }.toSet()
        if (ignoredCount > 0) {
            val noun = if (ignoredCount == 1) "entry" else "entries"
            ZephyrLogger.warn("Ignored $ignoredCount corrupt protected version $noun in preferences.")
        }
        return loaded
    }

    override fun save(versions: Set<ProtectedVersion>) {
        val serialized =
            versions
                .sortedWith(compareBy(ProtectedVersion::candidate, ProtectedVersion::version))
                .joinToString("\n") { "${it.candidate}\t${it.version}" }
        require(serialized.length <= MAX_PREFERENCES_VALUE_LENGTH) {
            "Too many protected versions to persist."
        }
        val previous = preferences.get(PROTECTED_VERSIONS_KEY, null)
        preferences.put(PROTECTED_VERSIONS_KEY, serialized)
        try {
            preferences.flush()
        } catch (primaryFailure: Throwable) {
            preferences.restoreKeyAfterFailure(PROTECTED_VERSIONS_KEY, previous, primaryFailure)
            throw primaryFailure
        }
    }

    private companion object {
        const val PROTECTED_VERSIONS_KEY = "protected-versions"
        const val MAX_PREFERENCES_VALUE_LENGTH = 8_000
    }
}
