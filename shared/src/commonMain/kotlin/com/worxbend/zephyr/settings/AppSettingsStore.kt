package com.worxbend.zephyr.settings

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface SettingsSaveStatus {
    val revision: Long
    val savedRevision: Long

    data object Loading : SettingsSaveStatus {
        override val revision = 0L
        override val savedRevision = 0L
    }

    data class Dirty(
        override val revision: Long,
        override val savedRevision: Long,
    ) : SettingsSaveStatus

    data class Saving(
        override val revision: Long,
        override val savedRevision: Long,
    ) : SettingsSaveStatus

    data class Saved(
        override val revision: Long,
    ) : SettingsSaveStatus {
        override val savedRevision = revision
    }

    data class Failed(
        override val revision: Long,
        override val savedRevision: Long,
        val reason: SettingsFailureReason,
    ) : SettingsSaveStatus
}

enum class SettingsFailureReason { Load, Save, Transform }

sealed interface SettingsCloseResult {
    data class Saved(
        val revision: Long,
    ) : SettingsCloseResult

    data class Failed(
        val status: SettingsSaveStatus.Failed,
    ) : SettingsCloseResult

    /** The writer may still finish its in-flight IO; no durable acknowledgement is implied. */
    data class TimedOut(
        val status: SettingsSaveStatus,
    ) : SettingsCloseResult
}

