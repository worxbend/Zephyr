package com.worxbend.zephyr

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import com.worxbend.zephyr.data.ActivityStore
import com.worxbend.zephyr.data.DesktopNotificationService
import com.worxbend.zephyr.data.DiagnosticsExporter
import com.worxbend.zephyr.data.OperationJournalExporter
import com.worxbend.zephyr.data.OperationStore
import com.worxbend.zephyr.data.SdkmanRepository
import com.worxbend.zephyr.data.configureSensitiveLogPaths
import com.worxbend.zephyr.data.createActivityStore
import com.worxbend.zephyr.data.createBrowserLauncher
import com.worxbend.zephyr.data.createClipboardService
import com.worxbend.zephyr.data.createDesktopNotificationService
import com.worxbend.zephyr.data.createDesktopProxyConfigurationService
import com.worxbend.zephyr.data.createDesktopSdkmanHomeConfigurationService
import com.worxbend.zephyr.data.createDiagnosticsExporter
import com.worxbend.zephyr.data.createEnvironmentSnapshotService
import com.worxbend.zephyr.data.createOperationJournalExporter
import com.worxbend.zephyr.data.createOperationStore
import com.worxbend.zephyr.data.createPortablePreferencesService
import com.worxbend.zephyr.data.createProjectToolchainService
import com.worxbend.zephyr.data.createSdkmanRepository
import com.worxbend.zephyr.data.createTerminalLauncher
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.logging.redactSensitiveText
import com.worxbend.zephyr.runtime.AppPolicyCoordinator
import com.worxbend.zephyr.runtime.AppRuntime
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.settings.createAppSettingsRepository
import com.worxbend.zephyr.settings.reducesMotion
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Dimension
import java.io.InputStream

private const val SETTINGS_LOAD_FAILURE = "Settings could not be loaded; existing settings were not overwritten."
private const val SETTINGS_NOT_SAVED_FAILURE = "Settings have not been durably saved."
private const val SETTINGS_TIMEOUT_FAILURE = "Settings shutdown timed out; saving may still be in progress."
private const val DEFAULT_SHUTDOWN_FAILURE = "Task shutdown or receipt persistence was not acknowledged."
private const val SHUTDOWN_HOOK_TIMEOUT_MILLIS = 5_000L
private const val SHUTDOWN_HOOK_OUTER_GRACE_MILLIS = 250L
private const val WINDOW_ICON_RESOURCE = "com.worxbend.zephyr.png"

internal fun loadWindowIcon(
    resourcePath: String = WINDOW_ICON_RESOURCE,
    openResource: (String) -> InputStream? = { path ->
        Thread.currentThread().contextClassLoader?.getResourceAsStream(path)
            ?: RuntimeAdapters::class.java.classLoader?.getResourceAsStream(path)
    },
): Painter? =
    try {
        openResource(resourcePath)?.use { stream ->
            val bytes = stream.readBytes()
            if (bytes.isEmpty()) null else BitmapPainter(bytes.decodeToImageBitmap())
        }
    } catch (failure: Exception) {
        ZephyrLogger.warn("Unable to load desktop window icon.", failure)
        null
    }

internal data class CloseAttempt(
    val token: Int,
    val retry: Boolean,
)

internal data class DesktopCloseState(
    val attempt: CloseAttempt? = null,
    val inProgress: Boolean = false,
    val failure: String? = null,
)

internal fun redactShutdownFailureMessage(
    message: String?,
    redact: (String) -> String = ::redactSensitiveText,
): String =
    message
        ?.takeIf(String::isNotBlank)
        ?.let(redact)
        ?.takeIf(String::isNotBlank)
        ?: DEFAULT_SHUTDOWN_FAILURE

