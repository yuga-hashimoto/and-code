package com.yugahashimoto.andcode.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.util.isNonGitWorkspaceError
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.ProjectActionOutcome
import com.yugahashimoto.andcode.runtime.local.ProjectActionResult
import com.yugahashimoto.andcode.runtime.local.WorkspaceGitCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class WorkspaceExplorerUiState(
    val workspace: WorkspaceRef,
    val currentPath: String = WorkspaceFolders.GUEST_ROOT,
    val files: List<OpenCodeFileNode> = emptyList(),
    val searchQuery: String = "",
    val textMatches: List<OpenCodeSearchMatch> = emptyList(),
    val fileMatches: List<String> = emptyList(),
    val vcsInfo: OpenCodeVcsInfo? = null,
    val changes: List<OpenCodeFileChange> = emptyList(),
    val diff: List<OpenCodeFileChange> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val isSearching: Boolean = false,
    val isLoadingChanges: Boolean = false,
    val error: String? = null,
    /** True when files are on this device, so they can be shared, saved to the phone or deleted. */
    val fileActions: Boolean = false,
    /** The folder backup or restore running, or just finished. */
    val archive: ArchiveStatus? = null,
    /** True when pull, push and branch changes can run here: the files are on this device. */
    val gitActions: Boolean = false,
    val branches: List<String> = emptyList(),
    /** The Git step running now, if any; only one runs at a time. */
    val gitRunning: GitAction? = null,
    /** How the last Git step ended, until the user dismisses it. */
    val gitResult: GitResult? = null,
)

enum class GitAction { PULL, PUSH, SWITCH, CREATE }

/** Runner-level reason a Git step could not finish, when Git itself did not exit normally. */
enum class GitFailureReason { TIMED_OUT, NOT_INSTALLED, START_FAILED }

/** [output] is the end of what Git printed, or the runner's start-failure detail when Git could not start. */
data class GitResult(
    val action: GitAction,
    val succeeded: Boolean,
    val output: String,
    val failureReason: GitFailureReason? = null,
)

sealed interface ArchiveStatus {
    data object Exporting : ArchiveStatus

    data object Importing : ArchiveStatus

    /** [skipped] entries could not go into the ZIP. */
    data class Exported(val skipped: Int) : ArchiveStatus

    data class Imported(val folder: String) : ArchiveStatus

    data object Failed : ArchiveStatus
}

