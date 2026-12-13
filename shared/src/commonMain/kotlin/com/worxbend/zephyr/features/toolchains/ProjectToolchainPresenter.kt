package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ProjectToolchainState(
    val document: SdkmanRcDocument? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

class ProjectToolchainPresenter(
    private val service: ProjectToolchainService,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(ProjectToolchainState())
    val state = mutableState.asStateFlow()

    fun chooseDocument() =
        work {
            val document = service.chooseAndRead()
            currentCoroutineContext().ensureActive()
            document?.let { mutableState.update { state -> state.copy(document = it) } }
        }

    fun export(targets: List<InstallTarget>) =
        work {
            val result = service.chooseAndWrite(targets)
            currentCoroutineContext().ensureActive()
            result?.let {
                mutableState.update { state ->
                    state.copy(message = "Exported ${it.exportedTargets} defaults to ${it.fileName}.")
                }
            }
        }

    private fun work(action: suspend () -> Unit) {
        if (!scope.isActive) return
        var admitted = false
        mutableState.update { current ->
            admitted = false
            if (current.busy) {
                current
            } else {
                admitted = true
                current.copy(busy = true, error = null, message = null)
            }
        }
        if (!admitted) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    action()
                } catch (
                    cancelled: CancellationException,
                ) {
                    throw cancelled
                } catch (
                    failure: Exception,
                ) {
                    ZephyrLogger.warn("Project toolchain operation failed.", failure)
                    mutableState.update {
                        it.copy(error = failure.message?.takeIf(String::isNotBlank) ?: "Project toolchain operation failed.")
                    }
                }
            }
        job.invokeOnCompletion { mutableState.update { it.copy(busy = false) } }
        job.start()
    }

    fun close() = scope.cancel()
}