internal class DesktopCloseStateMachine(
    private val requestRuntimeClose: suspend (retry: Boolean) -> SettingsCloseResult,
    private val closeBestEffort: () -> Unit,
    private val exitApplication: () -> Unit,
    private val redactFailureMessage: (String) -> String = ::redactSensitiveText,
    private val logFailure: (String, Throwable) -> Unit = ZephyrLogger::error,
    private val onStateChanged: (DesktopCloseState) -> Unit = {},
) {
    var state: DesktopCloseState = DesktopCloseState()
        private set

    fun requestWindowClose(): CloseAttempt? = requestClose(retry = state.attempt != null)

    fun requestRetry(): CloseAttempt? = requestClose(retry = true)

    fun requestClose(retry: Boolean = false): CloseAttempt? {
        if (state.inProgress) return null
        val nextAttempt = CloseAttempt(token = (state.attempt?.token ?: 0) + 1, retry = retry)
        updateState(DesktopCloseState(attempt = nextAttempt, inProgress = true, failure = null))
        return nextAttempt
    }

    suspend fun executeAttempt(attempt: CloseAttempt): SettingsCloseResult? =
        try {
            when (val result = requestRuntimeClose(attempt.retry)) {
                is SettingsCloseResult.Saved -> {
                    exitApplication()
                    result
                }

                is SettingsCloseResult.Failed -> {
                    val failureMessage =
                        if (result.status.reason == SettingsFailureReason.Load) {
                            SETTINGS_LOAD_FAILURE
                        } else {
                            SETTINGS_NOT_SAVED_FAILURE
                        }
                    updateState(state.copy(failure = failureMessage))
                    result
                }

                is SettingsCloseResult.TimedOut -> {
                    updateState(state.copy(failure = SETTINGS_TIMEOUT_FAILURE))
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logFailure("Graceful application shutdown failed.", failure)
            updateState(state.copy(failure = redactShutdownFailureMessage(failure.message, redactFailureMessage)))
            null
        } finally {
            updateState(state.copy(inProgress = false))
        }

    fun exitWithoutAcknowledgement() {
        try {
            closeBestEffort()
        } catch (failure: Exception) {
            logFailure("Best-effort application shutdown failed.", failure)
        } finally {
            exitApplication()
        }
    }

    private fun updateState(next: DesktopCloseState) {
        state = next
        onStateChanged(next)
    }
}

internal fun registerShutdownHook(
    hook: Thread,
    addHook: (Thread) -> Unit = { Runtime.getRuntime().addShutdownHook(it) },
): Boolean =
    try {
        addHook(hook)
        true
    } catch (_: IllegalStateException) {
        false
    }

internal fun unregisterShutdownHook(
    hook: Thread,
    removeHook: (Thread) -> Boolean = { Runtime.getRuntime().removeShutdownHook(it) },
): Boolean =
    try {
        removeHook(hook)
    } catch (_: IllegalStateException) {
        // Shutdown is already in progress; the JVM will run or has already started the hook.
        false
    }

internal fun shutdownHookInnerBudgetMillis(outerTimeoutMillis: Long): Long {
    require(outerTimeoutMillis > 0L) { "Shutdown hook timeout must be positive." }
    if (outerTimeoutMillis == 1L) return 1L
    val grace = minOf(SHUTDOWN_HOOK_OUTER_GRACE_MILLIS, (outerTimeoutMillis / 10L).coerceAtLeast(1L))
    return (outerTimeoutMillis - grace).coerceAtLeast(1L)
}

internal fun runShutdownHook(
    runtime: AppRuntime,
    timeoutMillis: Long = SHUTDOWN_HOOK_TIMEOUT_MILLIS,
) {
    val innerBudgetMillis = shutdownHookInnerBudgetMillis(timeoutMillis)
    runShutdownHook(
        isClosed = { runtime.isClosed },
        requestClose = { runtime.requestCloseForShutdownHook(timeoutMillis = innerBudgetMillis) },
        closeBestEffort = runtime::closeBestEffort,
        timeoutMillis = timeoutMillis,
    )
}

internal fun runShutdownHook(
    isClosed: () -> Boolean,
    requestClose: suspend () -> SettingsCloseResult,
    closeBestEffort: () -> Unit,
    timeoutMillis: Long = SHUTDOWN_HOOK_TIMEOUT_MILLIS,
) {
    require(timeoutMillis > 0L) { "Shutdown hook timeout must be positive." }
    if (isClosed()) return
    val saved =
        try {
            val result =
                runBlocking {
                    withTimeoutOrNull(timeoutMillis) {
                        requestClose()
                    }
                }
            if (result == null) {
                ZephyrLogger.warn("Shutdown hook drain timed out after ${timeoutMillis}ms; falling back to best-effort close.")
            }
            result is SettingsCloseResult.Saved
        } catch (failure: Exception) {
            ZephyrLogger.warn("Shutdown hook drain failed; falling back to best-effort close.", failure)
            false
        }
    if (!saved && !isClosed()) {
        runCatching(closeBestEffort).onFailure { failure ->
            ZephyrLogger.warn("Best-effort shutdown close failed.", failure)
        }
    }
}

fun main() {
    runDesktopMain()
}

internal fun runDesktopMain(
    createRuntime: () -> AppRuntime = ::createRuntime,
    addShutdownHook: (Thread) -> Unit = { Runtime.getRuntime().addShutdownHook(it) },
    removeShutdownHook: (Thread) -> Boolean = { Runtime.getRuntime().removeShutdownHook(it) },
    runApplication: (AppRuntime) -> Unit = ::runDesktopApplication,
    closeBestEffort: (AppRuntime) -> Unit = AppRuntime::closeBestEffort,
    exitProcess: (Int) -> Unit = { status -> kotlin.system.exitProcess(status) },
) {
    val runtime = createRuntime()
    var shutdownHook: Thread? = null
    var hookRegistered = false
    var hookUnregistered = false
    var normalExit = false
    var primaryFailure: Throwable? = null
    try {
        val hook = Thread({ runShutdownHook(runtime) }, "zephyr-shutdown-hook")
        shutdownHook = hook
        hookRegistered = registerShutdownHook(hook, addHook = addShutdownHook)
        if (hookRegistered) {
            runApplication(runtime)
            normalExit = true
        }
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (hookRegistered) {
            val hook = shutdownHook
            if (hook != null) {
                try {
                    hookUnregistered = unregisterShutdownHook(hook, removeHook = removeShutdownHook)
                } catch (cleanupFailure: Throwable) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupFailure)
                    } else {
                        ZephyrLogger.error("Failed to unregister desktop shutdown hook.", cleanupFailure)
                    }
                }
            }
        }
        if ((!hookRegistered || hookUnregistered) && !runtime.isClosed) {
            try {
                closeBestEffort(runtime)
            } catch (cleanupFailure: Throwable) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(cleanupFailure)
                } else {
                    ZephyrLogger.error("Best-effort desktop runtime close failed during exit.", cleanupFailure)
                }
            }
        }
    }
    if (normalExit && hookUnregistered) {
        exitProcess(0)
    }
}

