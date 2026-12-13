package com.yugahashimoto.andcode.feature.actions

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.runtime.local.ProjectActionOutcome
import com.yugahashimoto.andcode.runtime.local.ProjectActionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A question to answer before an action runs. */
sealed interface ProjectActionPrompt {
    val action: ProjectAction

    /**
     * The project's actions file is new or changed since the user last agreed to it. Every command
     * in it is shown, not only the tapped one: agreeing trusts the whole file.
     */
    data class Trust(
        override val action: ProjectAction,
        val projectPath: String,
        val fileHash: String,
        val commands: List<ProjectAction>,
    ) : ProjectActionPrompt

    /** The action asked for `"confirm": true`; [command] is what will run. */
    data class Confirm(
        override val action: ProjectAction,
        val projectPath: String,
        val command: String,
    ) : ProjectActionPrompt
}

sealed interface ProjectActionRunStatus {
    data object Running : ProjectActionRunStatus

    data object Stopped : ProjectActionRunStatus

    data class Finished(val outcome: ProjectActionOutcome) : ProjectActionRunStatus
}

/** The output sheet of one non-interactive run. */
data class ProjectActionRunState(
    val label: String,
    val command: String,
    val output: String = "",
    val truncated: Boolean = false,
    val status: ProjectActionRunStatus = ProjectActionRunStatus.Running,
)

/** An interactive action asks the app to open the Terminal in [directory] and type [command] there. */
data class ProjectActionTerminalRequest(
    val directory: String,
    val command: String,
)

data class ProjectActionsUiState(
    /** The project the rows belong to: the chat's session directory or selected workspace. */
    val directory: String? = null,
    /** Global actions first, then the project's, in file order. */
    val actions: List<ProjectAction> = emptyList(),
    /** The project has an actions file that could not be read; the panel shows one error row. */
    val projectFileMalformed: Boolean = false,
    /** Hash of the project file the project rows were read from; null when there is none. */
    val projectFileHash: String? = null,
    val prompt: ProjectActionPrompt? = null,
    val run: ProjectActionRunState? = null,
    val terminalRequest: ProjectActionTerminalRequest? = null,
)

/**
 * Lists the project actions for the chat's Tools panel and runs them (issue #469).
 *
 * Safety, as agreed in the issue: a project's `.and-code/actions.json` comes from whatever repository
 * was cloned, so nothing from it runs until the user has seen and accepted that exact file, and every
 * change to it asks again ([ProjectActionTrust]). The file is read again when a row is tapped, so the
 * check is against what is on disk then, not what was listed when the panel opened. Global actions
 * come from the app's own settings and never ask. Only one sheet run happens at a time.
 */
