package com.worxbend.zephyr.features

import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Presenter-owned scope: cancelled with [parentScope], but cancelling it (presenter `close()`) leaves the
 * parent running, and one failed child does not cancel its siblings.
 */
internal fun childPresenterScope(parentScope: CoroutineScope): CoroutineScope =
    CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

/**
 * Runs one admitted unit of presenter work in this scope.
 *
 * Admission is a compare-and-set on [state]: [admit] returns the busy state to publish, or `null` to refuse,
 * in which case nothing is launched. Nothing is admitted once the scope is inactive. [action] receives the
 * state observed at admission. A non-cancellation failure is logged with [failureLog] and folded into state
 * by [onFailure] with a user-facing message ([fallbackMessage] when the exception message is blank).
 * [CancellationException] is rethrown, never reported. [release] is applied exactly once when the job
 * completes, including when the scope is cancelled before the job is dispatched.
 */
internal fun <S : Any> CoroutineScope.launchPresenterWork(
    state: MutableStateFlow<S>,
    failureLog: String,
    fallbackMessage: String = failureLog,
    admit: (S) -> S?,
    onFailure: (S, String) -> S,
    release: (S) -> S,
    action: suspend (admitted: S) -> Unit,
) {
    if (!isActive) return
    val admitted = state.compareAndAdmit(admit) ?: return
    val job =
        launch(start = CoroutineStart.LAZY) {
            try {
                action(admitted)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!isActive) return@launch
                ZephyrLogger.warn(failureLog, failure)
                val message = failure.messageOr(fallbackMessage)
                state.update { onFailure(it, message) }
            }
        }
    job.invokeOnCompletion { state.update(release) }
    job.start()
}

/** The exception's own message when it has one, otherwise [fallback]. */
internal fun Exception.messageOr(fallback: String): String = message?.takeIf(String::isNotBlank) ?: fallback

private inline fun <S : Any> MutableStateFlow<S>.compareAndAdmit(admit: (S) -> S?): S? {
    while (true) {
        val current = value
        val next = admit(current) ?: return null
        if (compareAndSet(current, next)) return current
    }
}
