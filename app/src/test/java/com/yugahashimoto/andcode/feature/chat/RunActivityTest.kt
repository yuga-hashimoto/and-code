package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class RunActivityTest {
    private val prompt = ChatMessage(isUser = true, parts = listOf(ChatPart.Text("p", "hello")))

    private fun reply(vararg parts: ChatPart) = listOf(prompt, ChatMessage(isUser = false, parts = parts.toList()))

    @Test
    fun `follows the newest part of the current turn`() {
        assertEquals(RunActivity.Waiting, runActivity(listOf(prompt)))
        assertEquals(RunActivity.Thinking, runActivity(reply(ChatPart.Reasoning("r", "hmm"))))
        assertEquals(RunActivity.Writing, runActivity(reply(ChatPart.Reasoning("r", "hmm"), ChatPart.Text("t", "hi"))))
    }

    @Test
    fun `names the running tool until newer text arrives`() {
        val running = ChatPart.Tool("a", "mcp__github__search", ToolStatus.RUNNING)
        val done = ChatPart.Tool("b", "Read", ToolStatus.COMPLETED)

        assertEquals(RunActivity.UsingTool("search"), runActivity(reply(running, done)))
        assertEquals(RunActivity.Waiting, runActivity(reply(done)))
        assertEquals(RunActivity.Writing, runActivity(reply(running, ChatPart.Text("t", "hi"))))
    }

    @Test
    fun `text that grows before a finished tool still counts as writing`() {
        val messages = reply(ChatPart.Text("t", "hi"), ChatPart.Tool("a", "Read", ToolStatus.COMPLETED))

        assertEquals(RunActivity.Waiting, runActivity(messages, latestPartId = "a"))
        assertEquals(RunActivity.Writing, runActivity(messages, latestPartId = "t"))
        assertEquals(RunActivity.Waiting, runActivity(messages, latestPartId = "from-an-earlier-turn"))
    }

    @Test
    fun `a message sent into the turn does not restart it`() {
        val messages =
            reply(ChatPart.Text("t", "12345678")) + ChatMessage(isUser = true, steered = true, parts = listOf(ChatPart.Text("s", "also")))

        assertEquals(RunActivity.Writing, runActivity(messages))
        assertEquals(2, estimatedOutputTokens(messages))
    }

    @Test
    fun `estimates tokens from this turn's reply and thinking only`() {
        val messages = reply(ChatPart.Reasoning("r", "12345678"), ChatPart.Text("t", "1234"))

        assertEquals(3, estimatedOutputTokens(messages))
        assertEquals(0, estimatedOutputTokens(listOf(prompt)))
    }

    @Test
    fun `a tool named by its command keeps a short first line`() {
        assertEquals("bash", shortToolName("bash"))
        assertEquals("search", shortToolName("mcp__github__search"))
        assertEquals("cd app", shortToolName("\ncd app\n./gradlew test"))
        assertEquals("cat __init__.py", shortToolName("cat __init__.py"))
        val long = "find . -name '*.kt' -newer build.gradle.kts | xargs grep -l TODO | head -2"
        assertEquals(long.take(32).trimEnd() + "…", shortToolName(long))
    }

    @Test
    fun `the running card leaves out a title that repeats the name`() {
        assertEquals("", runningSubtitle("ls -la | head -2", "ls -la | head -2"))
        assertEquals("", runningSubtitle("ls -la\nwc -l", "ls -la"))
        assertEquals("ls -la", runningSubtitle("bash", "ls -la"))
        assertEquals("", runningSubtitle("bash", null))
    }
}
