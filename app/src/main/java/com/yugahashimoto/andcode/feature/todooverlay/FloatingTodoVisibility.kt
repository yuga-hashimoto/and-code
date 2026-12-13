package com.yugahashimoto.andcode.feature.todooverlay

import com.yugahashimoto.andcode.feature.chat.TodoItem

/**
 * The chat-side facts an overlay decision needs, published by the chat view model on every change
 * to the open chat. The view model derives [entryId] and [todos] from the latest `todowrite`
 * update exactly as the in-chat sticky bar does, so the two surfaces can never disagree about
 * which task list is current or whether it was dismissed.
 */
data class FloatingTodoChatSnapshot(
    /**
     * Session the snapshot belongs to, so tapping the card can deep-link straight back to its
     * chat instead of merely bringing the app forward (which may be showing Settings).
     */
    val sessionId: String? = null,
    /** Runtime the session belongs to, so the deep link opens the right server. */
    val runtimeId: String? = null,
    /** Id of the latest `todowrite` timeline entry, or null when the chat has none. */
    val entryId: String? = null,
    val todos: List<TodoItem> = emptyList(),
    /** The entry the user dismissed, keyed exactly as the in-chat bar keys it. */
    val dismissedTodoBarId: String? = null,
    val isRunning: Boolean = false,
)

/** Everything shown on the floating card while [floatingTodoViewState] deems it visible. */
data class FloatingTodoViewState(
    val entryId: String,
    val sessionId: String?,
    val runtimeId: String? = null,
    val todos: List<TodoItem>,
    val completedCount: Int,
    val totalCount: Int,
    /** Content of the first `in_progress` step, or null when no step is in flight. */
    val currentTask: String?,
) {
    val progressFraction: Float
        get() = if (totalCount > 0) completedCount.toFloat() / totalCount else 0f
}

/**
 * Decides whether the floating todo card is on screen, and what it shows. Null means hidden.
 *
 * The card exists to keep a running chat's progress visible while the agent works in another app,
 * so it is stricter than the in-chat sticky bar: it needs the user's opt-in, the
 * draw-over-other-apps permission, a run still in flight, and the app itself out of the
 * foreground (in the foreground the sticky bar above the composer already shows the list). A
 * dismissal hides the card only for that specific `todowrite` update - the entry id changes with
 * every update, so the next one shows the card again, matching the sticky bar's semantics.
 */
fun floatingTodoViewState(
    enabled: Boolean,
    overlayPermissionGranted: Boolean,
    isRunning: Boolean,
    isAppForeground: Boolean,
    snapshot: FloatingTodoChatSnapshot?,
): FloatingTodoViewState? {
    if (!overlayGateOpen(enabled, overlayPermissionGranted, isRunning, isAppForeground)) return null
    val entryId = snapshot?.entryId ?: return null
    if (!hasUnfinishedTodos(snapshot, entryId)) return null
    val todos = snapshot.todos
    return FloatingTodoViewState(
        entryId = entryId,
        sessionId = snapshot.sessionId,
        runtimeId = snapshot.runtimeId,
        todos = todos,
        completedCount = todos.count { it.status == "completed" },
        totalCount = todos.size,
        currentTask = todos.firstOrNull { it.status == "in_progress" }?.content,
    )
}

private fun hasUnfinishedTodos(
    snapshot: FloatingTodoChatSnapshot,
    entryId: String,
): Boolean {
    if (entryId == snapshot.dismissedTodoBarId) return false
    val todos = snapshot.todos
    return todos.isNotEmpty() && todos.any { it.status != "completed" }
}

private fun overlayGateOpen(
    enabled: Boolean,
    overlayPermissionGranted: Boolean,
    isRunning: Boolean,
    isAppForeground: Boolean,
): Boolean {
    if (!enabled || !overlayPermissionGranted) return false
    return isRunning && !isAppForeground
}
