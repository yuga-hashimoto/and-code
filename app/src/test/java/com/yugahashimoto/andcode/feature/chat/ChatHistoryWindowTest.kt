package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHistoryWindowTest {
    /** Turns of one prompt and two replies: u0, a0, b0, u1, a1, b1, ... */
    private fun chat(turns: Int): List<ChatMessage> =
        (0 until turns).flatMap { turn ->
            listOf(
                ChatMessage(id = "u$turn", isUser = true),
                ChatMessage(id = "a$turn", isUser = false),
                ChatMessage(id = "b$turn", isUser = false),
            )
        }

    @Test
    fun `a short chat is shown whole`() {
        val messages = chat(10)
        assertEquals(SHOW_ALL_HISTORY, openingFirstShown(messages))
        assertEquals(messages, messages.fromFirstShown(openingFirstShown(messages)))
    }

    @Test
    fun `a long chat opens with its latest turns, starting at a prompt`() {
        val messages = chat(100)
        val first = openingFirstShown(messages)
        val shown = messages.fromFirstShown(first)

        assertEquals(HISTORY_PAGE, shown.size)
        assertEquals(true, shown.first().isUser)
        assertEquals(messages.last(), shown.last())
    }

    @Test
    fun `scrolling to the top brings a page more, then the rest`() {
        val messages = chat(100)
        val opening = openingFirstShown(messages)
        val second = earlierFirstShown(messages, opening)

        assertEquals(2 * HISTORY_PAGE, messages.fromFirstShown(second).size)
        val third = earlierFirstShown(messages, second)
        assertEquals(SHOW_ALL_HISTORY, third)
        assertEquals(SHOW_ALL_HISTORY, earlierFirstShown(messages, SHOW_ALL_HISTORY))
    }

    @Test
    fun `new messages do not push the first shown one out`() {
        val messages = chat(100)
        val first = openingFirstShown(messages)
        val more = messages + chat(1).map { it.copy(id = "new-${it.id}") }

        assertEquals(first, more.fromFirstShown(first).first().id)
        assertEquals(more.last(), more.fromFirstShown(first).last())
    }

    @Test
    fun `a window never starts inside a turn without its prompt`() {
        val messages = listOf(ChatMessage(id = "u", isUser = true)) + (1..300).map { ChatMessage(id = "r$it", isUser = false) }
        assertEquals(SHOW_ALL_HISTORY, openingFirstShown(messages))
    }

    @Test
    fun `the latest task list has the id the timeline gives it, even when an id is reused`() {
        fun todos(text: String) = listOf(TodoItem(content = text, status = "pending", priority = "medium"))

        fun write(
            id: String,
            text: String,
        ) = ChatPart.Tool(id = id, name = "todowrite", status = ToolStatus.COMPLETED, todos = todos(text))

        val messages =
            listOf(
                ChatMessage(id = "u0", isUser = true),
                ChatMessage(id = "a0", isUser = false, parts = listOf(write("t", "first"))),
                ChatMessage(id = "u1", isUser = true),
                ChatMessage(id = "a1", isUser = false, parts = listOf(write("t", "again"))),
            )
        val grouped = groupConversationTimeline(messages).filterIsInstance<TimelineEntry.Todo>().last()

        assertEquals(grouped, latestTodoEntry(messages))
        assertEquals("todo:t:1", latestTodoEntry(messages)?.id)
    }
}