class WorkspaceExplorerViewModel(
    private val backend: OpenCodeBackend,
    workspace: WorkspaceRef,
    fileActions: Boolean = false,
    /**
     * Runs a Git script in a workspace folder and returns how it ended: the project action runner in
     * the app. Null for a runtime whose files are not on this device, which hides the Git steps.
     */
    private val gitRunner: (suspend (script: String, directory: String) -> ProjectActionResult)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutableState =
        MutableStateFlow(
            WorkspaceExplorerUiState(
                workspace = workspace,
                currentPath = WorkspaceFolders.normalize(workspace.path),
                fileActions = fileActions,
                gitActions = gitRunner != null,
            ),
        )
    val state: StateFlow<WorkspaceExplorerUiState> = mutableState.asStateFlow()

    private var directoryJob: Job? = null
    private var directoryGeneration: Long = 0L
    private var searchJob: Job? = null
    private var searchGeneration: Long = 0L
    private var changesJob: Job? = null
    private var changesGeneration: Long = 0L
    private var gitJob: Job? = null
    private var branchesJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        loadDirectory(mutableState.value.currentPath)
        refreshChanges()
    }

    fun open(node: OpenCodeFileNode) {
        if (node.type == "directory") {
            loadDirectory(WorkspaceFolders.normalize(node.absolute))
        }
    }

    fun navigateUp() {
        val path = mutableState.value.currentPath
        val parent = WorkspaceFolders.parentOf(path)
        if (parent == path) return
        loadDirectory(parent)
    }

    /**
     * The file behind [node] in the folder being browsed, as a file on this device, or null when the
     * backend cannot give one. [node]'s path is relative to [WorkspaceExplorerUiState.currentPath].
     */
    suspend fun localFile(node: OpenCodeFileNode): File? =
        runCatchingCancellable { backend.localFile(mutableState.value.currentPath, node.path) }.getOrNull()

    /** Writes [directory] as a ZIP to the stream [open] returns. */
    fun exportZip(
        directory: String,
        open: () -> OutputStream?,
    ) = runArchive(ArchiveStatus.Exporting, directory) { folder, checkActive ->
        val output = open() ?: throw IOException("Cannot write there")
        ArchiveStatus.Exported(FolderArchive.export(folder, output, checkActive))
    }

    /** Unpacks the ZIP [open] returns into a new folder inside [directory]. */
    fun importZip(
        directory: String,
        name: String,
        open: () -> InputStream?,
    ) = runArchive(ArchiveStatus.Importing, directory) { folder, checkActive ->
        val input = open() ?: throw IOException("Cannot read that file")
        ArchiveStatus.Imported(input.use { FolderArchive.import(it, folder, name, checkActive) }.name)
    }

    fun dismissArchiveStatus() {
        mutableState.update { it.copy(archive = null) }
    }

    private fun runArchive(
        running: ArchiveStatus,
        directory: String,
        block: (File, () -> Unit) -> ArchiveStatus,
    ) {
        val current = mutableState.value.archive
        if (current == ArchiveStatus.Exporting || current == ArchiveStatus.Importing) return
        mutableState.update { it.copy(archive = running) }
        viewModelScope.launch {
            val result =
                runCatchingCancellable {
                    val folder = backend.localDirectory(directory) ?: throw IOException("Folder not found")
                    withContext(ioDispatcher) { block(folder) { ensureActive() } }
                }.getOrDefault(ArchiveStatus.Failed)
            mutableState.update { it.copy(archive = result) }
            if (result is ArchiveStatus.Imported && mutableState.value.currentPath == directory) {
                loadDirectory(directory)
                refreshChanges()
            }
        }
    }

    fun delete(node: OpenCodeFileNode) {
        val path = mutableState.value.currentPath
        viewModelScope.launch {
            runCatchingCancellable { backend.deleteFile(path, node.path) }
                .onSuccess {
                    if (mutableState.value.currentPath == path) loadDirectory(path)
                    refreshChanges()
                }
                .onFailure { error ->
                    mutableState.update { it.copy(error = error.safeMessage("Could not delete ${node.name}")) }
                }
        }
    }

    fun search(query: String) {
        searchJob?.cancel()
        val generation = ++searchGeneration
        val normalized = query.trim()
        mutableState.update {
            it.copy(
                searchQuery = query,
                isSearching = normalized.isNotEmpty(),
                textMatches = if (normalized.isEmpty()) emptyList() else it.textMatches,
                fileMatches = if (normalized.isEmpty()) emptyList() else it.fileMatches,
                error = null,
            )
        }
        if (normalized.isEmpty()) return

        searchJob =
            viewModelScope.launch {
                val directory = mutableState.value.workspace.path
                val result =
                    coroutineScope {
                        val text = async { runCatchingCancellable { backend.searchText(directory, normalized) } }
                        val files =
                            async {
                                runCatchingCancellable {
                                    backend.findFiles(
                                        directory = directory,
                                        query = normalized,
                                        includeDirectories = false,
                                        type = "file",
                                        limit = SEARCH_FILE_LIMIT,
                                    )
                                }
                            }
                        text.await() to files.await()
                    }
                val error = result.first.exceptionOrNull() ?: result.second.exceptionOrNull()
                mutableState.update { state ->
                    if (generation != searchGeneration) {
                        state
                    } else {
                        state.copy(
                            textMatches = result.first.getOrDefault(emptyList()),
                            fileMatches = result.second.getOrDefault(emptyList()),
                            isSearching = false,
                            error = error?.safeMessage("OpenCode workspace operation failed"),
                        )
                    }
                }
            }
    }

    fun refreshChanges() {
        loadBranches()
        changesJob?.cancel()
        val generation = ++changesGeneration
        mutableState.update { it.copy(isLoadingChanges = true, error = null) }
        changesJob =
            viewModelScope.launch {
                val directory = mutableState.value.workspace.path
                val result =
                    coroutineScope {
                        val info = async { runCatchingCancellable { backend.vcsInfo(directory) } }
                        val status = async { runCatchingCancellable { backend.vcsStatus(directory) } }
                        val diff = async { runCatchingCancellable { backend.vcsDiff(directory) } }
                        Triple(info.await(), status.await(), diff.await())
                    }
                val error =
                    result.first.exceptionOrNull()
                        ?: result.second.exceptionOrNull()
                        ?: result.third.exceptionOrNull()
                mutableState.update { state ->
                    if (generation != changesGeneration) {
                        state
                    } else {
                        state.copy(
                            vcsInfo = result.first.getOrNull(),
                            changes = result.second.getOrDefault(emptyList()),
                            diff = result.third.getOrDefault(emptyList()),
                            isLoadingChanges = false,
                            error =
                                error
                                    ?.takeUnless(Throwable::isNonGitWorkspaceError)
                                    ?.safeMessage("OpenCode workspace operation failed"),
                        )
                    }
                }
            }
    }

    private fun loadDirectory(path: String) {
        directoryJob?.cancel()
        val generation = ++directoryGeneration
        mutableState.update {
            it.copy(
                currentPath = path,
                files = emptyList(),
                isLoadingFiles = true,
                error = null,
            )
        }
        directoryJob =
            viewModelScope.launch {
                runCatchingCancellable { backend.listFiles(path, ".") }
                    .onSuccess { files ->
                        val sorted =
                            files.sortedWith(
                                compareBy<OpenCodeFileNode> { node -> node.type != "directory" }
                                    .thenBy { node -> node.name.lowercase() },
                            )
                        mutableState.update { state ->
                            if (generation != directoryGeneration || state.currentPath != path) {
                                state
                            } else {
                                state.copy(
                                    files = sorted,
                                    isLoadingFiles = false,
                                )
                            }
                        }
                    }
                    .onFailure { error ->
                        mutableState.update { state ->
                            if (generation != directoryGeneration || state.currentPath != path) {
                                state
                            } else {
                                state.copy(
                                    isLoadingFiles = false,
                                    error = error.safeMessage("OpenCode workspace operation failed"),
                                )
                            }
                        }
                    }
            }
    }

    fun pull() = runGit(GitAction.PULL, WorkspaceGitCommands.PULL_SCRIPT)

    fun push() = runGit(GitAction.PUSH, WorkspaceGitCommands.PUSH_SCRIPT)

    fun switchBranch(branch: String) {
        if (!WorkspaceGitCommands.isPlausibleBranchName(branch) || branch == mutableState.value.vcsInfo?.branch) return
        runGit(GitAction.SWITCH, WorkspaceGitCommands.switchScript(branch))
    }

    fun createBranch(name: String) {
        val branch = name.trim()
        if (!WorkspaceGitCommands.isPlausibleBranchName(branch)) {
            mutableState.update { it.copy(gitResult = GitResult(GitAction.CREATE, succeeded = false, output = "")) }
            return
        }
        runGit(GitAction.CREATE, WorkspaceGitCommands.createScript(branch))
    }

    fun dismissGitResult() {
        mutableState.update { it.copy(gitResult = null) }
    }

    private fun loadBranches() {
        val runner = gitRunner ?: return
        // Only the newest list counts: an older run finishing late would hide a branch just created.
        branchesJob?.cancel()
        branchesJob =
            viewModelScope.launch {
                val directory = mutableState.value.workspace.path
                val result = runCatchingCancellable { runner(WorkspaceGitCommands.BRANCHES_SCRIPT, directory) }.getOrNull()
                val branches =
                    result
                        ?.takeIf { it.outcome == ProjectActionOutcome.Exited(0) }
                        ?.let { WorkspaceGitCommands.parseBranches(it.output) }
                        .orEmpty()
                mutableState.update { it.copy(branches = branches) }
            }
    }

    /** Runs one Git step, then reloads the files, the branch and the changes, which the step may have moved. */
    private fun runGit(
        action: GitAction,
        script: String,
    ) {
        val runner = gitRunner ?: return
        if (gitJob?.isActive == true) return
        mutableState.update { it.copy(gitRunning = action, gitResult = null) }
        gitJob =
            viewModelScope.launch {
                val directory = mutableState.value.workspace.path
                val result = runCatchingCancellable { runner(script, directory) }
                val outcome = result.getOrNull()
                val failureReason =
                    when (outcome?.outcome) {
                        ProjectActionOutcome.TimedOut -> GitFailureReason.TIMED_OUT
                        ProjectActionOutcome.NotInstalled -> GitFailureReason.NOT_INSTALLED
                        is ProjectActionOutcome.StartFailed -> GitFailureReason.START_FAILED
                        is ProjectActionOutcome.Exited, null -> null
                    }
                val rawOutput =
                    when (val actionOutcome = outcome?.outcome) {
                        is ProjectActionOutcome.StartFailed ->
                            outcome.output.ifBlank { actionOutcome.detail.orEmpty() }
                        else ->
                            outcome?.output ?: result.exceptionOrNull()?.safeMessage("Git failed").orEmpty()
                    }
                val gitResult =
                    GitResult(
                        action = action,
                        succeeded = outcome?.outcome == ProjectActionOutcome.Exited(0),
                        output = rawOutput.trim().takeLast(GIT_OUTPUT_CHARACTERS),
                        failureReason = failureReason,
                    )
                mutableState.update { it.copy(gitRunning = null, gitResult = gitResult) }
                refresh()
            }
    }

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
        runCatching(block).onFailure { error ->
            if (error is CancellationException) throw error
        }

    private companion object {
        const val SEARCH_FILE_LIMIT = 100

        /** Enough of Git's message to read why a pull or push failed, short enough for the card. */
        const val GIT_OUTPUT_CHARACTERS = 600
    }
}
