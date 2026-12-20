package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.OperationJournalEntry
import com.worxbend.zephyr.storage.AtomicDocumentStore
import com.worxbend.zephyr.storage.resolveXdgDirectory
import com.worxbend.zephyr.storage.runInterruptibleStorageIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.CharacterCodingException
import java.nio.file.Path

/**
 * Every save revalidates the original first. Environmental I/O errors (permissions, interrupts, device
 * failures) are retried on the next call; content or structure failures poison this instance so an empty
 * caller fallback cannot erase evidence. Callers must not save after a failed load.
 */
internal class JvmOperationStore(
    destination: Path = defaultOperationStorePath(),
    private val sensitivePaths: () -> List<String> = ::defaultSensitiveExportPaths,
    private val retentionLimit: Int = DEFAULT_OPERATION_RETENTION,
    private val readDocument: (() -> String?)? = null,
) : OperationStore {
    private val document = AtomicDocumentStore(destination)
    private val mutex = Mutex()
    private var blocked: OperationLedgerLoadException? = null

    init {
        require(retentionLimit > 0)
    }

    override suspend fun load(): List<OperationJournalEntry> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runInterruptibleStorageIo {
                    checkReadable().sortedByDescending(OperationJournalEntry::startedAtEpochMillis).take(retentionLimit)
                }
            }
        }

    override suspend fun save(entries: List<OperationJournalEntry>) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                // Interrupting the blocking work is safe: replacement is temp-file-then-atomic-move.
                runInterruptibleStorageIo {
                    // Revalidate even if load was not called or the file changed after successful hydration.
                    checkReadable()
                    val retained = entries.sortedByDescending(OperationJournalEntry::startedAtEpochMillis).take(retentionLimit)
                    document.replace(OperationLedgerCodec.encode(retained, sensitivePaths()))
                }
            }
        }

    private fun checkReadable(): List<OperationJournalEntry> {
        blocked?.let { throw it }
        val content =
            try {
                readDocument?.invoke() ?: document.read()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (interrupted: ClosedByInterruptException) {
                throw interrupted
            } catch (malformed: CharacterCodingException) {
                throw poison(UnreadableOperationLedgerException(malformed))
            } catch (environmental: IOException) {
                throw UnreadableOperationLedgerException(environmental)
            } catch (failure: Exception) {
                throw poison(UnreadableOperationLedgerException(failure))
            }
        return try {
            content?.let(OperationLedgerCodec::decode).orEmpty()
        } catch (failure: OperationLedgerLoadException) {
            throw poison(failure)
        }
    }

    private fun poison(failure: OperationLedgerLoadException): OperationLedgerLoadException {
        blocked = failure
        return failure
    }
}

actual fun createOperationStore(): OperationStore = JvmOperationStore()

internal fun defaultOperationStorePath(
    xdgStateHome: String? = System.getenv("XDG_STATE_HOME"),
    userHome: String = System.getProperty("user.home"),
): Path {
    val stateHome = resolveXdgDirectory(xdgStateHome, Path.of(userHome, ".local", "state"))
    // Keep the old filename so unreadable V1 evidence is not silently bypassed.
    return stateHome.resolve("zephyr").resolve("task-center-v1.ledger")
}

private const val DEFAULT_OPERATION_RETENTION = 250
