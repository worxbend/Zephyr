package com.worxbend.zephyr.features.toolchains

import com.worxbend.zephyr.application.GenerationJobSlot
import com.worxbend.zephyr.data.ProjectToolchainService
import com.worxbend.zephyr.data.ProjectWorkspaceDocument
import com.worxbend.zephyr.data.TerminalLauncher
import com.worxbend.zephyr.features.childPresenterScope
import com.worxbend.zephyr.features.launchPresenterWork
import com.worxbend.zephyr.features.messageOr
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.settings.AppSettings
import com.worxbend.zephyr.settings.ProjectWorkspaceReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ProjectWorkspacesState(
    val documents: Map<String, ProjectWorkspaceDocument> = emptyMap(),
    val errors: Map<String, String> = emptyMap(),
    val launchMessages: Map<String, String> = emptyMap(),
    val loading: Boolean = false,
    val pinning: Boolean = false,
    val failedLaunchKeys: Set<String> = emptySet(),
    val launchingKeys: Set<String> = emptySet(),
)

class ProjectWorkspacesPresenter(
    private val service: ProjectToolchainService,
    private val terminal: TerminalLauncher,
    parentScope: CoroutineScope,
    private val launchDispatcher: CoroutineDispatcher? = Dispatchers.Default,
) {
    private val scope = childPresenterScope(parentScope)
    private val mutableState = MutableStateFlow(ProjectWorkspacesState())
    val state = mutableState.asStateFlow()
    private val refreshSlot = GenerationJobSlot()
    private val activeWorkspaces = MutableStateFlow(ActiveWorkspaces())

    /** The last pin whose settings change has not yet been observed by a published refresh. */
    private val pendingPin = MutableStateFlow<PinnedWorkspace?>(null)

    fun refresh(references: List<ProjectWorkspaceReference>) {
        if (!scope.isActive) return
        val request = refreshSlot.nextGeneration()
        val activeKeys = references.mapTo(hashSetOf(), ProjectWorkspaceReference::sdkmanRcPath)
        val currentPin = pendingPin.value
        // The pin's own settings change: its document was read moments ago, so do not read it again.
        val reusedPin = currentPin?.takeIf { it.landedIn(references, activeKeys) }
        if (reusedPin != null) {
            pendingPin.compareAndSet(reusedPin, null)
        }
        val entryCarriedPin =
            if (reusedPin == null) {
                currentPin?.takeIf { it.supersedes(request, references, activeKeys) }
            } else {
                null
            }
        val effectiveEntryKeys = entryCarriedPin?.let { activeKeys + it.key } ?: activeKeys
        activeWorkspaces.update { current ->
            if (request >= current.generation) ActiveWorkspaces(request, effectiveEntryKeys, references) else current
        }
        mutableState.update { current ->
            if (refreshSlot.isCurrent(request)) current.copy(loading = true) else current
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val documents = mutableMapOf<String, ProjectWorkspaceDocument>()
                val errors = mutableMapOf<String, String>()
                references.forEach { reference ->
                    currentCoroutineContext().ensureActive()
                    if (reusedPin != null && reference.sdkmanRcPath == reusedPin.key) {
                        documents[reference.sdkmanRcPath] = reusedPin.document
                        return@forEach
                    }
                    try {
                        documents[reference.sdkmanRcPath] = service.readWorkspace(reference)
                    } catch (
                        cancelled: CancellationException,
                    ) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (!scope.isActive || !isActive) return@launch
                        ZephyrLogger.warn("Unable to read project workspace ${reference.sdkmanRcPath}.", failure)
                        errors[reference.sdkmanRcPath] = failure.messageOr("The project .sdkmanrc could not be read safely.")
                    }
                }
                currentCoroutineContext().ensureActive()
                val pin = pendingPin.value
                val carriedPin = pin?.takeIf { it.supersedes(request, references, activeKeys) }
                val retainedKeys = carriedPin?.let { activeKeys + it.key } ?: activeKeys
                var published = false
                mutableState.update { current ->
                    published = refreshSlot.isCurrent(request)
                    if (!published) {
                        current
                    } else {
                        val retainedMessages =
                            current.launchMessages.filterKeys { key ->
                                key == PIN_WORKSPACE_MESSAGE_KEY || key in retainedKeys
                            }
                        val retainedFailures =
                            current.failedLaunchKeys.filterTo(linkedSetOf()) { key ->
                                key == PIN_WORKSPACE_MESSAGE_KEY || key in retainedKeys
                            }
                        current.copy(
                            documents = carriedPin?.let { documents + (it.key to it.document) } ?: documents.toMap(),
                            errors = carriedPin?.let { errors - it.key } ?: errors.toMap(),
                            launchMessages = retainedMessages,
                            failedLaunchKeys = retainedFailures,
                        )
                    }
                }
                if (published && carriedPin != null) {
                    activeWorkspaces.update { current ->
                        if (current.generation == request) {
                            current.copy(keys = current.keys?.let { it + carriedPin.key } ?: retainedKeys)
                        } else {
                            current
                        }
                    }
                }
                // Settings have caught up with (or moved past) the pin, so later refreshes read from disk.
                if (published && pin != null && carriedPin == null) pendingPin.compareAndSet(pin, null)
            }
        job.invokeOnCompletion {
            mutableState.update { current ->
                if (refreshSlot.isCurrent(request)) current.copy(loading = false) else current
            }
        }
        if (refreshSlot.install(request, job)) {
            job.start()
        }
    }

    fun pin(onSettingsChange: ((AppSettings) -> AppSettings) -> Unit) {
        scope.launchPresenterWork(
            state = mutableState,
            failureLog = "Unable to pin selected workspace.",
            fallbackMessage = "Unable to pin the selected .sdkmanrc.",
            admit = { current ->
                if (current.pinning || current.loading) {
                    null
                } else {
                    current.copy(
                        pinning = true,
                        launchMessages = current.launchMessages - PIN_WORKSPACE_MESSAGE_KEY,
                        failedLaunchKeys = current.failedLaunchKeys - PIN_WORKSPACE_MESSAGE_KEY,
                    )
                }
            },
            onFailure = { current, message ->
                current.copy(
                    launchMessages = current.launchMessages + (PIN_WORKSPACE_MESSAGE_KEY to message),
                    failedLaunchKeys = current.failedLaunchKeys + PIN_WORKSPACE_MESSAGE_KEY,
                )
            },
            release = { it.copy(pinning = false) },
        ) {
            val selected = service.chooseWorkspace()
            currentCoroutineContext().ensureActive()
            selected?.let { workspace -> commitPin(workspace, onSettingsChange) }
        }
    }

    /**
     * Publishes [workspace] and requests its settings change. The settings write lands asynchronously, so a
     * refresh may still run with the pre-pin reference list, or may already be reading when this commits;
     * [pendingPin] keeps either from clobbering the pinned document until a refresh observes the change.
     */
    private fun commitPin(
        workspace: ProjectWorkspaceDocument,
        onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    ) {
        val key = workspace.reference.sdkmanRcPath
        pendingPin.value =
            PinnedWorkspace(
                document = workspace,
                generation = refreshSlot.currentGeneration,
                baseline = activeWorkspaces.value.references,
            )
        onSettingsChange {
            it.copy(
                projectWorkspaces =
                    (it.projectWorkspaces.filterNot { existing -> existing.sdkmanRcPath == key } + workspace.reference)
                        .sortedBy { reference -> reference.displayName.lowercase() },
            )
        }
        activeWorkspaces.update { current ->
            current.keys?.let { keys -> current.copy(keys = keys + key) } ?: current
        }
        mutableState.update {
            it.copy(
                documents = it.documents + (key to workspace),
                errors = it.errors - key,
                launchMessages = it.launchMessages - PIN_WORKSPACE_MESSAGE_KEY,
                failedLaunchKeys = it.failedLaunchKeys - PIN_WORKSPACE_MESSAGE_KEY,
            )
        }
    }

    fun remove(
        sdkmanRcPath: String,
        onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    ) {
        if (!scope.isActive || mutableState.value.pinning) return
        pendingPin.update { current -> if (current?.key == sdkmanRcPath) null else current }
        onSettingsChange {
            it.copy(
                projectWorkspaces =
                    it.projectWorkspaces.filterNot { workspace ->
                        workspace.sdkmanRcPath == sdkmanRcPath
                    },
            )
        }
    }

    fun launch(
        sdkmanHome: String,
        workspace: ProjectWorkspaceDocument,
    ) {
        val key = workspace.reference.sdkmanRcPath
        scope.launchPresenterWork(
            state = mutableState,
            failureLog = "Unable to launch scoped terminal for workspace $key.",
            fallbackMessage = "Unable to open scoped terminal.",
            admit = { current ->
                if (key in current.launchingKeys) null else current.copy(launchingKeys = current.launchingKeys + key)
            },
            onFailure = { current, message ->
                current.ifLaunchActive(key) {
                    it.copy(
                        launchMessages = it.launchMessages + (key to message),
                        failedLaunchKeys = it.failedLaunchKeys + key,
                    )
                }
            },
            release = { it.copy(launchingKeys = it.launchingKeys - key) },
        ) {
            val result =
                if (launchDispatcher != null) {
                    withContext(launchDispatcher) {
                        terminal.launchWorkspaceAsync(sdkmanHome, workspace.projectDirectory, workspace.targets)
                    }
                } else {
                    terminal.launchWorkspaceAsync(sdkmanHome, workspace.projectDirectory, workspace.targets)
                }
            currentCoroutineContext().ensureActive()
            mutableState.update { current ->
                current.ifLaunchActive(key) {
                    it.copy(
                        launchMessages = it.launchMessages + (key to result.message),
                        failedLaunchKeys = if (result.launched) it.failedLaunchKeys - key else it.failedLaunchKeys + key,
                    )
                }
            }
        }
    }

    /** Launch feedback is dropped for a workspace that the latest refresh no longer lists. */
    private fun ProjectWorkspacesState.ifLaunchActive(
        key: String,
        transform: (ProjectWorkspacesState) -> ProjectWorkspacesState,
    ): ProjectWorkspacesState {
        val keys = activeWorkspaces.value.keys
        return if (keys != null && key !in keys) this else transform(this)
    }

    fun close() = scope.cancel()

    private data class ActiveWorkspaces(
        val generation: Long = -1L,
        val keys: Set<String>? = null,
        val references: List<ProjectWorkspaceReference>? = null,
    )

    private class PinnedWorkspace(
        val document: ProjectWorkspaceDocument,
        /** Refresh generation current at commit: refreshes requested up to it started before the pin. */
        val generation: Long,
        /** Reference list of the latest refresh at commit, i.e. the settings before the pin lands. */
        val baseline: List<ProjectWorkspaceReference>?,
    ) {
        val key: String get() = document.reference.sdkmanRcPath

        /**
         * [references] include this pin and differ from [baseline]: they are this pin's settings change.
         * An unchanged list that already contained the workspace is a re-pin, and refreshing it re-reads.
         */
        fun landedIn(
            references: List<ProjectWorkspaceReference>,
            keys: Set<String>,
        ): Boolean = key in keys && references != baseline

        /**
         * Whether a refresh of [references] requested at [request] must still publish this document: it
         * started before the pin committed, or it still uses the pre-pin reference list.
         */
        fun supersedes(
            request: Long,
            references: List<ProjectWorkspaceReference>,
            keys: Set<String>,
        ): Boolean = request <= generation || (key !in keys && (baseline == null || references == baseline))
    }

    companion object {
        const val PIN_WORKSPACE_MESSAGE_KEY = "<pin-workspace>"
    }
}