private fun runDesktopApplication(runtime: AppRuntime) {
    application(exitProcessOnExit = false) {
        var closeState by remember { mutableStateOf(DesktopCloseState()) }
        val closeStateMachine =
            remember(runtime) {
                DesktopCloseStateMachine(
                    requestRuntimeClose = { retry -> runtime.requestClose(retry = retry) },
                    closeBestEffort = runtime::closeBestEffort,
                    exitApplication = ::exitApplication,
                    onStateChanged = { closeState = it },
                )
            }

        val windowIcon = remember { loadWindowIcon() }
        Window(
            onCloseRequest = { closeStateMachine.requestWindowClose() },
            state = remember { WindowState(width = 1280.dp, height = 820.dp) },
            title = "Zephyr",
            icon = windowIcon,
        ) {
            LaunchedEffect(window) { window.minimumSize = Dimension(800, 600) }
            val currentSettings by runtime.settings.state.collectAsState()
            var systemDarkTheme by remember { mutableStateOf(false) }
            var systemReducedMotion by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                systemDarkTheme = isSystemDarkMode()
                systemReducedMotion = isSystemReducedMotion()
            }
            val darkTheme =
                when (currentSettings.themePreference) {
                    ThemePreference.System -> systemDarkTheme
                    ThemePreference.Light -> false
                    ThemePreference.Dark -> true
                }
            val activeAttempt = closeState.attempt
            if (activeAttempt != null) {
                LaunchedEffect(activeAttempt) {
                    closeStateMachine.executeAttempt(activeAttempt)
                }
                AppShutdownScreen(
                    failure = closeState.failure,
                    onRetry = { closeStateMachine.requestRetry() },
                    onExitWithoutAcknowledgement = closeStateMachine::exitWithoutAcknowledgement,
                    darkTheme = darkTheme,
                    density = currentSettings.uiDensity,
                    textScale = currentSettings.textScale,
                    reducedMotion = currentSettings.motionPreference.reducesMotion(systemReducedMotion),
                )
            } else {
                CompositionLocalProvider(LocalAppServices provides runtime.services) {
                    App(
                        viewModel = runtime.viewModel,
                        settingsStore = runtime.settings,
                        systemDarkMode = systemDarkTheme,
                        systemReducedMotion = systemReducedMotion,
                    )
                }
            }
        }
    }
}

