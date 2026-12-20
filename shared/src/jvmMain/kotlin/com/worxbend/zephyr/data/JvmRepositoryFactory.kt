package com.worxbend.zephyr.data

import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import com.worxbend.zephyr.sdkman.JdkHttpSdkmanApiClient
import com.worxbend.zephyr.sdkman.JvmCandidateMetadataCacheStore
import com.worxbend.zephyr.sdkman.JvmSdkmanRepository
import com.worxbend.zephyr.sdkman.PreferencesProtectedVersionStore
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Path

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
    val pinnedHome =
        sdkmanHomePathResolver
            .resolveHome()
            .toAbsolutePath()
            .normalize()
            .toString()
            .toPath(normalize = true)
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
    createOperationJournalExporter(sdkmanHomePathResolver = sdkmanHomePathResolver, outputDirectory = null)

internal fun createOperationJournalExporter(
    sdkmanHomePathResolver: SdkmanHomePathResolver,
    outputDirectory: (() -> Path)?,
): OperationJournalExporter {
    val sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver)
    return if (outputDirectory != null) {
        JvmOperationJournalExporter(outputDirectory = outputDirectory, sensitivePaths = sensitivePaths)
    } else {
        JvmOperationJournalExporter(sensitivePaths = sensitivePaths)
    }
}

fun createDiagnosticsExporter(sdkmanHomePathResolver: SdkmanHomePathResolver): DiagnosticsExporter =
    createDiagnosticsExporter(sdkmanHomePathResolver = sdkmanHomePathResolver, outputDirectory = null)

internal fun createDiagnosticsExporter(
    sdkmanHomePathResolver: SdkmanHomePathResolver,
    outputDirectory: (() -> Path)?,
): DiagnosticsExporter {
    val sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver)
    return if (outputDirectory != null) {
        JvmDiagnosticsExporter(outputDirectory = outputDirectory, sensitivePaths = sensitivePaths)
    } else {
        JvmDiagnosticsExporter(sensitivePaths = sensitivePaths)
    }
}

fun createOperationStore(sdkmanHomePathResolver: SdkmanHomePathResolver): OperationStore =
    createOperationStore(sdkmanHomePathResolver = sdkmanHomePathResolver, destination = null)

internal fun createOperationStore(
    sdkmanHomePathResolver: SdkmanHomePathResolver,
    destination: Path?,
): OperationStore {
    val sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver)
    return if (destination != null) {
        JvmOperationStore(destination = destination, sensitivePaths = sensitivePaths)
    } else {
        JvmOperationStore(sensitivePaths = sensitivePaths)
    }
}

fun createActivityStore(sdkmanHomePathResolver: SdkmanHomePathResolver): ActivityStore =
    createActivityStore(sdkmanHomePathResolver = sdkmanHomePathResolver, destination = null)

internal fun createActivityStore(
    sdkmanHomePathResolver: SdkmanHomePathResolver,
    destination: Path?,
): ActivityStore {
    val sensitivePaths = sensitiveExportPathsProvider(sdkmanHomePathResolver)
    return if (destination != null) {
        JvmActivityStore(destination = destination, sensitivePaths = sensitivePaths)
    } else {
        JvmActivityStore(sensitivePaths = sensitivePaths)
    }
}

fun configureSensitiveLogPaths(sdkmanHomePathResolver: SdkmanHomePathResolver) {
    registerLogSensitivePathsProvider(sensitiveExportPathsProvider(sdkmanHomePathResolver))
}
