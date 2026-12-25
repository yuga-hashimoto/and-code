package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenAnswerTest {
    private fun reply(vararg parts: ChatPart) = ChatMessage(id = "a", isUser = false, parts = parts.toList())

    private fun tool(id: String) = ChatPart.Tool(id, "bash", ToolStatus.COMPLETED)

    @Test
    fun `only the text after the last tool call is read`() {
        val message =
            reply(
                ChatPart.Text("t1", "Let me check the build. "),
                tool("x1"),
                ChatPart.Text("t2", "Found it, fixing now."),
                tool("x2"),
                ChatPart.Text("t3", "The build passes "),
                ChatPart.Text("t4", "again."),
            )
        assertEquals("The build passes again.", spokenAnswer(message))
    }

    @Test
    fun `text ending in a card reads the last text before it`() {
        val message = reply(ChatPart.Text("t1", "Working."), tool("x1"), ChatPart.Text("t2", "Done."), tool("x2"))
        assertEquals("Done.", spokenAnswer(message))
    }

    @Test
    fun `reasoning does not split the reply`() {
        val message = reply(ChatPart.Text("t1", "Here "), ChatPart.Reasoning("r1", "thinking"), ChatPart.Text("t2", "it is."))
        assertEquals("Here it is.", spokenAnswer(message))
    }

    @Test
    fun `a reply without cards is read whole`() {
        assertEquals("All done.", spokenAnswer(reply(ChatPart.Text("t1", " All done. "))))
    }
}
