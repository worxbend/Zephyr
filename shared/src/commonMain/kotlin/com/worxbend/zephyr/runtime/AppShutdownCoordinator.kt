package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Exit requires acknowledgement; errors leave a visible retry path, not an implicit discard. */
class AppShutdownCoordinator(
    private val settings: AppSettingsStore,
    private val quiesceOperations: suspend () -> Unit = { error("No default quiesce callback configured.") },
) {
    private val mutex = Mutex()
    private val acknowledgement = MutableStateFlow<SettingsCloseResult.Saved?>(null)
    val isClosed: Boolean get() = acknowledgement.value != null

    suspend fun requestClose(
        timeoutMillis: Long = 5_000,
        beforeQuiesce: suspend () -> Unit = {},
    ): SettingsCloseResult =
        requestCloseWithBudget(
            timeoutMillis = timeoutMillis,
            beforeQuiesce = beforeQuiesce,
            quiesce = {
                quiesceOperations()
                true
            },
            settingsTimeoutMillis = { timeoutMillis },
            flushSettingsOnQuiesceFailure = false,
            onQuiesceFailure = { error("Quiesce failed.") },
        )

    internal suspend fun requestCloseWithBudget(
        timeoutMillis: Long,
        beforeQuiesce: suspend () -> Unit = {},
        quiesce: suspend () -> Boolean,
        settingsTimeoutMillis: () -> Long,
        flushSettingsOnQuiesceFailure: Boolean = false,
        onQuiesceFailure: () -> Nothing,
    ): SettingsCloseResult {
        require(timeoutMillis > 0L) { "Shutdown timeout must be positive." }
        return mutex.withLock {
            acknowledgement.value?.let { return@withLock it }
            beforeQuiesce()
            val quiesced = quiesce()
            if (!quiesced && !flushSettingsOnQuiesceFailure) {
                onQuiesceFailure()
            }
            val flushTimeout = settingsTimeoutMillis().coerceAtLeast(1L)
            settings.flushAndClose(flushTimeout).also { result ->
                if (quiesced && result is SettingsCloseResult.Saved) {
                    acknowledgement.value = result
                }
            }
        }
    }
}
