package com.worxbend.zephyr

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.worxbend.zephyr.runtime.AppPolicyCoordinator
import com.worxbend.zephyr.runtime.AppRuntime
import com.worxbend.zephyr.settings.AppSettingsRepository
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.settings.createAppSettingsRepository
import com.worxbend.zephyr.settings.reducesMotion
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.CancellationException
import java.awt.Dimension

private data class CloseAttempt(
    val token: Int,
    val retry: Boolean,
)

fun main() {
    val runtime = createRuntime()
    try {
        application {
            var closeAttempt by remember { mutableStateOf<CloseAttempt?>(null) }
            var closeInProgress by remember { mutableStateOf(false) }
            var closeFailure by remember { mutableStateOf<String?>(null) }

            fun requestClose(retry: Boolean = false) {
                if (closeInProgress) return
                closeInProgress = true
                closeFailure = null
                closeAttempt = CloseAttempt(token = (closeAttempt?.token ?: 0) + 1, retry = retry)
            }

            Window(
                onCloseRequest = { requestClose(retry = closeAttempt != null) },
                state = remember { WindowState(width = 1280.dp, height = 820.dp) },
                title = "Zephyr",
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
                val activeAttempt = closeAttempt
                if (activeAttempt != null) {
                    LaunchedEffect(activeAttempt) {
                        try {
                            when (runtime.requestClose(retry = activeAttempt.retry)) {
                                is SettingsCloseResult.Saved -> {
                                    exitApplication()
                                }

                                is SettingsCloseResult.Failed -> {
                                    closeFailure = "Settings have not been durably saved."
                                }

                                is SettingsCloseResult.TimedOut -> {
                                    closeFailure = "Settings shutdown timed out; saving may still be in progress."
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            ZephyrLogger.error("Graceful application shutdown failed.", failure)
                            closeFailure =
                                failure.message?.takeIf(String::isNotBlank)
                                    ?: "Task shutdown or receipt persistence was not acknowledged."
                        } finally {
                            closeInProgress = false
                        }
                    }
                    AppShutdownScreen(
                        failure = closeFailure,
                        onRetry = { requestClose(retry = true) },
                        onExitWithoutAcknowledgement = {
                            runtime.closeBestEffort()
                            exitApplication()
                        },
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
    } finally {
        if (!runtime.isClosed) {
            runtime.closeBestEffort()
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
