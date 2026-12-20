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
import kotlinx.coroutines.CompletableDeferred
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
    fun choosingHomeAfterFailedLoadIsBusyButNotLoadingAndKeepsLoadError() =
        runTest {
            val ports = MemoryRouteServices()
            ports.proxyLoad = { error("Keyring unavailable") }
            val homeGate = CompletableDeferred<SdkmanHomeSelectionResult>()
            ports.chooseHome = { homeGate.await() }
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            assertTrue(presenter.state.value.loading)
            runCurrent()
            assertFalse(presenter.state.value.loading)
            assertFalse(presenter.state.value.busy)
            assertEquals("Keyring unavailable", presenter.state.value.loadError)

            presenter.chooseHome()
            runCurrent()

            assertTrue(presenter.state.value.busy)
            assertFalse(presenter.state.value.loading)
            assertFalse(presenter.state.value.loaded)
            assertEquals("Keyring unavailable", presenter.state.value.loadError)

            homeGate.complete(SdkmanHomeSelectionResult(success = true, path = "/gated-home", message = "Selected"))
            runCurrent()

            assertFalse(presenter.state.value.busy)
            assertFalse(presenter.state.value.loading)
            assertEquals("/gated-home", presenter.state.value.customSdkmanHome)
            assertEquals("Keyring unavailable", presenter.state.value.loadError)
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
            assertFalse(presenter.state.value.loading)

            presenter.load()
            presenter.chooseHome()
            assertFalse(presenter.state.value.busy)
        }

    @Test
    fun postCancellationEnsureActivePreventsStateMutationAndProxyReload() =
        runTest {
            val ports = MemoryRouteServices()
            var proxyLoads = 0
            var savePresenter: SettingsPresenter? = null
            val saveProxyService =
                object : ProxyConfigurationService by ports.proxy {
                    override suspend fun load(): ProxyConfiguration {
                        proxyLoads++
                        return ports.configuration
                    }

                    override suspend fun save(
                        configuration: ProxyConfiguration,
                        newPassword: String?,
                    ): ProxySaveResult {
                        savePresenter?.close()
                        return ProxySaveResult(success = true, message = "Saved")
                    }

                    override suspend fun clearPassword(): ProxySaveResult {
                        savePresenter?.close()
                        return ProxySaveResult(success = true, message = "Cleared")
                    }
                }
            savePresenter = SettingsPresenter(saveProxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            assertEquals(1, proxyLoads)
            savePresenter.saveProxy("secret")
            runCurrent()
            assertEquals(1, proxyLoads)
            assertEquals(null, savePresenter.state.value.proxyMessage)
            assertFalse(savePresenter.state.value.busy)

            var clearPresenter: SettingsPresenter? = null
            var clearLoads = 0
            val clearProxyService =
                object : ProxyConfigurationService by ports.proxy {
                    override suspend fun load(): ProxyConfiguration {
                        clearLoads++
                        return ports.configuration
                    }

                    override suspend fun clearPassword(): ProxySaveResult {
                        clearPresenter?.close()
                        return ProxySaveResult(success = true, message = "Cleared")
                    }
                }
            clearPresenter = SettingsPresenter(clearProxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            assertEquals(1, clearLoads)
            clearPresenter.clearPassword()
            runCurrent()
            assertEquals(1, clearLoads)
            assertEquals(null, clearPresenter.state.value.proxyMessage)
            assertFalse(clearPresenter.state.value.busy)

            var chooseHomePresenter: SettingsPresenter? = null
            val chooseHomeService =
                object : SdkmanHomeConfigurationService by ports.sdkmanHome {
                    override suspend fun chooseAndSave(): SdkmanHomeSelectionResult {
                        chooseHomePresenter?.close()
                        return SdkmanHomeSelectionResult(success = true, path = "/tmp/new-home", message = "Updated")
                    }
                }
            chooseHomePresenter = SettingsPresenter(ports.proxy, chooseHomeService, ports.preferences, backgroundScope)
            runCurrent()
            chooseHomePresenter.chooseHome()
            runCurrent()
            assertEquals("memory-home", chooseHomePresenter.state.value.customSdkmanHome)
            assertEquals(null, chooseHomePresenter.state.value.sdkmanHomeMessage)
            assertFalse(chooseHomePresenter.state.value.busy)

            var clearHomePresenter: SettingsPresenter? = null
            val clearHomeService =
                object : SdkmanHomeConfigurationService by ports.sdkmanHome {
                    override suspend fun clear(): SdkmanHomeSelectionResult {
                        clearHomePresenter?.close()
                        return SdkmanHomeSelectionResult(success = true, path = null, message = "Cleared")
                    }
                }
            clearHomePresenter = SettingsPresenter(ports.proxy, clearHomeService, ports.preferences, backgroundScope)
            runCurrent()
            clearHomePresenter.clearHome()
            runCurrent()
            assertEquals("memory-home", clearHomePresenter.state.value.customSdkmanHome)
            assertEquals(null, clearHomePresenter.state.value.sdkmanHomeMessage)
            assertFalse(clearHomePresenter.state.value.busy)

            var exportPresenter: SettingsPresenter? = null
            val exportPreferencesService =
                object : PortablePreferencesService by ports.preferences {
                    override suspend fun chooseAndWrite(preferences: PortablePreferences): String {
                        exportPresenter?.close()
                        return "prefs.json"
                    }
                }
            exportPresenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, exportPreferencesService, backgroundScope)
            runCurrent()
            exportPresenter.exportPreferences(AppSettings())
            runCurrent()
            assertEquals(null, exportPresenter.state.value.portablePreferencesMessage)
            assertFalse(exportPresenter.state.value.busy)
        }

    @Test
    fun blankExceptionMessageFallsBackToDefaultSettingsError() =
        runTest {
            val ports = MemoryRouteServices()
            ports.proxyLoad = { throw IllegalStateException("   ") }
            val presenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()

            assertEquals("Settings operation failed.", presenter.state.value.loadError)
            presenter.close()
        }

    @Test
    fun autoLoadFalseDefersServiceReadsUntilExplicitLoad() =
        runTest {
            val ports = MemoryRouteServices()
            var homeReads = 0
            val homeService =
                object : SdkmanHomeConfigurationService by ports.sdkmanHome {
                    override suspend fun configuredPath(): String? {
                        homeReads++
                        return ports.sdkmanHome.configuredPath()
                    }
                }
            val presenter =
                SettingsPresenter(
                    ports.proxy,
                    homeService,
                    ports.preferences,
                    backgroundScope,
                    autoLoad = false,
                )

            assertFalse(presenter.state.value.loaded)
            assertFalse(presenter.state.value.loading)
            assertFalse(presenter.state.value.busy)
            runCurrent()
            assertEquals(0, ports.proxyLoadCount)
            assertEquals(0, homeReads)
            assertFalse(presenter.state.value.loaded)

            presenter.load()
            assertTrue(presenter.state.value.loading)
            assertTrue(presenter.state.value.busy)
            runCurrent()

            assertEquals(1, ports.proxyLoadCount)
            assertEquals(1, homeReads)
            assertTrue(presenter.state.value.loaded)
            assertFalse(presenter.state.value.loading)
            assertFalse(presenter.state.value.busy)
            assertEquals("memory-home", presenter.state.value.customSdkmanHome)
            presenter.close()
        }

    @Test
    fun cancelledLoadAndReloadProxyThrowingNonCancellationExceptionPublishNoFailureState() =
        runTest {
            val ports = MemoryRouteServices()
            var loadPresenter: SettingsPresenter? = null
            ports.proxyLoad = {
                loadPresenter?.close()
                throw IllegalStateException("Keyring socket closed")
            }
            loadPresenter = SettingsPresenter(ports.proxy, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            assertFalse(loadPresenter.state.value.busy)
            assertFalse(loadPresenter.state.value.loading)
            assertFalse(loadPresenter.state.value.loaded)
            assertEquals(null, loadPresenter.state.value.loadError)

            var reloadPresenter: SettingsPresenter? = null
            var loadCount = 0
            val proxyService =
                object : ProxyConfigurationService {
                    override suspend fun load(): ProxyConfiguration {
                        loadCount++
                        if (loadCount == 1) {
                            return ProxyConfiguration(
                                enabled = true,
                                host = "proxy.example",
                                port = 8080,
                                hasStoredPassword = true,
                                credentialStatus = ProxyCredentialStatus.Found,
                            )
                        }
                        reloadPresenter?.close()
                        throw IllegalStateException("Reload aborted after close")
                    }

                    override suspend fun save(
                        configuration: ProxyConfiguration,
                        newPassword: String?,
                    ) = ProxySaveResult(success = true, message = "Proxy settings saved.")

                    override suspend fun clearPassword() = ProxySaveResult(success = true, message = "Password cleared.")
                }
            reloadPresenter = SettingsPresenter(proxyService, ports.sdkmanHome, ports.preferences, backgroundScope)
            runCurrent()
            reloadPresenter.saveProxy("secret")
            runCurrent()

            assertFalse(reloadPresenter.state.value.busy)
            assertEquals("Proxy settings saved.", reloadPresenter.state.value.proxyMessage)
            assertFalse(reloadPresenter.state.value.proxyMessageIsError)
            assertTrue(reloadPresenter.state.value.proxy.hasStoredPassword)
            assertEquals(ProxyCredentialStatus.Found, reloadPresenter.state.value.proxy.credentialStatus)
        }
}
