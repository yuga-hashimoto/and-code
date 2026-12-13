package com.yugahashimoto.andcode.feature.todooverlay

import com.yugahashimoto.andcode.feature.chat.ChatMessage
import com.yugahashimoto.andcode.feature.chat.ChatPart
import com.yugahashimoto.andcode.feature.chat.TodoItem
import com.yugahashimoto.andcode.feature.chat.ToolStatus
import com.yugahashimoto.andcode.feature.chat.latestTodoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingTodoVisibilityTest {
    private companion object {
        const val COMPLETED = "completed"
        const val IN_PROGRESS = "in_progress"
        const val PENDING = "pending"
        const val ENTRY_ID = "todo:t1"
        const val NEXT_ENTRY_ID = "todo:t2"
        const val SESSION_ID = "session-1"
        const val FIRST_TASK = "First"
        const val SECOND_TASK = "Second"
        const val THIRD_TASK = "Third"
    }

    private fun todo(
        content: String,
        status: String,
    ) = TodoItem(content = content, status = status, priority = "medium")

    private fun snapshot(
        entryId: String? = ENTRY_ID,
        todos: List<TodoItem> = listOf(todo(FIRST_TASK, COMPLETED), todo(SECOND_TASK, IN_PROGRESS), todo(THIRD_TASK, PENDING)),
        dismissedTodoBarId: String? = null,
        isRunning: Boolean = true,
        runtimeId: String? = null,
    ) = FloatingTodoChatSnapshot(
        sessionId = SESSION_ID,
        runtimeId = runtimeId,
        entryId = entryId,
        todos = todos,
        dismissedTodoBarId = dismissedTodoBarId,
        isRunning = isRunning,
    )

    private fun visibleFor(
        enabled: Boolean = true,
        overlayPermissionGranted: Boolean = true,
        isAppForeground: Boolean = false,
        chatSnapshot: FloatingTodoChatSnapshot? = snapshot(),
    ): FloatingTodoViewState? =
        floatingTodoViewState(
            enabled = enabled,
            overlayPermissionGranted = overlayPermissionGranted,
            isRunning = chatSnapshot?.isRunning ?: false,
            isAppForeground = isAppForeground,
            snapshot = chatSnapshot,
        )

    @Test
    fun `shows progress and current step for an active list while backgrounded`() {
        val state = visibleFor()

        assertNotNull(state)
        checkNotNull(state)
        assertEquals(ENTRY_ID, state.entryId)
        assertEquals(SESSION_ID, state.sessionId)
        assertEquals(1, state.completedCount)
        assertEquals(3, state.totalCount)
        assertTrue(state.progressFraction > 0.33f && state.progressFraction < 0.34f)
        assertEquals(SECOND_TASK, state.currentTask)
    }

    @Test
    fun `hidden while the feature is turned off`() {
        assertNull(visibleFor(enabled = false))
    }

    @Test
    fun `hidden without the draw over other apps permission`() {
        assertNull(visibleFor(overlayPermissionGranted = false))
    }

    @Test
    fun `hidden when the session is no longer running`() {
        assertNull(visibleFor(chatSnapshot = snapshot(isRunning = false)))
    }

    @Test
    fun `hidden when AndCode itself is in the foreground`() {
        assertNull(visibleFor(isAppForeground = true))
    }

    @Test
    fun `hidden when there is no chat snapshot`() {
        assertNull(visibleFor(chatSnapshot = null))
    }

    @Test
    fun `hidden when the chat has no todo entry`() {
        assertNull(visibleFor(chatSnapshot = snapshot(entryId = null)))
    }

    @Test
    fun `carries the runtime id into the view state`() {
        val state = visibleFor(chatSnapshot = snapshot(runtimeId = "rt-1"))

        assertNotNull(state)
        checkNotNull(state)
        assertEquals("rt-1", state.runtimeId)
    }

    @Test
    fun `runtime id defaults to null`() {
        val state = visibleFor()

        assertNotNull(state)
        checkNotNull(state)
        assertNull(state.runtimeId)
    }

    @Test
    fun `hidden for the dismissed todo update`() {
        assertNull(visibleFor(chatSnapshot = snapshot(dismissedTodoBarId = ENTRY_ID)))
    }

    @Test
    fun `shown again for the next todo update after a dismissal`() {
        val state = visibleFor(chatSnapshot = snapshot(entryId = NEXT_ENTRY_ID, dismissedTodoBarId = ENTRY_ID))

        assertNotNull(state)
        checkNotNull(state)
        assertEquals(NEXT_ENTRY_ID, state.entryId)
    }

    @Test
    fun `hidden when the list is empty`() {
        assertNull(visibleFor(chatSnapshot = snapshot(todos = emptyList())))
    }

    @Test
    fun `hidden when every item is completed`() {
        val todos = listOf(todo(FIRST_TASK, COMPLETED), todo(SECOND_TASK, COMPLETED))
        assertNull(visibleFor(chatSnapshot = snapshot(todos = todos)))
    }

    @Test
    fun `shows the card with no current step when nothing is in progress`() {
        val todos = listOf(todo(FIRST_TASK, COMPLETED), todo(SECOND_TASK, PENDING))
        val state = visibleFor(chatSnapshot = snapshot(todos = todos))

        assertNotNull(state)
        checkNotNull(state)
        assertNull(state.currentTask)
        assertEquals(1, state.completedCount)
        assertEquals(2, state.totalCount)
    }

    @Test
    fun `latest todo entry is the last todowrite update`() {
        fun tool(
            id: String,
            name: String,
            todos: List<TodoItem> = emptyList(),
        ) = ChatPart.Tool(id = id, name = name, status = ToolStatus.COMPLETED, todos = todos)

        fun assistant(
            id: String,
            vararg parts: ChatPart,
        ) = ChatMessage(id = id, isUser = false, parts = parts.toList())

        val first = listOf(todo("Old", PENDING))
        val latest = listOf(todo("New", IN_PROGRESS))
        val messages =
            listOf(
                assistant("m1", tool("t1", "todowrite", first), tool("b1", "bash")),
                assistant("m2", tool("t2", "todowrite", latest)),
            )

        val entry = latestTodoEntry(messages)

        assertNotNull(entry)
        checkNotNull(entry)
        assertEquals(NEXT_ENTRY_ID, entry.id)
        assertEquals(latest, entry.todos)
    }

    @Test
    fun `latest todo entry is null when no todowrite ran`() {
        val messages =
            listOf(
                ChatMessage(
                    id = "m1",
                    isUser = false,
                    parts = listOf(ChatPart.Tool(id = "b1", name = "bash", status = ToolStatus.COMPLETED)),
                ),
            )

        assertNull(latestTodoEntry(messages))
        assertNull(latestTodoEntry(emptyList()))
    }
}
