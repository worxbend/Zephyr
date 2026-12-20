package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import com.worxbend.zephyr.sdkman.JdkHttpSdkmanApiClient
import com.worxbend.zephyr.sdkman.JvmCandidateMetadataCacheStore
import com.worxbend.zephyr.sdkman.JvmSdkmanRepository
import com.worxbend.zephyr.sdkman.PreferencesProtectedVersionStore
import okio.FileSystem
import okio.Path.Companion.toPath

actual fun createSdkmanRepository(): SdkmanRepository =
    createSdkmanRepository(
        proxyConfigurationService = createDesktopProxyConfigurationService(),
        sdkmanHomeConfigurationService = createDesktopSdkmanHomeConfigurationService(),
    )

fun createSdkmanRepository(
    proxyConfigurationService: DesktopProxyConfigurationService,
    sdkmanHomeConfigurationService: DesktopSdkmanHomeConfigurationService,
): SdkmanRepository =
    createSdkmanRepository(
        proxyEnvironmentProvider = proxyConfigurationService,
        sdkmanHomePathResolver = sdkmanHomeConfigurationService,
    )

fun createSdkmanRepository(
    proxyConfigurationService: ProxyConfigurationService,
    sdkmanHomeConfigurationService: SdkmanHomeConfigurationService,
): SdkmanRepository {
    val proxyEnvironmentProvider =
        requireNotNull(proxyConfigurationService as? ProxyEnvironmentProvider) {
            "JVM SDKMAN repository requires a ProxyConfigurationService implementing ProxyEnvironmentProvider."
        }
    val sdkmanHomePathResolver =
        requireNotNull(sdkmanHomeConfigurationService as? SdkmanHomePathResolver) {
            "JVM SDKMAN repository requires an SdkmanHomeConfigurationService implementing SdkmanHomePathResolver."
        }
    return createSdkmanRepository(
        proxyEnvironmentProvider = proxyEnvironmentProvider,
        sdkmanHomePathResolver = sdkmanHomePathResolver,
    )
}

fun createSdkmanRepository(
    proxyEnvironmentProvider: ProxyEnvironmentProvider,
    sdkmanHomePathResolver: SdkmanHomePathResolver,
): SdkmanRepository {
    val pinnedHome = sdkmanHomePathResolver.resolveHome().toString().toPath()
    return JvmSdkmanRepository(
        fileSystem = FileSystem.SYSTEM,
        sdkmanHomeResolver = { pinnedHome },
        protectedVersionStore = PreferencesProtectedVersionStore(),
        candidateCacheStore = JvmCandidateMetadataCacheStore(),
        apiClient =
            JdkHttpSdkmanApiClient(
                proxyEnvironmentProvider = proxyEnvironmentProvider,
            ),
    )
}

fun createOperationJournalExporter(sdkmanHomePathResolver: SdkmanHomePathResolver): OperationJournalExporter =
    JvmOperationJournalExporter(
        sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver),
    )

fun createDiagnosticsExporter(sdkmanHomePathResolver: SdkmanHomePathResolver): DiagnosticsExporter =
    JvmDiagnosticsExporter(
        sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver),
    )

fun createOperationStore(sdkmanHomePathResolver: SdkmanHomePathResolver): OperationStore =
    JvmOperationStore(
        sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver),
    )

fun createActivityStore(sdkmanHomePathResolver: SdkmanHomePathResolver): ActivityStore =
    JvmActivityStore(
        sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver),
    )

fun configureSensitiveLogPaths(sdkmanHomePathResolver: SdkmanHomePathResolver) {
    registerLogSensitivePathsProvider(sensitiveExportPathsProvider(sdkmanHomePathResolver))
}
