package com.worxbend.zephyr.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.Badge
import com.worxbend.zephyr.BadgeTone
import com.worxbend.zephyr.InlineFeedbackText
import com.worxbend.zephyr.KeyValueRow
import com.worxbend.zephyr.LocalAppServices
import com.worxbend.zephyr.LocalZephyrMetrics
import com.worxbend.zephyr.PageTitle
import com.worxbend.zephyr.PanelHeading
import com.worxbend.zephyr.ZephyrCheckboxRow
import com.worxbend.zephyr.ZephyrKeycap
import com.worxbend.zephyr.ZephyrPanel
import com.worxbend.zephyr.ZephyrProgressIndicator
import com.worxbend.zephyr.ZephyrRecordLayout
import com.worxbend.zephyr.ZephyrScrollPane
import com.worxbend.zephyr.ZephyrSegmentedControl
import com.worxbend.zephyr.ZephyrSettingsRow
import com.worxbend.zephyr.ZephyrToggle
import com.worxbend.zephyr.ZephyrToolbarButton
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.ProxyCredentialStatus
import com.worxbend.zephyr.keyboardShortcutHelp
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.CleanupGracePeriod
import com.worxbend.zephyr.settings.MetadataRefreshSchedule
import com.worxbend.zephyr.settings.MotionPreference
import com.worxbend.zephyr.settings.OperationNotificationPolicy
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
import com.worxbend.zephyr.settings.TextScale
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.settings.UiDensity
import com.worxbend.zephyr.settings.UpdateNotificationPolicy
import com.worxbend.zephyr.zephyrContentScale

@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    settingsSaveStatus: SettingsSaveStatus? = null,
    onRetrySettingsSave: () -> Unit = {},
) {
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val presenter =
        remember(services) {
            SettingsPresenter(
                services.proxyConfigurationService,
                services.sdkmanHomeConfigurationService,
                services.portablePreferencesService,
                scope,
                autoLoad = false,
            )
        }
    DisposableEffect(presenter) { onDispose(presenter::close) }
    LaunchedEffect(presenter) { presenter.load() }
    val workflow by presenter.state.collectAsState()
    val settingsWritable =
        when (settingsSaveStatus) {
            SettingsSaveStatus.Loading -> false
            is SettingsSaveStatus.Failed -> settingsSaveStatus.reason != SettingsFailureReason.Load
            else -> true
        }
    val proxyControlsEnabled = workflow.loaded && !workflow.busy
    ZephyrScrollPane(
        modifier =
            Modifier
                .fillMaxHeight()
                .widthIn(max = 920.dp)
                .fillMaxWidth(),
        spacing = 28.dp,
    ) {
        PageTitle("Settings", "Personalize Zephyr. Save status tracks persistence for this desktop user.")
        settingsSaveStatus?.let { status ->
            SettingsSaveStatusBanner(status = status, onRetrySettingsSave = onRetrySettingsSave)
        }
        ServiceSettingsLoadStatus(
            loaded = workflow.loaded,
            loading = workflow.loading,
            busy = workflow.busy,
            loadError = workflow.loadError,
            onRetryLoad = presenter::load,
        )
        AppearanceSettingsSection(
            settings = settings,
            onSettingsChange = onSettingsChange,
            enabled = settingsWritable,
        )
        AutomationSettingsSection(
            settings = settings,
            onSettingsChange = onSettingsChange,
            enabled = settingsWritable,
        )
        PrivacySettingsSection(
            settings = settings,
            onSettingsChange = onSettingsChange,
            enabled = settingsWritable,
        )
        SdkmanInstallationSection(
            loaded = workflow.loaded,
            loading = workflow.loading,
            customSdkmanHome = workflow.customSdkmanHome,
            busy = workflow.busy,
            message = workflow.sdkmanHomeMessage,
            messageIsError = workflow.sdkmanHomeMessageIsError,
            onChooseHome = presenter::chooseHome,
            onClearHome = presenter::clearHome,
        )
        EnterpriseProxySection(
            proxyConfiguration = workflow.proxy,
            proxyPort = workflow.port,
            controlsEnabled = proxyControlsEnabled,
            message = workflow.proxyMessage,
            messageIsError = workflow.proxyMessageIsError,
            onEditProxy = presenter::editProxy,
            onEditPort = presenter::editPort,
            onSaveProxy = presenter::saveProxy,
            onClearPassword = presenter::clearPassword,
        )
        PortablePreferencesSection(
            settings = settings,
            busy = workflow.busy,
            importEnabled = settingsWritable,
            message = workflow.portablePreferencesMessage,
            messageIsError = workflow.portablePreferencesMessageIsError,
            onExportPreferences = presenter::exportPreferences,
            onImportPreferences = { presenter.importPreferences(onSettingsChange) },
        )
        KeyboardShortcutsSection()
    }
}

