package com.yugahashimoto.andcode.feature.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What went wrong with the last inbox action, for the screen to say. */
enum class InboxFailure { APPROVAL, STOP, REPLY }

data class InboxUiState(
    val content: InboxContent = InboxContent(),
    /** Approvals with an answer in flight, so their buttons wait. */
    val answeringIds: Set<String> = emptySet(),
    /** Chats with a stop in flight. */
    val stoppingIds: Set<String> = emptySet(),
    /**
     * Chats with a reply in flight, from reading the chat's transcript through the send itself.
     * Kept apart from [stoppingIds] so a chat can be stopped while it sends.
     */
    val sendingIds: Set<String> = emptySet(),
    /**
     * Chats whose reply failed and whose row has not taken its draft back yet. Kept per chat, not
     * read off [failure]: that one is for the snackbar, is shared by every action, and is cleared
     * as the next one starts, so a second reply going out at the same moment could hide the first
     * one's failure from its row and lose the draft.
     */
    val failedReplyIds: Set<String> = emptySet(),
    val failure: InboxFailure? = null,
)

/**
 * The agent inbox: every chat across the user's agents that wants an answer, is running, or
 * finished unread, with the answer one tap away - approve, stop or reply without opening the chat.
 */
class InboxViewModel(
    catalog: RuntimeCatalogRepository,
    private val activity: RuntimeActivityRepository,
    private val registry: RuntimeRegistry,
    /** Told of each stop, so a "this run looks stuck" notice for the chat can go too. */
    private val onStopped: (String) -> Unit = {},
) : ViewModel() {
    private val actions = MutableStateFlow(InboxUiState())

    /**
     * Chats a delete or archive is still waiting on (the drawer's Undo), which already look gone
     * everywhere else. Set from the screen, which owns that undo and is rebuilt with the activity
     * while this view model lives on.
     */
    private val hidden = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The chat the user is looking at right now, if any. It is omitted from the inbox while it is
     * on screen; leaving the chat puts it back if it still has something for the user.
     */
    private val visibleSession = MutableStateFlow<String?>(null)

    fun setHidden(ids: Set<String>) {
        hidden.value = ids
    }

    fun setVisibleSession(sessionId: String?) {
        visibleSession.value = sessionId?.takeIf(String::isNotBlank)
    }

    val state: StateFlow<InboxUiState> =
        combine(
            catalog.allSessions,
            activity.state,
            registry.selected,
            hidden,
            visibleSession,
        ) { sessions, events, selected, hiddenIds, visibleId ->
            buildInbox(
                sessions = sessions,
                activity = events,
                selectedRuntimeId = selected?.id,
                parentOf = activity::parentOf,
                hidden = hiddenIds,
                visibleSessionId = visibleId,
            )
        }.combine(actions) { content, action ->
            action.copy(content = content)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, InboxUiState())

    fun respond(
        request: PermissionRequest,
        response: PermissionResponse,
        remember: Boolean,
    ) {
        val owner = activity.state.value.permissionOwners[request.id] ?: return
        act(request.id, InboxFailure.APPROVAL, owner) { backend ->
            val accepted = backend.respondToPermission(request.sessionId, request.id, response, remember)
            check(accepted) { "Permission ${request.id} was not accepted" }
            activity.resolvePermission(request.id)
        }
    }

    /** Stops a run the way the chat's own Stop does: the chat stops counting as running at once. */
    fun stop(chat: InboxChat) {
        activity.markSessionAborted(chat.sessionId)
        onStopped(chat.sessionId)
        act(chat.sessionId, InboxFailure.STOP, chat.runtimeId) { backend -> backend.abortSession(chat.sessionId) }
    }

    /**
     * Answers [chat] with [text], carrying the agent and model of its last prompt.
     *
     * The transcript is read before the chat is marked running: while it is being read the chat
     * stays under Finished and only joins [InboxUiState.sendingIds], so a reply that has not gone
     * out offers no Stop. A transcript that cannot be read fails the lookup and nothing is sent; the
     * chat is left under Finished and the failure is reported. Only once the prompt is in hand is
     * the chat marked running, and before the send itself as the chat screen does: a short turn can
     * finish before the send returns, and marking it afterwards would put a finished chat back to
     * running. A send that fails reverts that mark.
     */
    fun reply(
        chat: InboxChat,
        text: String,
    ) {
        val message = text.trim()
        // The screen opens such a chat instead; see InboxChat.canReply.
        if (message.isEmpty() || !chat.canReply) return
        act(chat.sessionId, InboxFailure.REPLY, chat.runtimeId) { backend ->
            val prompt = followUpPrompt(backend, chat.sessionId, message)
            activity.markSessionRunning(chat.sessionId)
            try {
                backend.sendMessage(chat.sessionId, prompt)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                activity.markSessionFinished(chat.sessionId, unread = true)
                throw error
            }
        }
    }

    fun markRead(chat: InboxChat) = activity.markSessionRead(chat.sessionId)

    /** A chat with a reply still on its way stays: its row holds the draft until the reply is out. */
    fun markAllRead() =
        state.value.content.finished
            .filterNot { it.sessionId in actions.value.sendingIds }
            .forEach(::markRead)

    fun consumeFailure() = actions.update { it.copy(failure = null) }

    /** The row for [sessionId] has its draft back; see [InboxUiState.failedReplyIds]. */
    fun consumeReplyFailure(sessionId: String) = actions.update { it.copy(failedReplyIds = it.failedReplyIds - sessionId) }

    private fun act(
        id: String,
        failure: InboxFailure,
        runtimeId: String?,
        block: suspend (OpenCodeBackend) -> Unit,
    ) {
        if (id in actions.value.busyFor(failure)) return
        actions.update {
            it.withBusy(failure, it.busyFor(failure) + id).copy(
                failure = null,
                // A new reply to this chat starts clean; other chats keep their failures.
                failedReplyIds = if (failure == InboxFailure.REPLY) it.failedReplyIds - id else it.failedReplyIds,
            )
        }
        viewModelScope.launch {
            val result =
                runCatching {
                    // A chat whose runtime has gone must not be sent to whichever one is selected now.
                    val backend =
                        if (runtimeId != null) {
                            registry.target(runtimeId) ?: error("Runtime $runtimeId is gone")
                        } else {
                            registry.selected.value ?: error("No runtime is selected")
                        }
                    block(backend)
                }
            actions.update { current ->
                val failedReply = result.isFailure && failure == InboxFailure.REPLY
                current
                    .withBusy(failure, current.busyFor(failure) - id)
                    .copy(
                        failure = if (result.isFailure) failure else current.failure,
                        failedReplyIds = if (failedReply) current.failedReplyIds + id else current.failedReplyIds,
                    )
            }
        }
    }
}

private fun InboxUiState.busyFor(action: InboxFailure): Set<String> =
    when (action) {
        InboxFailure.APPROVAL -> answeringIds
        InboxFailure.STOP -> stoppingIds
        InboxFailure.REPLY -> sendingIds
    }

private fun InboxUiState.withBusy(
    action: InboxFailure,
    ids: Set<String>,
): InboxUiState =
    when (action) {
        InboxFailure.APPROVAL -> copy(answeringIds = ids)
        InboxFailure.STOP -> copy(stoppingIds = ids)
        InboxFailure.REPLY -> copy(sendingIds = ids)
    }
