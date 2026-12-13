package com.worxbend.zephyr.features.settings

import com.worxbend.zephyr.MemoryRouteServices
import com.worxbend.zephyr.data.ProxyConfiguration
import com.worxbend.zephyr.data.ProxyConfigurationService
import com.worxbend.zephyr.data.ProxySaveResult
import com.worxbend.zephyr.data.SdkmanHomeSelectionResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
            presenter.close()
        }
}