/** One application-owned writer; visible settings and durable save acknowledgements are separate. */
class AppSettingsStore(
    private val repository: AppSettingsRepository,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class CloseDrain {
        val acknowledgement = CompletableDeferred<SettingsCloseResult>()
    }

    private sealed interface CloseJoin {
        data class AlreadyClosed(
            val result: SettingsCloseResult.Saved,
        ) : CloseJoin

        data class Waiting(
            val drain: CloseDrain,
        ) : CloseJoin
    }

    private sealed interface CloseAction {
        data object RunPendingRetryWhileClosing : CloseAction

        data object ReopenAndRunPendingRetry : CloseAction

        data object Reopened : CloseAction

        data class CompleteFailed(
            val result: SettingsCloseResult.Failed,
        ) : CloseAction

        data class CompleteSavedAndStop(
            val result: SettingsCloseResult.Saved,
        ) : CloseAction
    }

    private sealed interface Request {
        data class Update(
            val transform: (AppSettings) -> AppSettings,
        ) : Request

        data object Retry : Request

        data class Close(
            val drain: CloseDrain,
        ) : Request
    }

    private data class Admission(
        val open: Boolean = true,
        val closedResult: SettingsCloseResult.Saved? = null,
        val submissions: Int = 0,
        val closing: CloseDrain? = null,
        val closeWaiters: Int = 0,
        val forceClose: Boolean = false,
        val pendingRetry: Boolean = false,
    ) {
        fun isRecoverableTimedOutClose(): Boolean = closedResult == null && closing != null && closeWaiters == 0 && !forceClose
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val admission = MutableStateFlow(Admission())
    private val _state = MutableStateFlow(AppSettings())
    val state: StateFlow<AppSettings> = _state
    private val _saveStatus = MutableStateFlow<SettingsSaveStatus>(SettingsSaveStatus.Loading)
    val saveStatus: StateFlow<SettingsSaveStatus> = _saveStatus
    private var revision = 0L
    private var savedRevision = 0L
    private var loaded = false

    init {
        scope.launch {
            load()
            for (request in requests) {
                when (request) {
                    is Request.Update -> {
                        // A failed load is not permission to overwrite unreadable settings.
                        if (!loaded) continue
                        val next =
                            try {
                                request.transform(_state.value)
                            } catch (exception: Exception) {
                                if (exception is CancellationException) throw exception
                                fail(SettingsFailureReason.Transform, exception)
                                continue
                            }
                        if (next != _state.value) {
                            revision++
                            _state.value = next
                            _saveStatus.value = SettingsSaveStatus.Dirty(revision, savedRevision)
                        }
                        if (revision != savedRevision) save()
                    }

                    Request.Retry -> {
                        performRetry()
                    }

                    is Request.Close -> {
                        if (handleClose(request.drain)) break
                    }
                }
            }
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        submit(Request.Update(transform))
    }

    /** Retry the retained dirty revision (or a failed initial read), including unchanged values. */
    fun retry() {
        while (true) {
            val current = admission.value
            if (current.open) {
                if (admission.compareAndSet(current, current.copy(submissions = current.submissions + 1))) {
                    enqueueSubmitted(Request.Retry)
                    return
                }
                continue
            }
            if (current.isRecoverableTimedOutClose()) {
                if (admission.compareAndSet(current, current.copy(pendingRetry = true))) return
                continue
            }
            ZephyrLogger.warn("Application settings request was ignored because the store is closing.")
            return
        }
    }

    /** Compatibility non-blocking close: stop admission and drain, rather than cancel pending work. */
    fun close() {
        while (true) {
            val current = admission.value
            if (current.closedResult != null) return
            val existing = current.closing
            if (existing != null) {
                if (current.forceClose) return
                if (admission.compareAndSet(current, current.copy(forceClose = true))) return
                continue
            }
            val drain = CloseDrain()
            val next = current.copy(open = false, closing = drain, forceClose = true)
            if (!admission.compareAndSet(current, next)) continue
            enqueueClose(drain)
            return
        }
    }

    /** Only Saved acknowledges every accepted edit. Failed permits retry; timeout is not success. */
    suspend fun flushAndClose(timeoutMillis: Long = 5_000): SettingsCloseResult {
        require(timeoutMillis > 0) { "Settings close timeout must be positive." }
        val drain =
            when (val joined = joinClose()) {
                is CloseJoin.AlreadyClosed -> return joined.result
                is CloseJoin.Waiting -> joined.drain
            }
        var awaiting = true
        try {
            val result = withTimeoutOrNull(timeoutMillis) { drain.acknowledgement.await() }
            if (result != null) {
                awaiting = false
                return result
            }
            val detached = releaseCloseWaiter(drain)
            awaiting = false
            if (!detached) {
                return drain.acknowledgement.await()
            }
            return SettingsCloseResult.TimedOut(_saveStatus.value)
        } finally {
            if (awaiting) {
                releaseCloseWaiter(drain)
            }
        }
    }

    private fun submit(request: Request) {
        while (true) {
            val current = admission.value
            if (!current.open) {
                ZephyrLogger.warn("Application settings request was ignored because the store is closing.")
                return
            }
            if (admission.compareAndSet(current, current.copy(submissions = current.submissions + 1))) break
        }
        enqueueSubmitted(request)
    }

    private fun enqueueSubmitted(request: Request) {
        try {
            requests.trySend(request)
        } finally {
            modifyAdmission { it.copy(submissions = it.submissions - 1) }
        }
    }

    private fun joinClose(): CloseJoin {
        while (true) {
            val current = admission.value
            current.closedResult?.let { return CloseJoin.AlreadyClosed(it) }
            val existing = current.closing
            if (existing != null) {
                val next = current.copy(closeWaiters = current.closeWaiters + 1)
                if (admission.compareAndSet(current, next)) return CloseJoin.Waiting(existing)
                continue
            }
            val drain = CloseDrain()
            val next = current.copy(open = false, closing = drain, closeWaiters = 1)
            if (!admission.compareAndSet(current, next)) continue
            enqueueClose(drain)
            return CloseJoin.Waiting(drain)
        }
    }

    private fun releaseCloseWaiter(drain: CloseDrain): Boolean {
        while (true) {
            val current = admission.value
            if (current.closing !== drain) return false
            val nextWaiters = (current.closeWaiters - 1).coerceAtLeast(0)
            if (admission.compareAndSet(current, current.copy(closeWaiters = nextWaiters))) return true
        }
    }

    private fun enqueueClose(drain: CloseDrain) {
        scope.launch {
            admission.first { it.submissions == 0 }
            requests.send(Request.Close(drain))
        }
    }

    private suspend fun handleClose(drain: CloseDrain): Boolean {
        while (true) {
            when (val action = decideCloseAction(drain)) {
                CloseAction.RunPendingRetryWhileClosing -> {
                    performRetry()
                }

                CloseAction.ReopenAndRunPendingRetry -> {
                    performRetry()
                    return false
                }

                CloseAction.Reopened -> {
                    return false
                }

                is CloseAction.CompleteFailed -> {
                    drain.acknowledgement.complete(action.result)
                    return false
                }

                is CloseAction.CompleteSavedAndStop -> {
                    drain.acknowledgement.complete(action.result)
                    requests.close()
                    scope.cancel()
                    return true
                }
            }
        }
    }

    private fun decideCloseAction(drain: CloseDrain): CloseAction {
        val failure = _saveStatus.value as? SettingsSaveStatus.Failed
        while (true) {
            val current = admission.value
            if (current.closing !== drain) return CloseAction.Reopened
            val hasActiveCloser = current.closeWaiters > 0 || current.forceClose
            if (current.pendingRetry) {
                if (hasActiveCloser) {
                    if (admission.compareAndSet(current, current.copy(pendingRetry = false))) {
                        return CloseAction.RunPendingRetryWhileClosing
                    }
                    continue
                }
                val reopened =
                    current.copy(
                        open = true,
                        closing = null,
                        closeWaiters = 0,
                        forceClose = false,
                        pendingRetry = false,
                    )
                if (admission.compareAndSet(current, reopened)) {
                    return CloseAction.ReopenAndRunPendingRetry
                }
                continue
            }
            if (!hasActiveCloser) {
                val reopened =
                    current.copy(
                        open = true,
                        closing = null,
                        closeWaiters = 0,
                        forceClose = false,
                    )
                if (admission.compareAndSet(current, reopened)) {
                    return CloseAction.Reopened
                }
                continue
            }
            if (failure != null) {
                val reopened =
                    current.copy(
                        open = true,
                        closing = null,
                        closeWaiters = 0,
                        forceClose = false,
                    )
                if (admission.compareAndSet(current, reopened)) {
                    return CloseAction.CompleteFailed(SettingsCloseResult.Failed(failure))
                }
                continue
            }
            val saved = SettingsCloseResult.Saved(savedRevision)
            val closed =
                current.copy(
                    open = false,
                    closedResult = saved,
                    closing = null,
                    closeWaiters = 0,
                    forceClose = false,
                )
            if (admission.compareAndSet(current, closed)) {
                return CloseAction.CompleteSavedAndStop(saved)
            }
        }
    }

    private suspend fun performRetry() {
        if (!loaded) {
            load()
        } else if (revision != savedRevision) {
            save()
        } else {
            _saveStatus.value = SettingsSaveStatus.Saved(savedRevision)
        }
    }

    private fun modifyAdmission(transform: (Admission) -> Admission) {
        while (true) {
            val current = admission.value
            if (admission.compareAndSet(current, transform(current))) return
        }
    }

    private suspend fun load() {
        try {
            _state.value = repository.load()
            loaded = true
            _saveStatus.value = SettingsSaveStatus.Saved(revision)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            fail(SettingsFailureReason.Load, exception)
        }
    }

    private suspend fun save() {
        _saveStatus.value = SettingsSaveStatus.Saving(revision, savedRevision)
        try {
            repository.save(_state.value)
            savedRevision = revision
            _saveStatus.value = SettingsSaveStatus.Saved(revision)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            fail(SettingsFailureReason.Save, exception)
        }
    }

    private fun fail(
        reason: SettingsFailureReason,
        exception: Exception,
    ) {
        _saveStatus.value = SettingsSaveStatus.Failed(revision, savedRevision, reason)
        ZephyrLogger.warn("Application settings ${reason.name.lowercase()} failed.", exception)
    }
}
