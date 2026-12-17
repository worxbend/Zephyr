package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import com.worxbend.zephyr.sdkman.ApacheCommonsSdkmanCommandRunner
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
): SdkmanRepository =
    JvmSdkmanRepository(
        fileSystem = FileSystem.SYSTEM,
        sdkmanHomeResolver = { sdkmanHomePathResolver.resolveHome().toString().toPath() },
        protectedVersionStore = PreferencesProtectedVersionStore(),
        candidateCacheStore = JvmCandidateMetadataCacheStore(),
        commandRunnerFactory = { home ->
            ApacheCommonsSdkmanCommandRunner(
                sdkmanHome = home,
                proxyEnvironment = proxyEnvironmentProvider::environment,
                proxyEnvironmentAsync = proxyEnvironmentProvider::environmentAsync,
            )
        },
    )

fun createOperationJournalExporter(sdkmanHomePathResolver: SdkmanHomePathResolver): OperationJournalExporter =
    JvmOperationJournalExporter(
        sensitivePaths = { defaultSensitiveExportPaths(sdkmanHomePathResolver) },
    )

fun createDiagnosticsExporter(sdkmanHomePathResolver: SdkmanHomePathResolver): DiagnosticsExporter =
    JvmDiagnosticsExporter(
        sensitivePaths = { defaultSensitiveExportPaths(sdkmanHomePathResolver) },
    )

fun createOperationStore(sdkmanHomePathResolver: SdkmanHomePathResolver): OperationStore =
    JvmOperationStore(
        sensitivePaths = { defaultSensitiveExportPaths(sdkmanHomePathResolver) },
    )

fun createActivityStore(sdkmanHomePathResolver: SdkmanHomePathResolver): ActivityStore =
    JvmActivityStore(
        sensitivePaths = { defaultSensitiveExportPaths(sdkmanHomePathResolver) },
    )

fun configureSensitiveLogPaths(sdkmanHomePathResolver: SdkmanHomePathResolver) {
    registerLogSensitivePathsProvider { defaultSensitiveExportPaths(sdkmanHomePathResolver) }
}
