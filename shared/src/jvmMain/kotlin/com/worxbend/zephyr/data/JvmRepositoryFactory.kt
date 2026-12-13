package com.worxbend.zephyr.data

import com.worxbend.zephyr.sdkman.ApacheCommonsSdkmanCommandRunner
import com.worxbend.zephyr.sdkman.JvmCandidateMetadataCacheStore
import com.worxbend.zephyr.sdkman.JvmSdkmanRepository
import com.worxbend.zephyr.sdkman.PreferencesProtectedVersionStore
import okio.FileSystem
import okio.Path.Companion.toPath

actual fun createSdkmanRepository(): SdkmanRepository =
    createSdkmanRepository(
        proxyConfigurationService = createProxyConfigurationService(),
        sdkmanHomeConfigurationService = createSdkmanHomeConfigurationService(),
    )

fun createSdkmanRepository(
    proxyConfigurationService: ProxyConfigurationService,
    sdkmanHomeConfigurationService: SdkmanHomeConfigurationService,
): SdkmanRepository {
    val jvmProxy =
        requireNotNull(proxyConfigurationService as? JvmProxyConfigurationService) {
            "JVM SDKMAN repository requires a JVM proxy configuration service created by createProxyConfigurationService()."
        }
    val jvmSdkmanHome =
        requireNotNull(sdkmanHomeConfigurationService as? JvmSdkmanHomeConfigurationService) {
            "JVM SDKMAN repository requires a JVM SDKMAN home configuration service created by createSdkmanHomeConfigurationService()."
        }
    return JvmSdkmanRepository(
        fileSystem = FileSystem.SYSTEM,
        sdkmanHomeResolver = { jvmSdkmanHome.resolveHome().toString().toPath() },
        protectedVersionStore = PreferencesProtectedVersionStore(),
        candidateCacheStore = JvmCandidateMetadataCacheStore(),
        commandRunnerFactory = { home -> ApacheCommonsSdkmanCommandRunner(home, jvmProxy::environment) },
    )
}
