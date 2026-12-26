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

    @Test
    fun `a stretch counts as finished once a step or a later message follows it`() {
        val messages =
            listOf(
                ChatMessage(id = "u", isUser = true, parts = listOf(ChatPart.Text("p", "fix it"))),
                reply(ChatPart.Text("t1", "Checking the build."), tool("x1"), ChatPart.Text("t2", "Found it.")),
                ChatMessage(id = "b", isUser = false, parts = listOf(ChatPart.Text("t3", "Still writing"))),
            )
        assertEquals(
            listOf(ProgressStretch("t1", "Checking the build."), ProgressStretch("t2", "Found it.")),
            finishedStretches(messages),
        )
    }

    @Test
    fun `the stretch still being written and earlier turns are not finished`() {
        val messages =
            listOf(
                reply(ChatPart.Text("old", "Earlier turn."), tool("x0")),
                ChatMessage(id = "u", isUser = true, parts = listOf(ChatPart.Text("p", "next"))),
                reply(ChatPart.Reasoning("r", "thinking"), ChatPart.Text("t1", "Working on it")),
            )
        assertEquals(emptyList<ProgressStretch>(), finishedStretches(messages))
    }

    @Test
    fun `a failure is read as its first line without URLs or request ids`() {
        assertEquals("Server is busy", spokenFailure("  Server is busy\n{\"error\":{\"code\":529}}"))
        assertEquals("Unauthorized", spokenFailure("Unauthorized, url: https://api.example.com, request id: abc123"))
        assertEquals(
            "unexpected status 404 Not Found: No route for POST /v1/responses.",
            spokenFailure("unexpected status 404 Not Found: No route for POST /v1/responses., url: https://api.example.com/v1/responses"),
        )
        assertEquals("Out of credits (see for details)", spokenFailure("Out of credits (see https://example.com/billing for details)"))
        assertEquals(161, spokenFailure("x".repeat(400)).length)
    }
}
