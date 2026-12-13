package com.worxbend.zephyr.features.settings

import com.worxbend.zephyr.data.PortablePreferencesService
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.ProxyConfigurationService
import com.worxbend.zephyr.data.SdkmanHomeConfigurationService
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.applyPortablePreferences
import com.worxbend.zephyr.settings.portablePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsState(
    val proxy: ProxyConfiguration = ProxyConfiguration(),
    val port: String = "8080",
    val proxyMessage: String? = null,
    val customSdkmanHome: String? = null,
    val sdkmanHomeMessage: String? = null,
    val portablePreferencesMessage: String? = null,
    val busy: Boolean = false,
    val loaded: Boolean = false,
    val loadError: String? = null,
    val proxyMessageIsError: Boolean = false,
    val sdkmanHomeMessageIsError: Boolean = false,
    val portablePreferencesMessageIsError: Boolean = false,
)

private enum class SettingsSection {
    Load,
    Proxy,
    Home,
    Preferences,
}

/** Owns settings IO; draft password is passed once, never retained in observable state. */
class SettingsPresenter(
    private val proxyService: ProxyConfigurationService,
    private val homeService: SdkmanHomeConfigurationService,
    private val preferencesService: PortablePreferencesService,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(SettingsState())
    val state = mutableState.asStateFlow()

    init {
        load()
    }

    fun editProxy(transform: (ProxyConfiguration) -> ProxyConfiguration) {
        mutableState.update { current ->
            if (!current.busy && current.loaded) current.copy(proxy = transform(current.proxy)) else current
        }
    }

    fun editPort(value: String) {
        mutableState.update { current ->
            if (!current.busy && current.loaded) current.copy(port = value.filter(Char::isDigit).take(5)) else current
        }
    }

    fun load() =
        work(SettingsSection.Load) {
            val configuration = proxyService.load()
            val home = homeService.configuredPath()
            mutableState.update {
                it.copy(
                    proxy = configuration,
                    port = configuration.port.toString(),
                    customSdkmanHome = home,
                    loaded = true,
                    loadError = null,
                )
            }
        }

    fun saveProxy(password: String?) =
        work(SettingsSection.Proxy, requireLoaded = true) { draft ->
            val result = proxyService.save(draft.proxy.copy(port = draft.port.toIntOrNull() ?: 0), password)
            mutableState.update {
                it.copy(
                    proxyMessage = result.message,
                    proxyMessageIsError = !result.success,
                )
            }
            if (result.success || result.settingsSaved || result.recoveryRequired) reloadProxy()
        }

    fun clearPassword() =
        work(SettingsSection.Proxy, requireLoaded = true) {
            val result = proxyService.clearPassword()
            mutableState.update {
                it.copy(
                    proxyMessage = result.message,
                    proxyMessageIsError = !result.success,
                )
            }
            if (result.success || result.settingsSaved || result.recoveryRequired) reloadProxy()
        }

    private suspend fun reloadProxy() {
        try {
            val configuration = proxyService.load()
            mutableState.update { it.copy(proxy = configuration, port = configuration.port.toString()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ZephyrLogger.warn("Unable to reload proxy configuration after update.", failure)
        }
    }

    fun chooseHome() =
        work(SettingsSection.Home) {
            homeService.chooseAndSave()?.let { result ->
                mutableState.update {
                    it.copy(
                        sdkmanHomeMessage = result.message,
                        sdkmanHomeMessageIsError = !result.success,
                        customSdkmanHome = if (result.success) result.path else it.customSdkmanHome,
                    )
                }
            }
        }

    fun clearHome() =
        work(SettingsSection.Home) {
            val result = homeService.clear()
            mutableState.update {
                it.copy(
                    sdkmanHomeMessage = result.message,
                    sdkmanHomeMessageIsError = !result.success,
                    customSdkmanHome = if (result.success) null else it.customSdkmanHome,
                )
            }
        }

    fun exportPreferences(settings: AppSettings) =
        work(SettingsSection.Preferences) {
            preferencesService.chooseAndWrite(settings.portablePreferences())?.let { file ->
                mutableState.update {
                    it.copy(
                        portablePreferencesMessage = "Exported portable preferences to $file.",
                        portablePreferencesMessageIsError = false,
                    )
                }
            }
        }

    fun importPreferences(onSettingsChange: ((AppSettings) -> AppSettings) -> Unit) =
        work(SettingsSection.Preferences) {
            preferencesService.chooseAndRead()?.let { portable ->
                onSettingsChange { it.applyPortablePreferences(portable) }
                mutableState.update {
                    it.copy(
                        portablePreferencesMessage = "Imported portable preferences.",
                        portablePreferencesMessageIsError = false,
                    )
                }
            }
        }

    private fun work(
        section: SettingsSection,
        requireLoaded: Boolean = false,
        action: suspend (SettingsState) -> Unit,
    ) {
        var admitted: SettingsState? = null
        mutableState.update { current ->
            admitted = null
            if (current.busy || (requireLoaded && !current.loaded)) {
                current
            } else {
                admitted = current
                current.clearSectionFeedback(section).copy(busy = true)
            }
        }
        val draft = admitted ?: return
        scope.launch {
            try {
                action(draft)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ZephyrLogger.warn("Settings ${section.name.lowercase()} operation failed.", failure)
                val message = failure.message ?: "Settings operation failed."
                mutableState.update { it.withSectionError(section, message) }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    fun close() = scope.cancel()
}

private fun SettingsState.clearSectionFeedback(section: SettingsSection): SettingsState =
    when (section) {
        SettingsSection.Load -> copy(loadError = null)
        SettingsSection.Proxy -> copy(proxyMessage = null, proxyMessageIsError = false)
        SettingsSection.Home -> copy(sdkmanHomeMessage = null, sdkmanHomeMessageIsError = false)
        SettingsSection.Preferences -> copy(portablePreferencesMessage = null, portablePreferencesMessageIsError = false)
    }

private fun SettingsState.withSectionError(
    section: SettingsSection,
    message: String,
): SettingsState =
    when (section) {
        SettingsSection.Load -> copy(loadError = message)
        SettingsSection.Proxy -> copy(proxyMessage = message, proxyMessageIsError = true)
        SettingsSection.Home -> copy(sdkmanHomeMessage = message, sdkmanHomeMessageIsError = true)
        SettingsSection.Preferences -> copy(portablePreferencesMessage = message, portablePreferencesMessageIsError = true)
    }
