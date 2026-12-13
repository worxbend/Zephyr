package com.worxbend.zephyr

import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException

internal class InMemoryPreferences(
    parent: AbstractPreferences? = null,
    name: String = "",
    private val failure: (() -> Unit)? = null,
) : AbstractPreferences(parent, name) {
    val values = linkedMapOf<String, String>()
    private val children = linkedMapOf<String, InMemoryPreferences>()
    var failFlush: Boolean = false
    var failOnFlush: Int = 0
    var flushCalls: Int = 0
    var ignoreNextPut: Boolean = false

    override fun putSpi(
        key: String,
        value: String,
    ) {
        failure?.invoke()
        if (ignoreNextPut) {
            ignoreNextPut = false
        } else {
            values[key] = value
        }
    }

    override fun getSpi(key: String): String? = values[key]

    override fun removeSpi(key: String) {
        values.remove(key)
    }

    override fun removeNodeSpi() {
        values.clear()
        children.clear()
    }

    override fun keysSpi(): Array<String> = values.keys.toTypedArray()

    override fun childrenNamesSpi(): Array<String> = children.keys.toTypedArray()

    override fun childSpi(name: String): AbstractPreferences = children.getOrPut(name) { InMemoryPreferences(this, name, failure) }

    override fun syncSpi() = Unit

    override fun flushSpi() {
        flushCalls++
        failure?.invoke()
        if (failFlush || (failOnFlush > 0 && flushCalls == failOnFlush)) {
            throw BackingStoreException("synthetic failure")
        }
    }
}
