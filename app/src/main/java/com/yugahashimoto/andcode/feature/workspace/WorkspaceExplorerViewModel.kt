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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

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
)

class WorkspaceExplorerViewModel(
    private val backend: OpenCodeBackend,
    workspace: WorkspaceRef,
    fileActions: Boolean = false,
) : ViewModel() {
    private val mutableState =
        MutableStateFlow(
            WorkspaceExplorerUiState(
                workspace = workspace,
                currentPath = WorkspaceFolders.normalize(workspace.path),
                fileActions = fileActions,
            ),
        )
    val state: StateFlow<WorkspaceExplorerUiState> = mutableState.asStateFlow()

    private var directoryJob: Job? = null
    private var directoryGeneration: Long = 0L
    private var searchJob: Job? = null
    private var searchGeneration: Long = 0L
    private var changesJob: Job? = null
    private var changesGeneration: Long = 0L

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

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
        runCatching(block).onFailure { error ->
            if (error is CancellationException) throw error
        }

    private companion object {
        const val SEARCH_FILE_LIMIT = 100
    }
}
