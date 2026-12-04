package com.yugahashimoto.andcode.feature.archive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.ui.projectKeyOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An archived chat and the runtime that owns it. */
data class ArchivedChat(
    val runtimeId: String,
    val agent: LocalAgent?,
    val session: OpenCodeSession,
) {
    /** Unique across runtimes, which can reuse each other's session ids. */
    val key: String get() = "$runtimeId/${session.id}"
}

enum class ArchiveAction { RESTORE, DELETE }

/** Why a chat is still in the archive after a restore or delete. */
enum class ArchiveFailure {
    /** The runtime cannot do it, such as an OpenCode server on the legacy API restoring a chat. */
    UNSUPPORTED,

    /** The runtime reported an error, did not do it without saying why, or is no longer set up. */
    ERROR,
}

/** What a restore or delete did, for the message shown afterwards. */
data class ArchiveOutcome(
    val action: ArchiveAction,
    val succeeded: Int,
    val failed: Int,
    /** Why the first failed chat failed; null when none did. */
    val failure: ArchiveFailure? = null,
    /** The runtime's own message for an [ArchiveFailure.ERROR]. */
    val errorMessage: String? = null,
)

data class ArchiveUiState(
    val chats: List<ArchivedChat> = emptyList(),
    val loading: Boolean = true,
    /** True while a restore or delete runs, so the buttons cannot start a second one. */
    val busy: Boolean = false,
    /** The last restore or delete, until the screen has shown it. */
    val outcome: ArchiveOutcome? = null,
)

/**
 * Backs the Archive screen: lists every runtime's archived chats, and restores or deletes them on
 * the runtime that owns each one. [onRestored] and [onDeleted] receive the chats that succeeded, for
 * what the app keeps about chats outside the runtimes (the drawer's list, pins, search).
 */
class ArchiveViewModel(
    private val targets: () -> List<RuntimeTarget>,
    private val onRestored: (List<ArchivedChat>) -> Unit,
    private val onDeleted: (List<ArchivedChat>) -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ArchiveUiState())
    val state: StateFlow<ArchiveUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val chats = listArchivedChats(targets())
            mutableState.update { it.copy(chats = chats, loading = false) }
        }
    }

    fun restore(chats: Collection<ArchivedChat>) =
        act(ArchiveAction.RESTORE, chats) { target, chat ->
            target.unarchiveSession(chat.session.id)
            true
        }

    fun deleteForever(chats: Collection<ArchivedChat>) =
        act(ArchiveAction.DELETE, chats) { target, chat -> target.deleteSession(chat.session.id) }

    fun consumeOutcome() {
        mutableState.update { it.copy(outcome = null) }
    }

    private fun act(
        action: ArchiveAction,
        chats: Collection<ArchivedChat>,
        run: suspend (RuntimeTarget, ArchivedChat) -> Boolean,
    ) {
        if (chats.isEmpty() || mutableState.value.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            // Leaving the screen must not stop a delete halfway through the chats, nor skip what the
            // app keeps about the chats that were done (pins, restore times), so all of it runs here.
            withContext(NonCancellable) {
                val results = runOnOwners(targets(), chats.toList(), run)
                val done = results.filter { it.failure == null }.map { it.chat }
                val firstFailure = results.firstOrNull { it.failure != null }
                val doneKeys = done.mapTo(HashSet()) { it.key }
                mutableState.update { current ->
                    current.copy(
                        chats = current.chats.filterNot { it.key in doneKeys },
                        busy = false,
                        outcome =
                            ArchiveOutcome(
                                action = action,
                                succeeded = done.size,
                                failed = results.size - done.size,
                                failure = firstFailure?.failure,
                                errorMessage = firstFailure?.errorMessage,
                            ),
                    )
                }
                if (done.isNotEmpty()) {
                    when (action) {
                        ArchiveAction.RESTORE -> onRestored(done)
                        ArchiveAction.DELETE -> onDeleted(done)
                    }
                }
            }
        }
    }
}

/** How one chat of a restore or delete went. */
internal data class ArchiveResult(
    val chat: ArchivedChat,
    val failure: ArchiveFailure? = null,
    val errorMessage: String? = null,
)

/**
 * Every runtime's archived chats, newest first by archive time, else last activity. A runtime whose
 * list fails adds none, as in the drawer's list
 * ([com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository.refreshAllSessions]): a
 * failure cannot be told apart from an agent that is simply not installed (Codex throws then), so it
 * is not reported.
 */
internal suspend fun listArchivedChats(targets: List<RuntimeTarget>): List<ArchivedChat> =
    coroutineScope {
        targets.map { target ->
            async {
                try {
                    target.listArchivedSessions().map { ArchivedChat(target.id, target.agent, it) }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll()
            .flatten()
            .distinctBy { it.key }
            .sortedByDescending { it.session.time.archived ?: it.session.time.updated ?: it.session.time.created }
    }

/**
 * Runs [run] for each chat on the runtime that owns it. Runtimes work in parallel; one runtime's
 * chats go one at a time, since not every runtime's own records are safe to change concurrently.
 * [run] returns false when the runtime did not do it; why is not known, so it reads as an error.
 */
internal suspend fun runOnOwners(
    targets: List<RuntimeTarget>,
    chats: List<ArchivedChat>,
    run: suspend (RuntimeTarget, ArchivedChat) -> Boolean,
): List<ArchiveResult> =
    coroutineScope {
        chats.groupBy { it.runtimeId }.map { (runtimeId, owned) ->
            async {
                val target = targets.firstOrNull { it.id == runtimeId }
                owned.map { chat ->
                    if (target == null) {
                        ArchiveResult(chat, ArchiveFailure.ERROR)
                    } else {
                        try {
                            if (run(target, chat)) ArchiveResult(chat) else ArchiveResult(chat, ArchiveFailure.ERROR)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: UnsupportedOperationException) {
                            ArchiveResult(chat, ArchiveFailure.UNSUPPORTED)
                        } catch (error: Exception) {
                            ArchiveResult(chat, ArchiveFailure.ERROR, error.message?.takeIf { it.isNotBlank() })
                        }
                    }
                }
            }
        }.awaitAll().flatten()
    }

/**
 * Archived chats whose title or project folder contains every word of [query], ignoring case. A
 * blank query keeps them all.
 */
internal fun filterArchivedChats(
    chats: List<ArchivedChat>,
    query: String,
): List<ArchivedChat> {
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) return chats
    return chats.filter { chat ->
        val haystack = "${chat.session.title} ${chat.session.directory.orEmpty()}"
        terms.all { haystack.contains(it, ignoreCase = true) }
    }
}

/** The name of the project folder a chat was started in, as the drawer groups it; null outside any project. */
internal fun archivedProjectName(chat: ArchivedChat): String? =
    projectKeyOf(chat.session.directory).substringAfterLast('/').takeIf { it.isNotBlank() }
