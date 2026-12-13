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
import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.data.SdkmanHomePathResolver
import com.worxbend.zephyr.data.configureSensitiveLogPaths
import com.worxbend.zephyr.data.createActivityStore
import com.worxbend.zephyr.data.createBrowserLauncher
import com.worxbend.zephyr.data.createClipboardService
import com.worxbend.zephyr.data.createDesktopNotificationService
import com.worxbend.zephyr.data.createDiagnosticsExporter
import com.worxbend.zephyr.data.createEnvironmentSnapshotService
import com.worxbend.zephyr.data.createOperationJournalExporter
import com.worxbend.zephyr.data.createOperationStore
import com.worxbend.zephyr.data.createPortablePreferencesService
import com.worxbend.zephyr.data.createProjectToolchainService
import com.worxbend.zephyr.data.createProxyConfigurationService
import com.worxbend.zephyr.data.createSdkmanHomeConfigurationService
import com.worxbend.zephyr.data.createSdkmanRepository
import com.worxbend.zephyr.data.createTerminalLauncher
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.runtime.AppPolicyCoordinator
import com.worxbend.zephyr.runtime.AppRuntime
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

/** The only production assembly point; common code receives ports, never adapter factories. */
private fun createRuntime(): AppRuntime {
    val proxyConfigurationService = createProxyConfigurationService()
    val sdkmanHomeConfigurationService = createSdkmanHomeConfigurationService()
    val proxyEnvironmentProvider =
        requireNotNull(proxyConfigurationService as? ProxyEnvironmentProvider) {
            "Desktop runtime requires a ProxyConfigurationService implementing ProxyEnvironmentProvider."
        }
    val sdkmanHomePathResolver =
        requireNotNull(sdkmanHomeConfigurationService as? SdkmanHomePathResolver) {
            "Desktop runtime requires an SdkmanHomeConfigurationService implementing SdkmanHomePathResolver."
        }
    configureSensitiveLogPaths(sdkmanHomePathResolver)
    val settingsRepository = createAppSettingsRepository()
    val sdkmanRepository =
        createSdkmanRepository(
            proxyEnvironmentProvider = proxyEnvironmentProvider,
            sdkmanHomePathResolver = sdkmanHomePathResolver,
        )
    val journalExporter = createOperationJournalExporter(sdkmanHomePathResolver)
    val diagnosticsExporter = createDiagnosticsExporter(sdkmanHomePathResolver)
    val operationStore = createOperationStore(sdkmanHomePathResolver)
    val activityStore = createActivityStore(sdkmanHomePathResolver)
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
    var settings: AppSettingsStore? = null
    var viewModel: ZephyrViewModel? = null
    var policies: AppPolicyCoordinator? = null
    try {
        settings = AppSettingsStore(settingsRepository)
        viewModel =
            ZephyrViewModel(
                repository = sdkmanRepository,
                journalExporter = journalExporter,
                diagnosticsExporter = diagnosticsExporter,
                operationStore = operationStore,
                activityStore = activityStore,
            )
        policies =
            AppPolicyCoordinator(
                states = viewModel.state,
                settings = settings,
                notifications = desktopNotificationService,
                refreshMetadataIfIdle = viewModel::refreshMetadataIfIdle,
            )
        return AppRuntime(viewModel, settings, services, policies)
    } catch (failure: Throwable) {
        runCatching { policies?.close() }.onFailure(failure::addSuppressed)
        runCatching { viewModel?.close() }.onFailure(failure::addSuppressed)
        runCatching { settings?.close() }.onFailure(failure::addSuppressed)
        throw failure
    }
}
