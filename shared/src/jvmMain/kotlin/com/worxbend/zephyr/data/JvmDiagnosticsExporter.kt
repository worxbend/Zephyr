package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.DiagnosticsSnapshot
import com.worxbend.zephyr.domain.SupportBundleExportResult
import com.worxbend.zephyr.domain.ZEPHYR_VERSION
import com.worxbend.zephyr.storage.runInterruptibleStorageIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class JvmDiagnosticsExporter(
    private val outputDirectory: () -> Path = ::defaultDiagnosticsDirectory,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sensitivePaths: () -> List<String> = ::defaultDiagnosticsSensitivePaths,
    private val writeFile: (Path, String) -> Unit = ::createNewUtf8ExportFile,
) : DiagnosticsExporter {
    override suspend fun export(snapshot: DiagnosticsSnapshot): SupportBundleExportResult =
        withContext(Dispatchers.IO) {
            val timestamp = FILE_TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault()))
            val content =
                SensitiveTextRedactor(sensitivePaths() + listOfNotNull(snapshot.sdkmanStatus.home))
                    .redact(snapshot.toSupportText())
            val destination =
                runInterruptibleStorageIo {
                    val directory = outputDirectory().toAbsolutePath().normalize()
                    Files.createDirectories(directory)
                    writeUniqueExportFile(
                        directory = directory,
                        stem = "zephyr-support-$timestamp",
                        extension = ".txt",
                        content = content,
                        writeFile = writeFile,
                    )
                }
            SupportBundleExportResult(destination.toString())
        }
}

actual fun createDiagnosticsExporter(): DiagnosticsExporter = JvmDiagnosticsExporter()

private fun DiagnosticsSnapshot.toSupportText(): String =
    buildString {
        appendLine("Zephyr Support Bundle")
        appendLine("=====================")
        appendLine("Generated: ${formatLocalTimestamp(generatedAtEpochMillis)}")
        appendLine("Zephyr: $ZEPHYR_VERSION")
        appendLine("OS: ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
        appendLine("Java: ${System.getProperty("java.version")}")
        appendLine()
        appendLine("SDKMAN")
        appendLine("------")
        appendLine("Installed: ${sdkmanStatus.isInstalled}")
        appendLine("Version: ${sdkmanStatus.cliVersion ?: "unknown"}")
        appendLine("Home: <redacted-path>")
        appendLine("Connectivity: ${connectivityStatus.state.label}")
        connectivityStatus.diagnostic?.let { diagnostic ->
            appendLine("Connectivity route: ${diagnostic.route.label}")
            appendLine("Connectivity outcome: ${diagnostic.outcome.label}")
            appendLine("Connectivity latency: ${diagnostic.latencyMillis} ms")
            appendLine("Connectivity checked: ${formatLocalTimestamp(diagnostic.checkedAtEpochMillis)}")
        }
        appendLine("Installed candidates: $installedCandidates")
        appendLine("Installed versions: $installedVersions")
        appendLine("Local-only versions: $localOnlyVersions")
        appendLine("Protected versions: $protectedVersions")
        appendLine()
        appendLine("Integrity")
        appendLine("---------")
        integrityChecks.forEach { check ->
            appendLine("${check.status.label} | ${check.title} | ${check.detail}")
        }
        appendLine()
        appendLine("Session operations")
        appendLine("------------------")
        if (journal.isEmpty()) {
            appendLine("No confirmed operations in this session.")
        } else {
            journal.forEach { entry ->
                appendLine(
                    "${formatLocalTimestamp(entry.startedAtEpochMillis)} | ${entry.status.label} | " +
                        "${entry.transaction.title.removeSuffix("?")} | ${entry.outcome ?: "no outcome"}",
                )
            }
        }
    }

private fun defaultDiagnosticsDirectory(): Path {
    val home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
    val downloads = home.resolve("Downloads")
    return if (Files.isDirectory(downloads)) downloads else home
}

private fun defaultDiagnosticsSensitivePaths(): List<String> = defaultSensitiveExportPaths()

private val FILE_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
