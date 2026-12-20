package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.AppServices
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettingsStore
import com.worxbend.zephyr.settings.SettingsCloseResult
import com.worxbend.zephyr.settings.SettingsFailureReason
import com.worxbend.zephyr.settings.SettingsSaveStatus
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
    private val shutdown = AppShutdownCoordinator(settings)
    val isClosed: Boolean get() = shutdown.isClosed

    suspend fun requestClose(
        retry: Boolean = false,
        settingsTimeoutMillis: Long = DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS,
    ): SettingsCloseResult =
        performClose(
            retryMode = if (retry) ShutdownRetryMode.Explicit else ShutdownRetryMode.None,
            totalTimeoutMillis = settingsTimeoutMillis,
            flushSettingsOnQuiesceFailure = false,
        )

    /**
     * Process-exit drain for JVM shutdown hooks: waits for any active close within [timeoutMillis],
     * performs bounded retry of previously failed dirty settings saves (never retrying failed loads)
     * and unpersisted operation receipts, bounds policy/task quiesce slices, and still gives dirty
     * settings their reserved flush window even if policy or task quiesce does not finish cleanly.
     */
    suspend fun requestCloseForShutdownHook(timeoutMillis: Long = DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS): SettingsCloseResult =
        performClose(
            retryMode = ShutdownRetryMode.ProcessExitDirtySave,
            totalTimeoutMillis = timeoutMillis,
            flushSettingsOnQuiesceFailure = true,
        )

    private suspend fun performClose(
        retryMode: ShutdownRetryMode,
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
                if (shouldRetrySettings(retryMode)) {
                    settings.retry()
                }
            },
            quiesce = {
                val attemptBudget =
                    RuntimeShutdownBudget(
                        totalMillis = overallBudget.remainingTotalMillis().coerceAtLeast(1L),
                        timeSource = timeSource,
                    )
                val outcome =
                    quiesce(
                        retryOperationPersistence = retryMode.retryOperationPersistence,
                        budget = attemptBudget,
                    )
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

    private fun shouldRetrySettings(retryMode: ShutdownRetryMode): Boolean =
        when (retryMode) {
            ShutdownRetryMode.None -> {
                false
            }

            ShutdownRetryMode.Explicit -> {
                true
            }

            ShutdownRetryMode.ProcessExitDirtySave -> {
                (settings.saveStatus.value as? SettingsSaveStatus.Failed)?.reason == SettingsFailureReason.Save
            }
        }

    private suspend fun quiesce(
        retryOperationPersistence: Boolean,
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
        if (retryOperationPersistence && viewModel.hasPendingOperationPersistence()) {
            val retryBudget =
                minOf(
                    OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS,
                    budget.remainingQuiesceMillis(),
                )
            if (retryBudget <= 0L) {
                ZephyrLogger.warn(
                    "Operation ledger persistence retry skipped because the quiesce budget was exhausted before shutdown.",
                )
            } else {
                when (withTimeoutOrNull(retryBudget) { viewModel.retryOperationPersistenceIfNeeded() }) {
                    true -> {
                        if (!tasksStopped) {
                            val remainingQuiesce = budget.remainingQuiesceMillis()
                            tasksStopped = viewModel.shutdownAndJoin(remainingQuiesce)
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

        /**
         * Upper bound on a single operation-ledger persistence retry during shutdown.
         * Aligned with the default 3/5 quiesce slice of [DEFAULT_SETTINGS_CLOSE_TIMEOUT_MILLIS]
         * and further bounded by each close attempt's remaining quiesce budget.
         */
        internal const val OPERATION_PERSISTENCE_RETRY_TIMEOUT_MILLIS = 3_000L

        internal fun settingsReserveMillis(totalMillis: Long): Long {
            if (totalMillis <= 1L) return totalMillis.coerceAtLeast(0L)
            val twoFifths =
                (totalMillis / SETTINGS_RESERVE_DENOMINATOR) * SETTINGS_RESERVE_NUMERATOR +
                    ((totalMillis % SETTINGS_RESERVE_DENOMINATOR) * SETTINGS_RESERVE_NUMERATOR) /
                    SETTINGS_RESERVE_DENOMINATOR
            return twoFifths.coerceIn(1L, totalMillis - 1L)
        }

        internal fun quiesceBudgetMillis(totalMillis: Long): Long =
            if (totalMillis <= 0L) {
                0L
            } else {
                (totalMillis - settingsReserveMillis(totalMillis)).coerceAtLeast(1L)
            }

        internal fun policyQuiesceMillis(quiesceBudgetMillis: Long): Long =
            if (quiesceBudgetMillis <= 0L) {
                0L
            } else {
                (quiesceBudgetMillis / POLICY_QUIESCE_DIVISOR).coerceAtLeast(1L)
            }
    }
}

private enum class ShutdownRetryMode(
    val retryOperationPersistence: Boolean,
) {
    None(retryOperationPersistence = false),
    Explicit(retryOperationPersistence = true),
    ProcessExitDirtySave(retryOperationPersistence = true),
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
        when {
            !policiesStopped && !tasksStopped -> {
                "Application policies have not finished shutting down, and task shutdown or receipt persistence was not acknowledged."
            }

            !policiesStopped -> {
                "Application policies have not finished shutting down."
            }

            else -> {
                "Task shutdown or receipt persistence was not acknowledged."
            }
        }
}