@Composable
private fun SettingsSaveStatusBanner(
    status: SettingsSaveStatus,
    onRetrySettingsSave: () -> Unit,
) {
    val description =
        when (status) {
            SettingsSaveStatus.Loading -> {
                "Loading saved settings…"
            }

            is SettingsSaveStatus.Dirty -> {
                "Settings have unsaved changes."
            }

            is SettingsSaveStatus.Saving -> {
                "Saving settings…"
            }

            is SettingsSaveStatus.Saved -> {
                "Settings saved."
            }

            is SettingsSaveStatus.Failed -> {
                when (status.reason) {
                    SettingsFailureReason.Load -> {
                        "Saved settings could not be loaded. Existing persisted settings have not been replaced."
                    }

                    SettingsFailureReason.Save -> {
                        "Settings have unsaved changes. Saving failed; changes are not durably confirmed."
                    }

                    SettingsFailureReason.Transform -> {
                        "The settings change could not be applied."
                    }
                }
            }
        }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        InlineFeedbackText(message = description, isError = status is SettingsSaveStatus.Failed)
        if (status is SettingsSaveStatus.Failed) {
            val retryLabel =
                when (status.reason) {
                    SettingsFailureReason.Load -> "Retry loading settings"
                    SettingsFailureReason.Save -> "Retry settings save"
                    SettingsFailureReason.Transform -> "Retry"
                }
            ZephyrToolbarButton(retryLabel, onClick = onRetrySettingsSave)
        }
    }
}

@Composable
private fun ServiceSettingsLoadStatus(
    loaded: Boolean,
    loading: Boolean,
    busy: Boolean,
    loadError: String?,
    onRetryLoad: () -> Unit,
) {
    when {
        !loaded && loading -> {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ZephyrProgressIndicator(compact = true)
                InlineFeedbackText(message = "Loading service settings…", isError = false)
            }
        }

        !loaded -> {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                ZephyrToolbarButton("Retry loading service settings", onClick = onRetryLoad, enabled = !busy)
                loadError?.let { InlineFeedbackText(message = it, isError = true) }
            }
        }

        else -> {
            loadError?.let { InlineFeedbackText(message = it, isError = true) }
        }
    }
}

