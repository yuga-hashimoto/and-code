package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatStatisticsTest {
    private fun tool(
        id: String,
        name: String,
        output: String? = null,
    ) = ChatPart.Tool(id = id, name = name, status = ToolStatus.COMPLETED, output = output)

    @Test
    fun `messages, tool calls and text are counted from the transcript`() {
        val messages =
            listOf(
                ChatMessage(id = "u1", isUser = true, parts = listOf(ChatPart.Text("t1", "fix it")), timestamp = 1_000),
                ChatMessage(
                    id = "a1",
                    isUser = false,
                    parts =
                        listOf(
                            tool("e", "edit"),
                            tool("b", "bash", output = "12345"),
                            tool("r", "read", output = "abc"),
                            tool("w", "webfetch"),
                            tool("o", "todowrite"),
                            ChatPart.Text("t2", "done!"),
                        ),
                    timestamp = 2_000,
                    completedAt = 7_000,
                ),
                ChatMessage(id = "a2", isUser = false, parts = listOf(ChatPart.Text("t3", "still going")), timestamp = 8_000),
            )

        val stats = chatStatistics(messages)

        assertEquals(1, stats.userMessages)
        assertEquals(2, stats.replies)
        assertEquals(5, stats.toolCalls)
        assertEquals(1, stats.edits)
        assertEquals(1, stats.commands)
        assertEquals(2, stats.reads)
        assertEquals(6L, stats.userChars)
        assertEquals(16L, stats.replyChars)
        assertEquals(8L, stats.toolOutputChars)
        assertEquals(5_000L, stats.replyMillis)
        assertEquals(false, stats.toolOutputShortened)
    }

    @Test
    fun `a shortened tool output is flagged`() {
        val shortened = ChatPart.Tool(id = "b", name = "bash", status = ToolStatus.COMPLETED, output = "…", outputTruncated = true)
        val stats = chatStatistics(listOf(ChatMessage(id = "a", isUser = false, parts = listOf(shortened))))
        assertEquals(true, stats.toolOutputShortened)
    }

    @Test
    fun `percentages are whole numbers and zero for an empty chat`() {
        assertEquals(25, percentOf(1, 4))
        assertEquals(33, percentOf(1, 3))
        assertEquals(0, percentOf(0, 0))
    }
}