/** Ports one [AppRuntime] is assembled from: production desktop adapters, or memory-only ports in tests. */
internal class RuntimeAdapters(
    val services: AppServices,
    val settingsRepository: AppSettingsRepository,
    val sdkmanRepository: SdkmanRepository,
    val journalExporter: OperationJournalExporter,
    val diagnosticsExporter: DiagnosticsExporter,
    val operationStore: OperationStore,
    val activityStore: ActivityStore,
    val notifications: DesktopNotificationService,
)

/** The only place production adapters are constructed; common code receives ports, never adapter factories. */
private fun createDesktopAdapters(): RuntimeAdapters {
    val proxyConfigurationService = createDesktopProxyConfigurationService()
    val sdkmanHomeConfigurationService = createDesktopSdkmanHomeConfigurationService()
    configureSensitiveLogPaths(sdkmanHomeConfigurationService)
    val settingsRepository = createAppSettingsRepository()
    val sdkmanRepository =
        createSdkmanRepository(
            proxyConfigurationService = proxyConfigurationService,
            sdkmanHomeConfigurationService = sdkmanHomeConfigurationService,
        )
    val journalExporter = createOperationJournalExporter(sdkmanHomeConfigurationService)
    val diagnosticsExporter = createDiagnosticsExporter(sdkmanHomeConfigurationService)
    val operationStore = createOperationStore(sdkmanHomeConfigurationService)
    val activityStore = createActivityStore(sdkmanHomeConfigurationService)
    val desktopNotificationService = createDesktopNotificationService()
    val services =
        AppServices(
            browserLauncher = createBrowserLauncher(),
            clipboardService = createClipboardService(),
            terminalLauncher = createTerminalLauncher(),
            projectToolchainService = createProjectToolchainService(),
            environmentSnapshotService = createEnvironmentSnapshotService(),
            proxyConfigurationService = proxyConfigurationService,
            sdkmanHomeConfigurationService = sdkmanHomeConfigurationService,
            portablePreferencesService = createPortablePreferencesService(),
        )
    return RuntimeAdapters(
        services = services,
        settingsRepository = settingsRepository,
        sdkmanRepository = sdkmanRepository,
        journalExporter = journalExporter,
        diagnosticsExporter = diagnosticsExporter,
        operationStore = operationStore,
        activityStore = activityStore,
        notifications = desktopNotificationService,
    )
}

/** The only runtime assembly point. A failure part-way closes every component created so far. */
internal fun createRuntime(adapters: RuntimeAdapters = createDesktopAdapters()): AppRuntime =
    assembleOrRollBack {
        val settings = closeOnFailure(AppSettingsStore(adapters.settingsRepository), AppSettingsStore::close)
        val viewModel =
            closeOnFailure(
                ZephyrViewModel(
                    repository = adapters.sdkmanRepository,
                    journalExporter = adapters.journalExporter,
                    diagnosticsExporter = adapters.diagnosticsExporter,
                    operationStore = adapters.operationStore,
                    activityStore = adapters.activityStore,
                ),
                ZephyrViewModel::close,
            )
        val policies =
            closeOnFailure(
                AppPolicyCoordinator(
                    states = viewModel.state,
                    settings = settings,
                    notifications = adapters.notifications,
                    refreshMetadataIfIdle = viewModel::refreshMetadataIfIdle,
                ),
                AppPolicyCoordinator::close,
            )
        AppRuntime(viewModel, settings, adapters.services, policies)
    }

/** Components created so far by one assembly; on failure they are closed newest-first. */
internal class PartialAssembly {
    private val closers = ArrayDeque<() -> Unit>()

    fun <T> closeOnFailure(
        component: T,
        close: (T) -> Unit,
    ): T {
        closers.addFirst { close(component) }
        return component
    }

    /** Close failures never mask [failure]; they are attached to it as suppressed exceptions. */
    fun rollBack(failure: Throwable) {
        closers.forEach { close -> runCatching(close).onFailure(failure::addSuppressed) }
    }
}

internal inline fun <T> assembleOrRollBack(build: PartialAssembly.() -> T): T {
    val assembly = PartialAssembly()
    try {
        return assembly.build()
    } catch (failure: Throwable) {
        assembly.rollBack(failure)
        throw failure
    }
}