@Composable
private fun AppearanceSettingsSection(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    enabled: Boolean,
) {
    SettingsGroup("Appearance", "Workbench colors and information density") {
        ZephyrSettingsRow(
            title = "Theme",
            description = "Follow the Linux desktop or use an explicit light or dark theme.",
        ) {
            ZephyrSegmentedControl(
                options = ThemePreference.entries,
                selected = settings.themePreference,
                label = ThemePreference::label,
                onSelected = { selected -> onSettingsChange { it.copy(themePreference = selected) } },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "UI density",
            description = "Compact fits more information; Comfortable adds spacing and larger controls.",
        ) {
            ZephyrSegmentedControl(
                options = UiDensity.entries,
                selected = settings.uiDensity,
                label = UiDensity::label,
                onSelected = { selected -> onSettingsChange { it.copy(uiDensity = selected) } },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Text scale",
            description = "Scale all application text and fixed-height controls from 100% to 200%.",
        ) {
            ZephyrSegmentedControl(
                options = TextScale.entries,
                selected = settings.textScale,
                label = TextScale::label,
                onSelected = { selected -> onSettingsChange { it.copy(textScale = selected) } },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Motion",
            description = "Follow the desktop preference or explicitly use full or reduced motion.",
        ) {
            ZephyrSegmentedControl(
                options = MotionPreference.entries,
                selected = settings.motionPreference,
                label = MotionPreference::label,
                onSelected = { selected -> onSettingsChange { it.copy(motionPreference = selected) } },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Navigation width",
            description =
                if (settings.navigationWidthDp == 0) {
                    "Using the density-aware default. Drag the sidebar divider to resize."
                } else {
                    "${settings.navigationWidthDp} dp. Drag the sidebar divider to resize."
                },
        ) {
            ZephyrToolbarButton(
                label = "Reset width",
                onClick = { onSettingsChange { it.copy(navigationWidthDp = 0) } },
                enabled = enabled && settings.navigationWidthDp != 0,
            )
        }
    }
}

@Composable
private fun AutomationSettingsSection(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    enabled: Boolean,
) {
    SettingsGroup("Automation", "Opt-in background metadata maintenance") {
        ZephyrSettingsRow(
            title = "Metadata refresh",
            description = "Refresh the SDKMAN catalog only while Zephyr is open and idle.",
        ) {
            ZephyrSegmentedControl(
                options = MetadataRefreshSchedule.entries,
                selected = settings.metadataRefreshSchedule,
                label = MetadataRefreshSchedule::label,
                onSelected = { selected ->
                    onSettingsChange { it.copy(metadataRefreshSchedule = selected) }
                },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Update notifications",
            description = "Show path-free desktop notices for available updates or every completed check.",
        ) {
            ZephyrSegmentedControl(
                options = UpdateNotificationPolicy.entries,
                selected = settings.updateNotificationPolicy,
                label = UpdateNotificationPolicy::label,
                onSelected = { selected ->
                    onSettingsChange { it.copy(updateNotificationPolicy = selected) }
                },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Operation notifications",
            description = "Show path-free desktop notices when reviewed operations finish.",
        ) {
            ZephyrSegmentedControl(
                options = OperationNotificationPolicy.entries,
                selected = settings.operationNotificationPolicy,
                label = OperationNotificationPolicy::label,
                onSelected = { selected ->
                    onSettingsChange { it.copy(operationNotificationPolicy = selected) }
                },
                enabled = enabled,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ZephyrSettingsRow(
            title = "Local-only grace period",
            description = "Flag versions for review after this age; Zephyr never deletes them automatically.",
        ) {
            ZephyrSegmentedControl(
                options = CleanupGracePeriod.entries,
                selected = settings.cleanupGracePeriod,
                label = CleanupGracePeriod::label,
                onSelected = { selected ->
                    onSettingsChange { it.copy(cleanupGracePeriod = selected) }
                },
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun PrivacySettingsSection(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    enabled: Boolean,
) {
    SettingsGroup("Privacy", "Control machine-specific information in the application chrome") {
        ZephyrSettingsRow(
            title = "Show SDKMAN home path",
            description = "Display the local SDKMAN path in the toolbar and status bar.",
        ) {
            ZephyrToggle(
                checked = settings.showSdkmanHome,
                onCheckedChange = { visible -> onSettingsChange { it.copy(showSdkmanHome = visible) } },
                label = "Show SDKMAN home path",
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun SdkmanInstallationSection(
    loaded: Boolean,
    loading: Boolean,
    customSdkmanHome: String?,
    busy: Boolean,
    message: String?,
    messageIsError: Boolean,
    onChooseHome: () -> Unit,
    onClearHome: () -> Unit,
) {
    val activeHomeLabel =
        when {
            customSdkmanHome != null -> customSdkmanHome
            loaded -> "Automatic discovery"
            loading -> "Loading…"
            else -> "Unavailable"
        }
    SettingsGroup(
        "SDKMAN installation",
        "Choose an explicit SDKMAN home only when automatic discovery is not appropriate.",
    ) {
        KeyValueRow("Active after restart", activeHomeLabel)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ZephyrToolbarButton(
                label = "Choose SDKMAN home…",
                enabled = !busy,
                onClick = onChooseHome,
            )
            ZephyrToolbarButton(
                label = "Use automatic discovery",
                onClick = onClearHome,
                enabled = !busy && customSdkmanHome != null,
            )
        }
        message?.let { InlineFeedbackText(message = it, isError = messageIsError) }
        Text(
            "Any real, non-symlink directory containing candidates/ is accepted; " +
                "bin/sdkman-init.sh is optional and validated safely when present.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EnterpriseProxySection(
    proxyConfiguration: ProxyConfiguration,
    proxyPort: String,
    controlsEnabled: Boolean,
    message: String?,
    messageIsError: Boolean,
    onEditProxy: ((ProxyConfiguration) -> ProxyConfiguration) -> Unit,
    onEditPort: (String) -> Unit,
    onSaveProxy: (String?) -> Unit,
    onClearPassword: () -> Unit,
) {
    var proxyPassword by remember { mutableStateOf("") }
    SettingsGroup(
        "Enterprise proxy",
        "Coordinates stay in preferences; passwords use Linux Secret Service and never enter Zephyr settings.",
    ) {
        ZephyrCheckboxRow(
            checked = proxyConfiguration.enabled,
            onCheckedChange = { enabled -> onEditProxy { proxy -> proxy.copy(enabled = enabled) } },
            enabled = controlsEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Use proxy for Zephyr's SDKMAN API v2 requests and downloads", modifier = Modifier.weight(1f))
        }
        if (proxyConfiguration.hasStoredPassword) {
            Badge("Password stored securely", BadgeTone.Success)
        }
        when (proxyConfiguration.credentialStatus) {
            ProxyCredentialStatus.Unavailable -> Badge("Credential service unavailable", BadgeTone.Warning)
            ProxyCredentialStatus.Failed -> Badge("Credential lookup failed", BadgeTone.Warning)
            else -> Unit
        }
        if (proxyConfiguration.pendingCredentialCleanup) {
            Badge("Credential cleanup requires retry", BadgeTone.Warning)
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = proxyConfiguration.host,
                onValueChange = { onEditProxy { proxy -> proxy.copy(host = it.take(255)) } },
                enabled = controlsEnabled,
                label = { Text("Host") },
                singleLine = true,
                modifier = Modifier.width(280.dp * zephyrContentScale()),
            )
            OutlinedTextField(
                value = proxyPort,
                onValueChange = onEditPort,
                enabled = controlsEnabled,
                label = { Text("Port") },
                singleLine = true,
                modifier = Modifier.width(120.dp * zephyrContentScale()),
            )
            OutlinedTextField(
                value = proxyConfiguration.username,
                onValueChange = { onEditProxy { proxy -> proxy.copy(username = it.take(128)) } },
                enabled = controlsEnabled,
                label = { Text("Username (optional)") },
                singleLine = true,
                modifier = Modifier.width(280.dp * zephyrContentScale()),
            )
            OutlinedTextField(
                value = proxyPassword,
                onValueChange = { proxyPassword = it.take(512) },
                enabled = controlsEnabled,
                label = { Text(if (proxyConfiguration.hasStoredPassword) "New password (optional)" else "Password (optional)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.width(280.dp * zephyrContentScale()),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ZephyrToolbarButton(
                label = "Save proxy",
                enabled = controlsEnabled,
                onClick = {
                    onSaveProxy(proxyPassword.takeIf(String::isNotEmpty))
                    proxyPassword = ""
                },
            )
            ZephyrToolbarButton(
                label = "Clear password",
                onClick = onClearPassword,
                enabled =
                    controlsEnabled &&
                        (
                            proxyConfiguration.hasStoredPassword || proxyConfiguration.pendingCredentialCleanup ||
                                proxyConfiguration.credentialStatus == ProxyCredentialStatus.Failed
                        ),
            )
        }
        message?.let { InlineFeedbackText(message = it, isError = messageIsError) }
    }
}

@Composable
private fun PortablePreferencesSection(
    settings: AppSettings,
    busy: Boolean,
    importEnabled: Boolean,
    message: String?,
    messageIsError: Boolean,
    onExportPreferences: (AppSettings) -> Unit,
    onImportPreferences: () -> Unit,
) {
    SettingsGroup(
        "Portable preferences",
        "Move non-sensitive appearance, workflow, favorites, profiles, and filter choices between Zephyr installations.",
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ZephyrToolbarButton(
                label = "Export preferences…",
                enabled = !busy,
                onClick = { onExportPreferences(settings) },
            )
            ZephyrToolbarButton(
                label = "Import preferences…",
                enabled = !busy && importEnabled,
                onClick = onImportPreferences,
            )
        }
        Text(
            "Excluded by design: machine paths, proxy settings and passwords, local observations, caches, and operation history.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        message?.let { InlineFeedbackText(message = it, isError = messageIsError) }
    }
}

@Composable
private fun KeyboardShortcutsSection() {
    SettingsGroup("Keyboard shortcuts", "Use Zephyr without leaving the keyboard") {
        keyboardShortcutHelp.forEach { shortcut ->
            ZephyrRecordLayout(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                content = { Text(shortcut.description, style = MaterialTheme.typography.bodyMedium) },
                actions = { ZephyrKeycap(shortcut.keys) },
            )
        }
    }
}

@Composable
private fun SettingsGroup(
    title: String,
    description: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelHeading(title, description)
        ZephyrPanel(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(LocalZephyrMetrics.current.panelPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}