class ProjectActionsViewModel(
    private val readProjectFile: (projectPath: String) -> ProjectActionsFile?,
    private val globalActionsJson: () -> String,
    private val trustStore: ProjectActionTrustStore,
    /**
     * Runs a command in a project folder, passing on its output so far:
     * [ProjectActionRunner.run][com.yugahashimoto.andcode.runtime.local.ProjectActionRunner.run] in the app.
     */
    private val executor: suspend (command: String, directory: String, onOutput: (String) -> Unit) -> ProjectActionResult,
    /** A run is real work on the runtime, like a terminal shell; the lease keeps the device awake. */
    private val runtimeWork: RuntimeWorkTracker,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow(ProjectActionsUiState())
    val state: StateFlow<ProjectActionsUiState> = _state.asStateFlow()

    private var refreshJob: Job? = null
    private var selectJob: Job? = null
    private var runJob: Job? = null
    private var loadGeneration: Long = 0L

    /** Reads the actions for [directory]; called when the Tools panel opens or the project changes. */
    fun refresh(directory: String?) {
        val generation = ++loadGeneration
        refreshJob?.cancel()
        selectJob?.cancel()
        selectJob = null
        val target = directory?.takeIf { it.isNotBlank() }
        if (target == null || target != _state.value.directory) {
            _state.update {
                it.copy(
                    directory = null,
                    actions = emptyList(),
                    projectFileMalformed = false,
                    projectFileHash = null,
                    prompt = null,
                )
            }
        }
        if (target == null) return
        refreshJob = viewModelScope.launch { load(target, generation) }
    }

    private suspend fun load(
        directory: String,
        generation: Long,
    ): ProjectActionsFile? {
        val (file, global) = withContext(ioDispatcher) { readProjectFile(directory) to globalActionsJson() }
        if (generation != loadGeneration) return null
        val globalActions =
            when (val parsed = ProjectActionsParser.parse(global, ProjectActionSource.GLOBAL)) {
                is ProjectActionsParse.Parsed -> parsed.actions
                is ProjectActionsParse.Malformed -> {
                    // Settings refuses to save such a list; this is only a list stored before a format change.
                    runCatching { Log.w(TAG, "Global project actions are malformed: ${parsed.reason}") }
                    emptyList()
                }
            }
        val projectParse = file?.let { ProjectActionsParser.parse(it.text, ProjectActionSource.PROJECT) }
        val projectActions = (projectParse as? ProjectActionsParse.Parsed)?.actions.orEmpty()
        _state.update {
            it.copy(
                directory = directory,
                actions = globalActions + projectActions,
                projectFileMalformed = projectParse is ProjectActionsParse.Malformed,
                projectFileHash = file?.hash,
            )
        }
        return file
    }

    /** A row was tapped. */
    fun select(action: ProjectAction) {
        val current = _state.value
        val directory = current.directory ?: return
        if (current.run?.status == ProjectActionRunStatus.Running || current.prompt != null || selectJob?.isActive == true) return
        if (action.source != ProjectActionSource.PROJECT) {
            dispatchSelected(action, directory)
            return
        }
        val generation = ++loadGeneration
        refreshJob?.cancel()
        selectJob =
            viewModelScope.launch {
                val listedHash = current.projectFileHash
                val file = load(directory, generation)
                if (generation != loadGeneration) return@launch
                // The file changed after the panel listed it: the rows are now up to date, and the
                // tapped one may not even exist any more. The user taps again on what they now see.
                if (file == null || file.hash != listedHash || action !in _state.value.actions) return@launch
                if (ProjectActionTrust.needsPrompt(action, file.hash, trustStore.trustedHash(directory))) {
                    val commands = _state.value.actions.filter { it.source == ProjectActionSource.PROJECT }
                    _state.update { it.copy(prompt = ProjectActionPrompt.Trust(action, directory, file.hash, commands)) }
                    return@launch
                }
                dispatchSelected(action, directory)
            }
    }

    private fun dispatchSelected(
        action: ProjectAction,
        directory: String,
    ) {
        if (action.confirm) {
            val command = ProjectActionCommand.resolve(action.command, directory)
            _state.update { it.copy(prompt = ProjectActionPrompt.Confirm(action, directory, command)) }
        } else {
            execute(action, directory)
        }
    }

    /**
     * The user trusts the file shown in the prompt. That answer also stands for this one tap, so an
     * action with `confirm` is not asked about twice in a row.
     */
    fun acceptTrust() {
        val prompt = _state.value.prompt as? ProjectActionPrompt.Trust ?: return
        trustStore.trust(prompt.projectPath, prompt.fileHash)
        _state.update { it.copy(prompt = null) }
        execute(prompt.action, prompt.projectPath)
    }

    fun confirm() {
        val prompt = _state.value.prompt as? ProjectActionPrompt.Confirm ?: return
        _state.update { it.copy(prompt = null) }
        execute(prompt.action, prompt.projectPath)
    }

    fun dismissPrompt() {
        _state.update { it.copy(prompt = null) }
    }

    private fun execute(
        action: ProjectAction,
        directory: String,
    ) {
        val command = ProjectActionCommand.resolve(action.command, directory)
        if (action.interactive) {
            _state.update { it.copy(terminalRequest = ProjectActionTerminalRequest(directory, command)) }
            return
        }
        if (runJob?.isActive == true) return
        _state.update { it.copy(run = ProjectActionRunState(label = action.label, command = command)) }
        runJob =
            viewModelScope.launch {
                val lease = runtimeWork.acquire(LEASE_TAG)
                try {
                    val result =
                        executor(command, directory) { output ->
                            _state.update { state -> state.copy(run = state.run?.copy(output = output)) }
                        }
                    _state.update { state ->
                        state.copy(
                            run =
                                state.run?.copy(
                                    output = result.output,
                                    truncated = result.truncated,
                                    status = ProjectActionRunStatus.Finished(result.outcome),
                                ),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    _state.update { state -> state.copy(run = state.run?.copy(status = ProjectActionRunStatus.Stopped)) }
                    throw cancelled
                } finally {
                    lease.release()
                }
            }
    }

    /** The sheet's Stop button: kills the command, keeping what it printed on screen. */
    fun stop() {
        runJob?.cancel()
    }

    /** Closes the output sheet; a running command has to be stopped first. */
    fun dismissRun() {
        if (_state.value.run?.status == ProjectActionRunStatus.Running) return
        _state.update { it.copy(run = null) }
    }

    /** The app opened the Terminal for [ProjectActionsUiState.terminalRequest]. */
    fun consumeTerminalRequest() {
        _state.update { it.copy(terminalRequest = null) }
    }

    override fun onCleared() {
        refreshJob?.cancel()
        selectJob?.cancel()
        runJob?.cancel()
    }

    private companion object {
        const val TAG = "ProjectActions"
        const val LEASE_TAG = "project-action"
    }
}
