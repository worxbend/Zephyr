package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivityEvent
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.storage.AtomicDocumentStore
import com.worxbend.zephyr.storage.resolveXdgDirectory
import com.worxbend.zephyr.storage.runInterruptibleStorageIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Base64

/**
 * Same failure rule as [JvmOperationStore]: environmental I/O errors are retried on the next call, while
 * content or structure failures poison this instance so an empty caller fallback cannot erase evidence.
 */
internal class JvmActivityStore(
    destination: Path = defaultActivityStorePath(),
    private val sensitivePaths: () -> List<String> = ::defaultSensitiveExportPaths,
    private val retentionLimit: Int = DEFAULT_ACTIVITY_RETENTION,
    private val readDocument: (() -> String?)? = null,
) : ActivityStore {
    private val document = AtomicDocumentStore(destination)
    private val mutex = Mutex()
    private var blocked: Exception? = null

    init {
        require(retentionLimit > 0)
    }

    override suspend fun load(): List<ActivityEvent> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runInterruptibleStorageIo {
                    checkReadable()
                        .sortedByDescending(ActivityEvent::timestampEpochMillis)
                        .take(retentionLimit)
                }
            }
        }

    override suspend fun save(events: List<ActivityEvent>) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                // Interrupting the blocking work is safe: replacement is temp-file-then-atomic-move.
                runInterruptibleStorageIo {
                    // Revalidate even if load was not called or the file changed after successful hydration.
                    // A content failure poisons this instance so an empty caller fallback cannot overwrite evidence.
                    checkReadable()
                    val retained =
                        events
                            .sortedByDescending(ActivityEvent::timestampEpochMillis)
                            .take(retentionLimit)
                    document.replace(renderActivityLedger(retained, sensitivePaths()))
                }
            }
        }

    private fun checkReadable(): List<ActivityEvent> {
        blocked?.let { throw it }
        val content =
            try {
                readDocument?.invoke() ?: document.read()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (interrupted: ClosedByInterruptException) {
                throw interrupted
            } catch (malformed: CharacterCodingException) {
                throw poison(malformed)
            } catch (environmental: IOException) {
                throw environmental
            } catch (failure: Exception) {
                throw poison(failure)
            }
        return try {
            content?.let(::parseActivityLedger).orEmpty()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw poison(failure)
        }
    }

    private fun poison(failure: Exception): Exception {
        blocked = failure
        return failure
    }
}

actual fun createActivityStore(): ActivityStore = JvmActivityStore()

internal fun renderActivityLedger(
    events: List<ActivityEvent>,
    sensitivePaths: List<String> = emptyList(),
): String =
    buildString {
        appendLine("$ACTIVITY_LEDGER_MAGIC\t$ACTIVITY_LEDGER_VERSION")
        val redactor = SensitiveTextRedactor(sensitivePaths)
        val seenIds = HashSet<Long>(events.size)
        events.forEach { event ->
            require(event.id >= 0) { "Activity event id must be non-negative." }
            require(seenIds.add(event.id)) { "Duplicate activity event id." }
            require(event.timestampEpochMillis >= 0) { "Activity event timestamp must be non-negative." }
            val message =
                redactor
                    .redact(event.message)
                    .trim()
                    .take(MAX_PERSISTED_ACTIVITY_MESSAGE_LENGTH)
                    .trimEnd()
            require(message.isNotEmpty()) { "Activity event message must not be blank." }
            appendLine(
                listOf(
                    event.id.toString(),
                    event.timestampEpochMillis.toString(),
                    event.severity.name,
                    event.acknowledged.toString(),
                    event.action?.name.orEmpty(),
                    encodeActivityField(message),
                ).joinToString("\t"),
            )
        }
    }

internal fun parseActivityLedger(content: String): List<ActivityEvent> {
    require(content.endsWith('\n')) { "Truncated activity-center ledger." }
    val lines = content.dropLast(1).split('\n')
    require(lines.firstOrNull() == "$ACTIVITY_LEDGER_MAGIC\t$ACTIVITY_LEDGER_VERSION") {
        "Unsupported activity-center ledger."
    }
    val seenIds = HashSet<Long>(lines.size - 1)
    return lines.drop(1).map { line ->
        val fields = line.split('\t')
        require(fields.size == 6) { "Malformed activity-center ledger row." }
        val id = fields[0].toLongOrNull()
        require(id != null && id >= 0) { "Malformed activity event id." }
        require(seenIds.add(id)) { "Duplicate activity event id." }
        val timestamp = fields[1].toLongOrNull()
        require(timestamp != null && timestamp >= 0) { "Malformed activity event timestamp." }
        val severity = ActivitySeverity.valueOf(fields[2])
        val acknowledged = fields[3].toBooleanStrict()
        val action = fields[4].takeIf(String::isNotEmpty)?.let(ActivityAction::valueOf)
        val message = decodeActivityField(fields[5]).trim()
        require(message.isNotEmpty()) { "Activity event message must not be blank." }
        ActivityEvent(
            id = id,
            timestampEpochMillis = timestamp,
            severity = severity,
            acknowledged = acknowledged,
            action = action,
            message = message,
        )
    }
}

private fun encodeActivityField(value: String): String = ACTIVITY_FIELD_ENCODER.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

private fun decodeActivityField(value: String): String {
    val bytes = ACTIVITY_FIELD_DECODER.decode(value)
    require(ACTIVITY_FIELD_ENCODER.encodeToString(bytes) == value) { "Noncanonical activity field encoding." }
    return try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: CharacterCodingException) {
        throw IllegalArgumentException("Malformed UTF-8 in activity field.", failure)
    }
}

internal fun defaultActivityStorePath(
    xdgStateHome: String? = System.getenv("XDG_STATE_HOME"),
    userHome: String = System.getProperty("user.home"),
): Path {
    val stateHome = resolveXdgDirectory(xdgStateHome, Path.of(userHome, ".local", "state"))
    return stateHome.resolve("zephyr").resolve("activity-center-v1.ledger")
}

private val ACTIVITY_FIELD_ENCODER = Base64.getUrlEncoder().withoutPadding()
private val ACTIVITY_FIELD_DECODER = Base64.getUrlDecoder()
private const val ACTIVITY_LEDGER_MAGIC = "ZEPHYR_ACTIVITY_CENTER"
private const val ACTIVITY_LEDGER_VERSION = 1
private const val DEFAULT_ACTIVITY_RETENTION = 100
private const val MAX_PERSISTED_ACTIVITY_MESSAGE_LENGTH = 1_000
