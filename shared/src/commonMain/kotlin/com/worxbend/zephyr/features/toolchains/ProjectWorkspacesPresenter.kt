package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    private val refreshSlot = GenerationJobSlot()
    private val activeWorkspaces = MutableStateFlow(ActiveWorkspaces())
    private val launchingKeys = MutableStateFlow<Set<String>>(emptySet())

    fun refresh(references: List<ProjectWorkspaceReference>) {
        val request = refreshSlot.nextGeneration()
        val activeKeys = references.mapTo(hashSetOf(), ProjectWorkspaceReference::sdkmanRcPath)
        activeWorkspaces.update { current ->
            if (request >= current.generation) ActiveWorkspaces(request, activeKeys) else current
        }
        mutableState.update { current ->
            if (refreshSlot.isCurrent(request)) current.copy(loading = true) else current
        }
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
                            ZephyrLogger.warn("Unable to read project workspace ${reference.sdkmanRcPath}.", failure)
                            errors[reference.sdkmanRcPath] =
                                failure.message ?: "The project .sdkmanrc could not be read safely."
                        }
                    }
                    mutableState.update { current ->
                        if (!refreshSlot.isCurrent(request)) {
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
                        if (refreshSlot.isCurrent(request)) current.copy(loading = false) else current
                    }
                }
            }
        refreshSlot.install(request, job)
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
                val selected = service.chooseWorkspace()
                currentCoroutineContext().ensureActive()
                selected?.let { workspace ->
                    onSettingsChange {
                        it.copy(
                            projectWorkspaces =
                                (
                                    it.projectWorkspaces.filterNot { existing ->
                                        existing.sdkmanRcPath ==
                                            workspace.reference.sdkmanRcPath
                                    } +
                                        workspace.reference
                                ).sortedBy { reference -> reference.displayName.lowercase() },
                        )
                    }
                    activeWorkspaces.update { current ->
                        current.keys?.let { keys -> current.copy(keys = keys + workspace.reference.sdkmanRcPath) } ?: current
                    }
                    mutableState.update {
                        it.copy(
                            documents = it.documents + (workspace.reference.sdkmanRcPath to workspace),
                            errors =
                                it.errors - workspace.reference.sdkmanRcPath,
                            launchMessages = it.launchMessages - PIN_WORKSPACE_MESSAGE_KEY,
                            failedLaunchKeys = it.failedLaunchKeys - PIN_WORKSPACE_MESSAGE_KEY,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ZephyrLogger.warn("Unable to pin selected workspace.", failure)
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
        var admitted = false
        launchingKeys.update { active ->
            if (key in active) {
                admitted = false
                active
            } else {
                admitted = true
                active + key
            }
        }
        if (!admitted) return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result =
                        withContext(launchDispatcher) {
                            terminal.launchWorkspace(sdkmanHome, workspace.projectDirectory, workspace.targets)
                        }
                    updateLaunchStateIfActive(key) { current ->
                        current.copy(
                            launchMessages = current.launchMessages + (key to result.message),
                            failedLaunchKeys =
                                if (result.launched) {
                                    current.failedLaunchKeys - key
                                } else {
                                    current.failedLaunchKeys + key
                                },
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ZephyrLogger.warn("Unable to launch scoped terminal for workspace $key.", failure)
                    updateLaunchStateIfActive(key) { current ->
                        current.copy(
                            launchMessages =
                                current.launchMessages +
                                    (key to (failure.message ?: "Unable to open scoped terminal.")),
                            failedLaunchKeys = current.failedLaunchKeys + key,
                        )
                    }
                }
            }
        job.invokeOnCompletion { launchingKeys.update { it - key } }
        job.start()
    }

    private fun updateLaunchStateIfActive(
        key: String,
        transform: (ProjectWorkspacesState) -> ProjectWorkspacesState,
    ) {
        mutableState.update { current ->
            val keys = activeWorkspaces.value.keys
            if (keys != null && key !in keys) {
                current
            } else {
                transform(current)
            }
        }
    }

    fun close() = scope.cancel()

    private data class ActiveWorkspaces(
        val generation: Long = -1L,
        val keys: Set<String>? = null,
    )

    companion object {
        const val PIN_WORKSPACE_MESSAGE_KEY = "<pin-workspace>"
    }
}
