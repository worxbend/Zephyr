package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun TerminalLauncher.launchSafely(
    sdkmanHome: String,
    candidate: String,
    version: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): TerminalLaunchResult =
    try {
        withContext(dispatcher) {
            launchAsync(sdkmanHome, candidate, version)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ZephyrLogger.warn("Unable to launch activated terminal for $candidate $version.", failure)
        TerminalLaunchResult(
            launched = false,
            message = failure.message?.takeIf(String::isNotBlank) ?: "Unable to launch activated terminal.",
        )
    }

/** Snapshot-state backed, so Compose observes every launch and result change. */
@Stable
internal class VersionTerminalLaunchController(
    private val terminalLauncher: TerminalLauncher,
    private val coroutineScope: CoroutineScope,
) {
    private var launchingKeys by mutableStateOf(emptySet<TerminalLaunchKey>())
    private var results by mutableStateOf<Map<TerminalLaunchKey, TerminalLaunchResult>>(emptyMap())

    var lastResult by mutableStateOf<TerminalLaunchResult?>(null)
        private set

    fun isLaunching(
        candidateName: String,
        version: String,
    ): Boolean = TerminalLaunchKey(candidateName, version) in launchingKeys

    fun resultFor(
        candidateName: String,
        version: String,
    ): TerminalLaunchResult? = results[TerminalLaunchKey(candidateName, version)]

    fun launch(
        sdkmanHome: String?,
        candidateName: String,
        version: String,
    ) {
        val key = TerminalLaunchKey(candidateName, version)
        if (key in launchingKeys || !coroutineScope.isActive) return
        if (sdkmanHome.isNullOrBlank()) {
            recordResult(key, TerminalLaunchResult(launched = false, message = "SDKMAN home is unavailable."))
            return
        }
        launchingKeys = launchingKeys + key
        val job =
            try {
                coroutineScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = terminalLauncher.launchSafely(sdkmanHome, candidateName, version)
                        currentCoroutineContext().ensureActive()
                        recordResult(key, result)
                    } finally {
                        launchingKeys = launchingKeys - key
                    }
                }
            } catch (failure: Throwable) {
                launchingKeys = launchingKeys - key
                throw failure
            }
        job.invokeOnCompletion {
            if (key in launchingKeys) {
                launchingKeys = launchingKeys - key
            }
        }
        try {
            job.start()
        } catch (failure: Throwable) {
            if (key in launchingKeys) {
                launchingKeys = launchingKeys - key
            }
            throw failure
        }
    }

    private fun recordResult(
        key: TerminalLaunchKey,
        result: TerminalLaunchResult,
    ) {
        results = results + (key to result)
        lastResult = result
    }
}

private data class TerminalLaunchKey(
    val candidateName: String,
    val version: String,
)

@Composable
internal fun rememberVersionTerminalLaunchController(): VersionTerminalLaunchController {
    val terminalLauncher = LocalAppServices.current.terminalLauncher
    val coroutineScope = rememberCoroutineScope()
    return remember(terminalLauncher, coroutineScope) {
        VersionTerminalLaunchController(terminalLauncher, coroutineScope)
    }
}

@Composable
internal fun TerminalLaunchButton(
    launching: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = LocalZephyrMetrics.current.controlHeight),
    ) {
        if (launching) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ZephyrProgressIndicator(compact = true)
                Text("Terminal")
            }
        } else {
            Text("Terminal")
        }
    }
}
