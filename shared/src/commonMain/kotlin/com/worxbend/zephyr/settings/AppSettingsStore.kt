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
            val result: SettingsCloseResult,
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

        data class CompleteFailedAndStop(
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

    private sealed interface Admission {
        data class Open(
            val submissions: Int = 0,
        ) : Admission {
            init {
                require(submissions >= 0) { "Submission count must be non-negative." }
            }
        }

        data class Closing(
            val drain: CloseDrain,
            val submissions: Int,
            val closeWaiters: Int,
            val forceClose: Boolean,
            val pendingRetry: Boolean,
        ) : Admission {
            init {
                require(submissions >= 0 && closeWaiters >= 0) {
                    "Submission and close waiter counts must be non-negative."
                }
            }

            fun isRecoverableTimedOutClose(): Boolean = closeWaiters == 0 && !forceClose
        }

        data class Closed(
            val result: SettingsCloseResult,
        ) : Admission
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val admission = MutableStateFlow<Admission>(Admission.Open())
    private val _state = MutableStateFlow(AppSettings())
    val state: StateFlow<AppSettings> = _state
    private val _saveStatus = MutableStateFlow<SettingsSaveStatus>(SettingsSaveStatus.Loading)
    val saveStatus: StateFlow<SettingsSaveStatus> = _saveStatus
    private var revision = 0L
    private var savedRevision = 0L
    private var loaded = false

    init {
        scope.launch {
            try {
                runActorLoop()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                terminateOnFatalFailure(failure)
                throw failure
            }
        }
    }

    private suspend fun runActorLoop() {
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

    fun update(transform: (AppSettings) -> AppSettings) {
        submit(Request.Update(transform))
    }

    /** Retry the retained dirty revision (or a failed initial read), including unchanged values. */
    fun retry() {
        while (true) {
            when (val current = admission.value) {
                is Admission.Open -> {
                    if (admission.compareAndSet(current, current.copy(submissions = current.submissions + 1))) {
                        enqueueSubmitted(Request.Retry)
                        return
                    }
                }

                is Admission.Closing -> {
                    if (current.isRecoverableTimedOutClose()) {
                        if (admission.compareAndSet(current, current.copy(pendingRetry = true))) return
                    } else {
                        ZephyrLogger.warn("Application settings request was ignored because the store is closing.")
                        return
                    }
                }

                is Admission.Closed -> {
                    ZephyrLogger.warn("Application settings request was ignored because the store is closing.")
                    return
                }
            }
        }
    }

    /** Compatibility non-blocking close: stop admission and drain, rather than cancel pending work. */
    fun close() {
        while (true) {
            when (val current = admission.value) {
                is Admission.Closed -> {
                    return
                }

                is Admission.Closing -> {
                    if (current.forceClose) return
                    if (admission.compareAndSet(current, current.copy(forceClose = true))) return
                }

                is Admission.Open -> {
                    val drain = CloseDrain()
                    val next =
                        Admission.Closing(
                            drain = drain,
                            submissions = current.submissions,
                            closeWaiters = 0,
                            forceClose = true,
                            pendingRetry = false,
                        )
                    if (admission.compareAndSet(current, next)) {
                        enqueueClose(drain)
                        return
                    }
                }
            }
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
            when (val current = admission.value) {
                is Admission.Open -> {
                    if (admission.compareAndSet(current, current.copy(submissions = current.submissions + 1))) {
                        enqueueSubmitted(request)
                        return
                    }
                }

                is Admission.Closing,
                is Admission.Closed,
                -> {
                    ZephyrLogger.warn("Application settings request was ignored because the store is closing.")
                    return
                }
            }
        }
    }

    private fun enqueueSubmitted(request: Request) {
        try {
            requests.trySend(request)
        } finally {
            modifyAdmission { current ->
                when (current) {
                    is Admission.Open -> current.copy(submissions = current.submissions - 1)
                    is Admission.Closing -> current.copy(submissions = current.submissions - 1)
                    is Admission.Closed -> current
                }
            }
        }
    }

    private fun joinClose(): CloseJoin {
        while (true) {
            when (val current = admission.value) {
                is Admission.Closed -> {
                    return CloseJoin.AlreadyClosed(current.result)
                }

                is Admission.Closing -> {
                    val next = current.copy(closeWaiters = current.closeWaiters + 1)
                    if (admission.compareAndSet(current, next)) return CloseJoin.Waiting(current.drain)
                }

                is Admission.Open -> {
                    val drain = CloseDrain()
                    val next =
                        Admission.Closing(
                            drain = drain,
                            submissions = current.submissions,
                            closeWaiters = 1,
                            forceClose = false,
                            pendingRetry = false,
                        )
                    if (admission.compareAndSet(current, next)) {
                        enqueueClose(drain)
                        return CloseJoin.Waiting(drain)
                    }
                }
            }
        }
    }

    private fun releaseCloseWaiter(drain: CloseDrain): Boolean {
        while (true) {
            when (val current = admission.value) {
                is Admission.Open,
                is Admission.Closed,
                -> {
                    return false
                }

                is Admission.Closing -> {
                    if (current.drain !== drain) return false
                    val nextWaiters = (current.closeWaiters - 1).coerceAtLeast(0)
                    if (admission.compareAndSet(current, current.copy(closeWaiters = nextWaiters))) return true
                }
            }
        }
    }

    private fun enqueueClose(drain: CloseDrain) {
        scope.launch {
            val ready =
                admission.first { current ->
                    when (current) {
                        is Admission.Open -> current.submissions == 0
                        is Admission.Closing -> current.submissions == 0
                        is Admission.Closed -> true
                    }
                }
            if (ready is Admission.Closing && ready.drain === drain) {
                requests.trySend(Request.Close(drain))
            }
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

                is CloseAction.CompleteFailedAndStop -> {
                    stopWriter(drain, action.result)
                    return true
                }

                is CloseAction.CompleteSavedAndStop -> {
                    stopWriter(drain, action.result)
                    return true
                }
            }
        }
    }

    private fun stopWriter(
        drain: CloseDrain,
        result: SettingsCloseResult,
    ) {
        drain.acknowledgement.complete(result)
        requests.close()
        scope.cancel()
    }

    private fun decideCloseAction(drain: CloseDrain): CloseAction {
        val failure = currentFailureStatus()
        while (true) {
            when (val current = admission.value) {
                is Admission.Open,
                is Admission.Closed,
                -> {
                    return CloseAction.Reopened
                }

                is Admission.Closing -> {
                    if (current.drain !== drain) return CloseAction.Reopened
                    val (next, action) = nextClosingTransition(current, failure)
                    if (admission.compareAndSet(current, next)) return action
                }
            }
        }
    }

    private fun nextClosingTransition(
        current: Admission.Closing,
        failure: SettingsSaveStatus.Failed?,
    ): Pair<Admission, CloseAction> {
        val hasActiveCloser = current.closeWaiters > 0 || current.forceClose
        if (current.pendingRetry) {
            return if (hasActiveCloser) {
                current.copy(pendingRetry = false) to CloseAction.RunPendingRetryWhileClosing
            } else {
                Admission.Open() to CloseAction.ReopenAndRunPendingRetry
            }
        }
        if (!hasActiveCloser) {
            return Admission.Open() to CloseAction.Reopened
        }
        if (failure != null) {
            val failed = SettingsCloseResult.Failed(failure)
            return if (current.forceClose) {
                Admission.Closed(failed) to CloseAction.CompleteFailedAndStop(failed)
            } else {
                Admission.Open() to CloseAction.CompleteFailed(failed)
            }
        }
        val saved = SettingsCloseResult.Saved(savedRevision)
        return Admission.Closed(saved) to CloseAction.CompleteSavedAndStop(saved)
    }

    private fun currentFailureStatus(): SettingsSaveStatus.Failed? =
        when (val status = _saveStatus.value) {
            is SettingsSaveStatus.Failed -> {
                status
            }

            SettingsSaveStatus.Loading,
            is SettingsSaveStatus.Dirty,
            is SettingsSaveStatus.Saving,
            is SettingsSaveStatus.Saved,
            -> {
                null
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

    private fun terminateOnFatalFailure(failure: Throwable) {
        val failedStatus =
            currentFailureStatus()
                ?: SettingsSaveStatus.Failed(revision, savedRevision, fatalFailureReason()).also {
                    _saveStatus.value = it
                }
        val result = SettingsCloseResult.Failed(failedStatus)
        var activeDrain: CloseDrain? = null
        while (true) {
            when (val current = admission.value) {
                is Admission.Closed -> {
                    break
                }

                is Admission.Open -> {
                    if (admission.compareAndSet(current, Admission.Closed(result))) {
                        break
                    }
                }

                is Admission.Closing -> {
                    if (admission.compareAndSet(current, Admission.Closed(result))) {
                        activeDrain = current.drain
                        break
                    }
                }
            }
        }
        activeDrain?.acknowledgement?.complete(result)
        requests.close()
        scope.cancel()
        ZephyrLogger.error("Application settings actor stopped after a fatal failure.", failure)
    }

    private fun fatalFailureReason(): SettingsFailureReason =
        when {
            !loaded -> SettingsFailureReason.Load
            _saveStatus.value is SettingsSaveStatus.Saving -> SettingsFailureReason.Save
            else -> SettingsFailureReason.Transform
        }

    private fun fail(
        reason: SettingsFailureReason,
        exception: Exception,
    ) {
        _saveStatus.value = SettingsSaveStatus.Failed(revision, savedRevision, reason)
        ZephyrLogger.warn("Application settings ${reason.name.lowercase()} failed.", exception)
    }
}
