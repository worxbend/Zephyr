package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ProjectWorkspacesState(
    val documents: Map<String, ProjectWorkspaceDocument> = emptyMap(),
    val errors: Map<String, String> = emptyMap(),
    val launchMessages: Map<String, String> = emptyMap(),
    val loading: Boolean = false,
    val pinning: Boolean = false,
    val failedLaunchKeys: Set<String> = emptySet(),
)

class ProjectWorkspacesPresenter(
    private val service: ProjectToolchainService,
    private val terminal: TerminalLauncher,
    parentScope: CoroutineScope,
    private val launchDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(ProjectWorkspacesState())
    val state = mutableState.asStateFlow()
    private val refreshJob = MutableStateFlow<Job?>(null)
    private val generation = MutableStateFlow(0L)

    fun refresh(references: List<ProjectWorkspaceReference>) {
        val request = generation.updateAndGet { it + 1L }
        refreshJob.getAndUpdate { null }?.cancel()
        mutableState.update { it.copy(loading = true) }
        val activeKeys = references.mapTo(hashSetOf(), ProjectWorkspaceReference::sdkmanRcPath)
        val job =
            scope.launch {
                val documents = mutableMapOf<String, ProjectWorkspaceDocument>()
                val errors = mutableMapOf<String, String>()
                try {
                    references.forEach { reference ->
                        try {
                            documents[reference.sdkmanRcPath] = service.readWorkspace(reference)
                        } catch (
                            cancelled: CancellationException,
                        ) {
                            throw cancelled
                        } catch (failure: Exception) {
                            errors[reference.sdkmanRcPath] =
                                failure.message ?: "The project .sdkmanrc could not be read safely."
                        }
                    }
                    mutableState.update { current ->
                        if (request != generation.value) {
                            current
                        } else {
                            val retainedMessages =
                                current.launchMessages.filterKeys { key ->
                                    key == PIN_WORKSPACE_MESSAGE_KEY || key in activeKeys
                                }
                            val retainedFailures =
                                current.failedLaunchKeys.filterTo(linkedSetOf()) { key ->
                                    key == PIN_WORKSPACE_MESSAGE_KEY || key in activeKeys
                                }
                            current.copy(
                                documents = documents.toMap(),
                                errors = errors.toMap(),
                                launchMessages = retainedMessages,
                                failedLaunchKeys = retainedFailures,
                            )
                        }
                    }
                } finally {
                    mutableState.update { current ->
                        if (request == generation.value) current.copy(loading = false) else current
                    }
                }
            }
        var installed = false
        val previous =
            refreshJob.getAndUpdate { current ->
                installed = generation.value == request
                if (installed) job else current
            }
        if (installed) {
            previous?.cancel()
        } else {
            job.cancel()
        }
    }

    fun pin(onSettingsChange: ((AppSettings) -> AppSettings) -> Unit) {
        var admitted = false
        mutableState.update { current ->
            admitted = false
            if (current.pinning || current.loading) {
                current
            } else {
                admitted = true
                current.copy(
                    pinning = true,
                    launchMessages = current.launchMessages - PIN_WORKSPACE_MESSAGE_KEY,
                    failedLaunchKeys = current.failedLaunchKeys - PIN_WORKSPACE_MESSAGE_KEY,
                )
            }
        }
        if (!admitted) return
        scope.launch {
            try {
                service.chooseWorkspace()?.let { selected ->
                    onSettingsChange {
                        it.copy(
                            projectWorkspaces =
                                (
                                    it.projectWorkspaces.filterNot { existing ->
                                        existing.sdkmanRcPath ==
                                            selected.reference.sdkmanRcPath
                                    } +
                                        selected.reference
                                ).sortedBy { reference -> reference.displayName.lowercase() },
                        )
                    }
                    mutableState.update {
                        it.copy(
                            documents = it.documents + (selected.reference.sdkmanRcPath to selected),
                            errors =
                                it.errors - selected.reference.sdkmanRcPath,
                            launchMessages = it.launchMessages - PIN_WORKSPACE_MESSAGE_KEY,
                            failedLaunchKeys = it.failedLaunchKeys - PIN_WORKSPACE_MESSAGE_KEY,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update {
                    it.copy(
                        launchMessages =
                            it.launchMessages + (PIN_WORKSPACE_MESSAGE_KEY to (failure.message ?: "Unable to pin the selected .sdkmanrc.")),
                        failedLaunchKeys = it.failedLaunchKeys + PIN_WORKSPACE_MESSAGE_KEY,
                    )
                }
            } finally {
                mutableState.update { it.copy(pinning = false) }
            }
        }
    }

    fun launch(
        sdkmanHome: String,
        workspace: ProjectWorkspaceDocument,
    ) {
        val key = workspace.reference.sdkmanRcPath
        scope.launch {
            try {
                val result =
                    withContext(launchDispatcher) {
                        terminal.launchWorkspace(sdkmanHome, workspace.projectDirectory, workspace.targets)
                    }
                mutableState.update {
                    it.copy(
                        launchMessages = it.launchMessages + (key to result.message),
                        failedLaunchKeys =
                            if (result.launched) {
                                it.failedLaunchKeys - key
                            } else {
                                it.failedLaunchKeys + key
                            },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update {
                    it.copy(
                        launchMessages =
                            it.launchMessages +
                                (key to (failure.message ?: "Unable to open scoped terminal.")),
                        failedLaunchKeys = it.failedLaunchKeys + key,
                    )
                }
            }
        }
    }

    fun close() = scope.cancel()

    companion object {
        const val PIN_WORKSPACE_MESSAGE_KEY = "<pin-workspace>"
    }
}
