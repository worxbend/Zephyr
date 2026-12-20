package com.worxbend.zephyr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.TerminalLaunchResult
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.features.childPresenterScope
import com.worxbend.zephyr.features.launchPresenterWork
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal suspend fun TerminalLauncher.launchSafely(
    sdkmanHome: String,
    candidate: String,
    version: String,
    dispatcher: CoroutineDispatcher? = Dispatchers.Default,
): TerminalLaunchResult =
    try {
        if (dispatcher != null) {
            withContext(dispatcher) {
                launchAsync(sdkmanHome, candidate, version)
            }
        } else {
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

internal data class TerminalLaunchKey(
    val candidateName: String,
    val version: String,
)

internal data class VersionTerminalLaunchState(
    val launchingKeys: Set<TerminalLaunchKey> = emptySet(),
    val results: Map<TerminalLaunchKey, TerminalLaunchResult> = emptyMap(),
    val lastResult: TerminalLaunchResult? = null,
) {
    fun isLaunching(
        candidateName: String,
        version: String,
    ): Boolean = TerminalLaunchKey(candidateName, version) in launchingKeys

    fun resultFor(
        candidateName: String,
        version: String,
    ): TerminalLaunchResult? = results[TerminalLaunchKey(candidateName, version)]
}

/** CAS-backed controller owning a child coroutine scope for per-version activated terminal launches. */
@Stable
internal class VersionTerminalLaunchController(
    private val terminalLauncher: TerminalLauncher,
    parentScope: CoroutineScope,
    private val launchDispatcher: CoroutineDispatcher? = Dispatchers.Default,
) {
    private val scope = childPresenterScope(parentScope)
    private val mutableState = MutableStateFlow(VersionTerminalLaunchState())
    val state: StateFlow<VersionTerminalLaunchState> = mutableState.asStateFlow()
    private var observedState: State<VersionTerminalLaunchState>? = null

    val lastResult: TerminalLaunchResult?
        get() = currentState().lastResult

    fun isLaunching(
        candidateName: String,
        version: String,
    ): Boolean = currentState().isLaunching(candidateName, version)

    fun resultFor(
        candidateName: String,
        version: String,
    ): TerminalLaunchResult? = currentState().resultFor(candidateName, version)

    fun launch(
        sdkmanHome: String?,
        candidateName: String,
        version: String,
    ) {
        if (!scope.isActive) return
        val key = TerminalLaunchKey(candidateName, version)
        if (sdkmanHome.isNullOrBlank()) {
            val unavailable = TerminalLaunchResult(launched = false, message = "SDKMAN home is unavailable.")
            mutableState.update { current ->
                if (key in current.launchingKeys) {
                    current
                } else {
                    current.copy(
                        results = current.results + (key to unavailable),
                        lastResult = unavailable,
                    )
                }
            }
            return
        }
        scope.launchPresenterWork(
            state = mutableState,
            failureLog = "Unable to launch activated terminal for $candidateName $version.",
            fallbackMessage = "Unable to launch activated terminal.",
            admit = { current ->
                if (key in current.launchingKeys) {
                    null
                } else {
                    val previousResult = current.results[key]
                    val clearFailure = previousResult?.launched == false
                    val clearLastResult = clearFailure && current.lastResult == previousResult
                    current.copy(
                        launchingKeys = current.launchingKeys + key,
                        results = if (clearFailure) current.results - key else current.results,
                        lastResult = if (clearLastResult) null else current.lastResult,
                    )
                }
            },
            onFailure = { current, message ->
                if (!scope.isActive) {
                    current
                } else {
                    val result = TerminalLaunchResult(launched = false, message = message)
                    current.copy(
                        results = current.results + (key to result),
                        lastResult = result,
                    )
                }
            },
            release = { current ->
                current.copy(launchingKeys = current.launchingKeys - key)
            },
        ) {
            val result = terminalLauncher.launchSafely(sdkmanHome, candidateName, version, launchDispatcher)
            currentCoroutineContext().ensureActive()
            mutableState.update { current ->
                if (!scope.isActive) {
                    current
                } else {
                    current.copy(
                        results = current.results + (key to result),
                        lastResult = result,
                    )
                }
            }
        }
    }

    fun close() = scope.cancel()

    internal fun bindObservedState(observed: State<VersionTerminalLaunchState>) {
        observedState = observed
    }

    internal fun unbindObservedState() {
        observedState = null
    }

    private fun currentState(): VersionTerminalLaunchState {
        // Subscribe the active Compose recomposition scope when read inside composition,
        // while always returning the latest authoritative StateFlow snapshot.
        observedState?.value
        return mutableState.value
    }
}

@Composable
internal fun rememberVersionTerminalLaunchController(key: Any? = Unit): VersionTerminalLaunchController {
    val terminalLauncher = LocalAppServices.current.terminalLauncher
    val coroutineScope = rememberCoroutineScope()
    val controller =
        remember(key, terminalLauncher, coroutineScope) {
            VersionTerminalLaunchController(terminalLauncher, coroutineScope)
        }
    val observed = controller.state.collectAsState()
    controller.bindObservedState(observed)
    DisposableEffect(controller) {
        onDispose {
            controller.close()
            controller.unbindObservedState()
        }
    }
    return controller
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
