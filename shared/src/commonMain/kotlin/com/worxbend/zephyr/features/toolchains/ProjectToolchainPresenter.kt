package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.SdkmanRcDocument
import com.worxbend.zephyr.domain.InstallTarget
import com.worxbend.zephyr.features.childPresenterScope
import com.worxbend.zephyr.features.launchPresenterWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
    private val scope = childPresenterScope(parentScope)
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
        scope.launchPresenterWork(
            state = mutableState,
            failureLog = "Project toolchain operation failed.",
            admit = { current -> if (current.busy) null else current.copy(busy = true, error = null, message = null) },
            onFailure = { current, message -> current.copy(error = message) },
            release = { it.copy(busy = false) },
        ) { action() }
    }

    fun close() = scope.cancel()
}
