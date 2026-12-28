package com.yugahashimoto.andcode.feature.inbox

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeActivityState
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.ui.projectKeyOf

/** A chat as the inbox lists it: enough to name it, mark its agent and open it. */
data class InboxChat(
    val sessionId: String,
    /** Blank while the chat is not in the catalog yet; the screen shows "New chat" then. */
    val title: String,
    val runtimeId: String?,
    val agent: LocalAgent?,
    val updatedAt: Long,
    /**
     * Whether a reply can go out from the inbox. Only the selected runtime's events are followed, so
     * a reply to another agent's chat could never be seen to finish; that chat opens instead.
     */
    val canReply: Boolean = true,
    /** The chat's project folder name, so chats with like titles in different projects can be told apart (#1017). */
    val projectName: String = "",
)

/** A row's second line: [status] after the chat's project name where it has one (#1017). */
internal fun InboxChat.withProject(status: String): String = if (projectName.isBlank()) status else "$projectName · $status"

data class InboxApproval(
    val chat: InboxChat,
    val request: PermissionRequest,
)

data class InboxRun(
    val chat: InboxChat,
)

/**
 * Everything across the user's agents that wants their attention, most urgent first: approvals
 * that hold a run up, runs in progress, and chats that finished while nobody was looking.
 */
data class InboxContent(
    val approvals: List<InboxApproval> = emptyList(),
    val running: List<InboxRun> = emptyList(),
    val finished: List<InboxChat> = emptyList(),
) {
    val isEmpty: Boolean
        get() = approvals.isEmpty() && running.isEmpty() && finished.isEmpty()

    /** Chats that cannot move on without the user - one per chat, however many approvals it holds. */
    val needsYou: Int
        get() = approvals.distinctBy { it.chat.sessionId }.size + finished.size
}

/**
 * Builds the inbox from every runtime's chats and the activity the event stream has seen.
 *
 * A subagent is not a chat of its own: its approval is filed under the chat that started it (that
 * is where the user answers it), and its run is part of that chat's run. Its parent comes from the
 * catalog or, for one spawned since the catalog last refreshed, from [parentOf] when a caller can
 * tell. A chat waiting on an
 * approval is listed once, under approvals, not again as running. Finished chats the catalog no
 * longer has (deleted, or [hidden] while a delete can still be undone) are left out; the unread
 * set outlives them. The chat currently on screen ([visibleSessionId]) is left out entirely: its
 * run and approvals are already in front of the user, and watching it finish is not news.
 */
fun buildInbox(
    sessions: List<RuntimeSessionRef>,
    activity: RuntimeActivityState,
    selectedRuntimeId: String?,
    parentOf: (String) -> String? = { null },
    hidden: Set<String> = emptySet(),
    visibleSessionId: String? = null,
): InboxContent {
    val byId = sessions.associateBy { it.session.id }

    fun rootOf(sessionId: String): String {
        var id = sessionId
        // Bounded: a malformed parent chain must not spin forever.
        repeat(MAX_PARENT_DEPTH) {
            val parent = byId[id]?.session?.parentId ?: parentOf(id) ?: return id
            id = parent
        }
        return id
    }

    fun chat(
        sessionId: String,
        fallbackRuntimeId: String?,
    ): InboxChat {
        val ref = byId[sessionId]
        return InboxChat(
            sessionId = sessionId,
            title = ref?.session?.let { it.title.ifBlank { it.slug.orEmpty() } }.orEmpty(),
            runtimeId = ref?.runtimeId ?: fallbackRuntimeId,
            agent = ref?.agent,
            updatedAt = ref?.session?.time?.let { it.updated ?: it.created } ?: 0L,
            projectName = projectKeyOf(ref?.session?.directory).substringAfterLast('/'),
        ).let { it.copy(canReply = it.runtimeId == null || it.runtimeId == selectedRuntimeId) }
    }

    fun isRoot(sessionId: String): Boolean = rootOf(sessionId) == sessionId

    // A visible subagent hides the chat that started it too: that is the row the inbox would show.
    val excluded = visibleSessionId?.let { hidden + rootOf(it) } ?: hidden

    val approvals =
        activity.permissions
            .filter { rootOf(it.sessionId) !in excluded }
            .map { request ->
                val owner = activity.permissionOwners[request.id] ?: selectedRuntimeId
                InboxApproval(chat(rootOf(request.sessionId), owner), request)
            }
    val waiting = approvals.map { it.chat.sessionId }.toSet()

    val running =
        activity.activeSessionIds
            .filter { isRoot(it) && it !in waiting && it !in excluded }
            .map { id -> InboxRun(chat(id, selectedRuntimeId)) }
            .sortedByDescending { it.chat.updatedAt }

    val finished =
        (activity.completedSessionIds - activity.activeSessionIds - waiting - excluded)
            .filter { it in byId && isRoot(it) }
            .map { id -> chat(id, null) }
            .sortedByDescending { it.updatedAt }

    return InboxContent(approvals, running, finished)
}

private const val MAX_PARENT_DEPTH = 16
