package com.yugahashimoto.andcode.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.data.repository.MessageSearchHit
import com.yugahashimoto.andcode.data.repository.MessageSearchRepository
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MessageSearchUiState(
    val query: String = "",
    /** Whether archived chats are searched too; off by default, as the drawer shows only active chats. */
    val includeArchived: Boolean = false,
    val hits: List<MessageSearchHit> = emptyList(),
    val searched: Int = 0,
    val total: Int = 0,
    val searching: Boolean = false,
)

/**
 * Backs the search screen. Each change of the query cancels the search in flight and starts a new
 * one after a short pause, so typing does not read every chat per keystroke. Turning
 * [MessageSearchUiState.includeArchived] on or off searches again at once.
 */
class MessageSearchViewModel(
    private val repository: MessageSearchRepository,
    private val activeChats: () -> List<RuntimeSessionRef>,
    /** Every runtime's archived chats, read only while [MessageSearchUiState.includeArchived] is on. */
    private val archivedChats: suspend () -> List<RuntimeSessionRef> = { emptyList() },
    initialQuery: String = "",
    private val debounceMillis: Long = DEBOUNCE_MILLIS,
) : ViewModel() {
    private val mutableState = MutableStateFlow(MessageSearchUiState(query = initialQuery))
    val state: StateFlow<MessageSearchUiState> = mutableState.asStateFlow()
    private var job: Job? = null

    /**
     * The archived chats, read once each time the toggle is turned on rather than per query:
     * listing them can mean a remote server or several pages of Codex threads, and they do not
     * change while the user types. Held in the view model's scope, so a query typed while the list
     * is still being read does not start the read over.
     */
    private var archived: Deferred<List<RuntimeSessionRef>>? = null

    init {
        if (initialQuery.isNotBlank()) restart(immediately = true)
    }

    fun setQuery(query: String) {
        if (query == mutableState.value.query) return
        // The old results go at once: left up, they would be highlighted against the new text.
        mutableState.update { it.copy(query = query, hits = emptyList(), searched = 0, total = 0, searching = query.isNotBlank()) }
        restart()
    }

    fun setIncludeArchived(include: Boolean) {
        if (include == mutableState.value.includeArchived) return
        archived?.cancel()
        archived = if (include) viewModelScope.async(start = CoroutineStart.LAZY) { readArchivedChats() } else null
        mutableState.update { it.copy(includeArchived = include) }
        restart(immediately = true)
    }

    /** The archived chats, or none when they cannot be read: the active chats are still searched. */
    private suspend fun readArchivedChats(): List<RuntimeSessionRef> =
        try {
            archivedChats()
        } catch (_: Exception) {
            // Turning the toggle off cancels this read, and that ends it. Any other failure, a
            // timeout inside the read included, is a read that found nothing: rethrown, it would
            // leave every search while the toggle is on stuck waiting for it.
            currentCoroutineContext().ensureActive()
            emptyList()
        }

    private fun restart(immediately: Boolean = false) {
        job?.cancel()
        val query = mutableState.value.query
        if (query.isBlank()) {
            mutableState.update { it.copy(hits = emptyList(), searched = 0, total = 0, searching = false) }
            return
        }
        job =
            viewModelScope.launch {
                if (!immediately) delay(debounceMillis)
                mutableState.update { it.copy(searching = true) }
                val archivedRefs = archived?.await().orEmpty()
                // Subagent chats are reached from their parent, as in the drawer. An archived chat the
                // active list still has (a stale list) is searched once, as the active one.
                val chats = (activeChats() + archivedRefs).filter { it.session.parentId == null }
                repository.search(query, chats.distinctBy { it.runtimeId to it.session.id }).collect { progress ->
                    mutableState.update {
                        it.copy(
                            hits = progress.hits,
                            searched = progress.searched,
                            total = progress.total,
                            searching = !progress.done,
                        )
                    }
                }
                mutableState.update { it.copy(searching = false) }
            }
    }

    companion object {
        const val DEBOUNCE_MILLIS = 300L
    }
}
