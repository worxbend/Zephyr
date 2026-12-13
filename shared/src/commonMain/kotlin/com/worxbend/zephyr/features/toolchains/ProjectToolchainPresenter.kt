package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
            service.chooseAndRead()?.let { document -> mutableState.update { it.copy(document = document) } }
        }

    fun export(targets: List<InstallTarget>) =
        work {
            service.chooseAndWrite(targets)?.let { result ->
                mutableState.update { it.copy(message = "Exported ${result.exportedTargets} defaults to ${result.fileName}.") }
            }
        }

    private fun work(action: suspend () -> Unit) {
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
        scope.launch {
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
                mutableState.update { it.copy(error = failure.message ?: "Project toolchain operation failed.") }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    fun close() = scope.cancel()
}
