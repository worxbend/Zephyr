package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.AppServices
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.viewmodel.ZephyrViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/** The desktop owns this runtime; neither recomposition nor route disposal owns its services. */
class AppRuntime(
    val viewModel: ZephyrViewModel,
    val settings: AppSettingsStore,
    val services: AppServices,
    private val policies: AppPolicyCoordinator,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val shutdown =
        AppShutdownCoordinator(settings) {
            val outcome = quiesce(retry = false, budget = RuntimeShutdownBudget(DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS, timeSource))
            check(outcome.succeeded) { outcome.failureMessage() }
        }
    val isClosed: Boolean get() = shutdown.isClosed

    suspend fun requestClose(
        retry: Boolean = false,
        settingsTimeoutMillis: Long = DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS,
    ): SettingsCloseResult =
        performClose(
            retry = retry,
            totalTimeoutMillis = settingsTimeoutMillis,
            flushSettingsOnQuiesceFailure = false,
        )

    /**
     * Process-exit drain for JVM shutdown hooks: waits for any active close within [timeoutMillis],
     * bounds policy/task quiesce slices, and still gives dirty settings their reserved flush window
     * even if policy or task quiesce does not finish cleanly.
     */
    suspend fun requestCloseForShutdownHook(timeoutMillis: Long = DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS): SettingsCloseResult =
        performClose(
            retry = false,
            totalTimeoutMillis = timeoutMillis,
            flushSettingsOnQuiesceFailure = true,
        )

    private suspend fun performClose(
        retry: Boolean,
        totalTimeoutMillis: Long,
        flushSettingsOnQuiesceFailure: Boolean,
    ): SettingsCloseResult {
        require(totalTimeoutMillis > 0L) { "Shutdown timeout must be positive." }
        val overallBudget = RuntimeShutdownBudget(totalTimeoutMillis, timeSource)
        var lastQuiesceFailure: String? = null
        return shutdown.requestCloseWithBudget(
            timeoutMillis = totalTimeoutMillis,
            beforeQuiesce = {
                policies.close()
                if (retry) {
                    settings.retry()
                }
            },
            quiesce = {
                val attemptBudget =
                    RuntimeShutdownBudget(
                        totalMillis = overallBudget.remainingTotalMillis().coerceAtLeast(1L),
                        timeSource = timeSource,
                    )
                val outcome = quiesce(retry = retry, budget = attemptBudget)
                lastQuiesceFailure = if (outcome.succeeded) null else outcome.failureMessage()
                if (!outcome.succeeded && flushSettingsOnQuiesceFailure) {
                    ZephyrLogger.warn(
                        "Shutdown hook quiesce did not finish cleanly before flushing settings: " +
                            outcome.failureMessage(),
                    )
                    policies.close()
                    viewModel.close()
                }
                outcome.succeeded
            },
            settingsTimeoutMillis = { overallBudget.remainingSettingsMillis() },
            flushSettingsOnQuiesceFailure = flushSettingsOnQuiesceFailure,
            onQuiesceFailure = {
                throw IllegalStateException(
                    lastQuiesceFailure ?: "Task shutdown or receipt persistence was not acknowledged.",
                )
            },
        )
    }

    private suspend fun quiesce(
        retry: Boolean,
        budget: RuntimeShutdownBudget,
    ): QuiesceOutcome {
        policies.close()
        val (policiesStopped, initialTasksStopped) =
            coroutineScope {
                val policiesJob = async { policies.closeAndJoin(budget.policyQuiesceMillis) }
                val viewModelJob = async { viewModel.shutdownAndJoin(budget.quiesceBudgetMillis) }
                policiesJob.await() to viewModelJob.await()
            }
        var tasksStopped = initialTasksStopped
        if (retry && viewModel.hasPendingOperationPersistence()) {
            val retryBudget =
                minOf(
                    OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS,
                    budget.remainingQuiesceMillis(),
                )
            val retryResult =
                if (retryBudget > 0L) {
                    withTimeoutOrNull(retryBudget) { viewModel.retryOperationPersistenceIfNeeded() }
                } else {
                    null
                }
            when (retryResult) {
                true -> {
                    if (!tasksStopped) {
                        tasksStopped = viewModel.shutdownAndJoin(budget.remainingQuiesceMillis().coerceAtLeast(1L))
                    }
                }

                false -> {
                    ZephyrLogger.warn("Operation ledger persistence retry did not succeed before shutdown.")
                }

                null -> {
                    ZephyrLogger.warn(
                        "Operation ledger persistence retry timed out after " +
                            "${retryBudget}ms before shutdown.",
                    )
                }
            }
        }
        return QuiesceOutcome(
            policiesStopped = policiesStopped,
            tasksStopped = tasksStopped,
        )
    }

    fun closeBestEffort() {
        policies.close()
        viewModel.close()
        settings.close()
    }

    companion object {
        private const val DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS = 5_000L
        private const val SETTINGS_RESERVE_NUMERATOR = 2L
        private const val SETTINGS_RESERVE_DENOMINATOR = 5L
        private const val POLICY_QUIESCE_DIVISOR = 3L
        internal const val OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS = 5_000L

        internal fun settingsReserveMillis(totalMillis: Long): Long =
            ((totalMillis * SETTINGS_RESERVE_NUMERATOR) / SETTINGS_RESERVE_DENOMINATOR)
                .coerceIn(1L, totalMillis)

        internal fun quiesceBudgetMillis(totalMillis: Long): Long = (totalMillis - settingsReserveMillis(totalMillis)).coerceAtLeast(0L)

        internal fun policyQuiesceMillis(quiesceBudgetMillis: Long): Long =
            if (quiesceBudgetMillis <= 0L) {
                0L
            } else {
                (quiesceBudgetMillis / POLICY_QUIESCE_DIVISOR).coerceAtLeast(1L)
            }
    }
}

private class RuntimeShutdownBudget(
    val totalMillis: Long,
    timeSource: TimeSource,
) {
    private val started = timeSource.markNow()

    val settingsReserveMillis: Long = AppRuntime.settingsReserveMillis(totalMillis)
    val quiesceBudgetMillis: Long = AppRuntime.quiesceBudgetMillis(totalMillis)
    val policyQuiesceMillis: Long = AppRuntime.policyQuiesceMillis(quiesceBudgetMillis)

    fun elapsedMillis(): Long = started.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)

    fun remainingTotalMillis(): Long = (totalMillis - elapsedMillis()).coerceAtLeast(0L)

    fun remainingQuiesceMillis(): Long = (quiesceBudgetMillis - elapsedMillis()).coerceAtLeast(0L)

    fun remainingSettingsMillis(): Long = remainingTotalMillis().coerceAtLeast(1L)
}

private data class QuiesceOutcome(
    val policiesStopped: Boolean,
    val tasksStopped: Boolean,
) {
    val succeeded: Boolean get() = policiesStopped && tasksStopped

    fun failureMessage(): String =
        if (!policiesStopped) {
            "Application policies have not finished shutting down."
        } else {
            "Task shutdown or receipt persistence was not acknowledged."
        }
}
