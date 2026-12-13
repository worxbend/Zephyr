package com.worxbend.zephyr.features.settings

import com.worxbend.zephyr.MemoryRouteServices
import com.worxbend.zephyr.data.PortablePreferencesService
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.ProxyConfigurationService
import com.worxbend.zephyr.data.ProxyCredentialStatus
import com.worxbend.zephyr.data.ProxySaveResult
import com.worxbend.zephyr.data.SdkmanHomeConfigurationService
import com.worxbend.zephyr.data.SdkmanHomeSelectionResult
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.PortablePreferences
import com.worxbend.zephyr.settings.ThemePreference
import com.worxbend.zephyr.settings.portablePreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPresenterTest {
    @Test
    fun loadFailurePopulatesLoadErrorBlocksClearPasswordAndClearsOnRetry() =
        runTest {
            val ports = MemoryRouteServices()
            var clearPasswordCalls = 0
            var failLoad = true
            val proxyService =
                object : ProxyConfigurationService {
                    override suspend fun load(): ProxyConfiguration {
                        if (failLoad) error("Keyring unavailable")
                        return ports.configuration
                    }

                    override suspend fun save(
                        configuration: ProxyConfiguration,
                        newPassword: String?,
                    ): ProxySaveResult = ports.proxy.save(configuration, newPassword)

                    override suspend fun clearPassword(): ProxySaveResult {
                        clearPasswordCalls++
                        return ports.proxy.clearPassword()
                    }
                }
            val presenter = SettingsPresenter(proxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()

            assertFalse(presenter.state.value.loaded)
            assertEquals("Keyring unavailable", presenter.state.value.loadError)
            assertEquals(null, presenter.state.value.proxyMessage)

            presenter.clearPassword()
            runCurrent()
            assertEquals(0, clearPasswordCalls)

            failLoad = false
            presenter.load()
            assertEquals(null, presenter.state.value.loadError)
            runCurrent()

            assertTrue(presenter.state.value.loaded)
            assertEquals(null, presenter.state.value.loadError)

            presenter.clearPassword()
            runCurrent()
            assertEquals(1, clearPasswordCalls)
            assertEquals("Password cleared in memory", presenter.state.value.proxyMessage)
            assertFalse(presenter.state.value.proxyMessageIsError)
            presenter.close()
        }

    @Test
    fun sectionErrorsSetIndicatorsAndClearBeforeNextAttempt() =
        runTest {
            val ports = MemoryRouteServices()
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()

            presenter.clearHome()
            runCurrent()
            assertEquals("Clear failed", presenter.state.value.sdkmanHomeMessage)
            assertTrue(presenter.state.value.sdkmanHomeMessageIsError)

            ports.clearHomeResult = SdkmanHomeSelectionResult(true, message = "Home reset")
            presenter.clearHome()
            assertEquals(null, presenter.state.value.sdkmanHomeMessage)
            assertFalse(presenter.state.value.sdkmanHomeMessageIsError)
            runCurrent()

            assertEquals("Home reset", presenter.state.value.sdkmanHomeMessage)
            assertFalse(presenter.state.value.sdkmanHomeMessageIsError)
            assertEquals(null, presenter.state.value.customSdkmanHome)
            presenter.close()
        }

    @Test
    fun reloadProxyFailureAfterPartialSavePreservesRecoveryWarning() =
        runTest {
            val ports = MemoryRouteServices()
            var loadCalls = 0
            val recoveryWarning = "Proxy settings saved, but keyring update requires recovery."
            val proxyService =
                object : ProxyConfigurationService {
                    override suspend fun load(): ProxyConfiguration {
                        loadCalls++
                        if (loadCalls > 1) error("Keyring still locked")
                        return ports.configuration
                    }

                    override suspend fun save(
                        configuration: ProxyConfiguration,
                        newPassword: String?,
                    ) = ProxySaveResult(
                        success = false,
                        message = recoveryWarning,
                        settingsSaved = true,
                        recoveryRequired = true,
                    )

                    override suspend fun clearPassword() =
                        ProxySaveResult(
                            success = false,
                            message = "Password clear requires keyring recovery.",
                            settingsSaved = false,
                            recoveryRequired = true,
                        )
                }
            val presenter = SettingsPresenter(proxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()

            presenter.saveProxy("secret")
            runCurrent()
            assertEquals(recoveryWarning, presenter.state.value.proxyMessage)
            assertTrue(presenter.state.value.proxyMessageIsError)

            presenter.clearPassword()
            runCurrent()
            assertEquals("Password clear requires keyring recovery.", presenter.state.value.proxyMessage)
            assertTrue(presenter.state.value.proxyMessageIsError)
            assertEquals(ProxyCredentialStatus.Failed, presenter.state.value.proxy.credentialStatus)
            assertFalse(presenter.state.value.proxy.hasStoredPassword)
            presenter.close()
        }

    @Test
    fun reloadProxyFailureAfterSuccessSurfacesErrorAndClearsStaleCredentialStatus() =
        runTest {
            val ports = MemoryRouteServices()
            var loadCalls = 0
            val proxyService =
                object : ProxyConfigurationService {
                    override suspend fun load(): ProxyConfiguration {
                        loadCalls++
                        if (loadCalls > 1) error("Keyring locked")
                        return ProxyConfiguration(
                            enabled = true,
                            host = "proxy.example",
                            port = 8080,
                            hasStoredPassword = true,
                            credentialStatus = ProxyCredentialStatus.Found,
                        )
                    }

                    override suspend fun save(
                        configuration: ProxyConfiguration,
                        newPassword: String?,
                    ) = ProxySaveResult(success = true, message = "Proxy settings saved.")

                    override suspend fun clearPassword() = ProxySaveResult(success = true, message = "Password cleared.")
                }
            val presenter = SettingsPresenter(proxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            assertTrue(presenter.state.value.proxy.hasStoredPassword)
            assertEquals(ProxyCredentialStatus.Found, presenter.state.value.proxy.credentialStatus)

            presenter.saveProxy("secret")
            runCurrent()

            assertTrue(presenter.state.value.proxyMessageIsError)
            val message = assertNotNull(presenter.state.value.proxyMessage)
            assertTrue(message.contains("Keyring locked"), message)
            assertFalse(presenter.state.value.proxy.hasStoredPassword)
            assertEquals(ProxyCredentialStatus.Failed, presenter.state.value.proxy.credentialStatus)
            assertFalse(presenter.state.value.busy)
            presenter.close()
        }

    @Test
    fun importPreferencesDoesNotMutateSettingsWhenClosedBeforeChooseReturns() =
        runTest {
            val ports = MemoryRouteServices()
            var presenter: SettingsPresenter? = null
            val preferences =
                object : PortablePreferencesService by ports.preferences {
                    override suspend fun chooseAndRead(): PortablePreferences? {
                        presenter?.close()
                        return AppSettings(themePreference = ThemePreference.Dark).portablePreferences()
                    }
                }
            presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, preferences, backgroundScope)
            runCurrent()

            var settingsMutated = false
            presenter.importPreferences { _ ->
                settingsMutated = true
            }
            runCurrent()

            assertFalse(settingsMutated)
            assertFalse(presenter.state.value.busy)
            assertEquals(null, presenter.state.value.portablePreferencesMessage)
        }

    @Test
    fun loadDoesNotReadSdkmanHomeWhenClosedDuringProxyLoad() =
        runTest {
            val ports = MemoryRouteServices()
            var presenter: SettingsPresenter? = null
            var homeReads = 0
            val proxyService =
                object : ProxyConfigurationService by ports.proxy {
                    override suspend fun load(): ProxyConfiguration {
                        presenter?.close()
                        return ports.configuration
                    }
                }
            val homeService =
                object : SdkmanHomeConfigurationService by ports.sdkmanHome {
                    override suspend fun configuredPath(): String? {
                        homeReads++
                        return ports.sdkmanHome.configuredPath()
                    }
                }
            presenter = SettingsPresenter(proxyService, homeService, ports.preferences, backgroundScope)
            runCurrent()

            assertEquals(0, homeReads)
            assertFalse(presenter.state.value.loaded)
            assertFalse(presenter.state.value.busy)
        }

    @Test
    fun preDispatchCancellationClearsBusyFlagAndClosedPresenterRejectsWork() =
        runTest {
            val ports = MemoryRouteServices()
            var proxyLoads = 0
            ports.proxyLoad = {
                proxyLoads++
                ports.configuration
            }
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            assertTrue(presenter.state.value.busy)

            presenter.close()
            runCurrent()
            assertEquals(0, proxyLoads)
            assertFalse(presenter.state.value.busy)

            presenter.load()
            presenter.chooseHome()
            assertFalse(presenter.state.value.busy)
        }
}
