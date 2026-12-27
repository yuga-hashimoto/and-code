package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentGroupTimelineTest {
    private fun run(
        id: String,
        state: SubagentState = SubagentState.FINISHED,
    ) = ChatPart.Tool(
        id,
        "Task",
        ToolStatus.COMPLETED,
        subagent =
            SubagentMeta.ClaudeRun(callId = id, subagentType = "Explore", description = id, prompt = null, state = state),
    )

    private fun reply(
        id: String,
        parts: List<ChatPart>,
    ) = ChatMessage(id = id, isUser = false, parts = parts)

    private fun ask(id: String) = ChatMessage(id = id, isUser = true, parts = listOf(ChatPart.Text("$id-text", "go")))

    @Test
    fun `a turn with many sub-agents shows them as one group where the first was`() {
        val parts =
            listOf(ChatPart.Text("intro", "Starting.")) +
                (1..5).map { run("t$it", if (it == 3) SubagentState.STARTED else SubagentState.FINISHED) } +
                ChatPart.Text("outro", "Done.")

        val entries = groupConversationTimeline(listOf(ask("u1"), reply("m1", parts)))

        assertEquals(4, entries.size)
        assertTrue(entries[1] is TimelineEntry.Body)
        val group = entries[2] as TimelineEntry.SubagentGroup
        assertEquals((1..5).map { "t$it" }, group.runs.map { it.meta.callId })
        assertEquals(1, group.running)
        assertTrue(entries[3] is TimelineEntry.Body)
    }

    @Test
    fun `a few sub-agents stay as cards`() {
        val parts = (1 until SUBAGENT_GROUP_MIN).map { run("t$it") }

        val entries = groupConversationTimeline(listOf(ask("u1"), reply("m1", parts)))

        assertEquals(SUBAGENT_GROUP_MIN - 1, entries.count { it is TimelineEntry.Subagent })
        assertTrue(entries.none { it is TimelineEntry.SubagentGroup })
    }

    @Test
    fun `each turn gets a group of its own`() {
        val first = (1..4).map { run("a$it") }
        val second = (1..2).map { run("b$it") }

        val entries =
            groupConversationTimeline(listOf(ask("u1"), reply("m1", first), ask("u2"), reply("m2", second)))

        val group = entries.filterIsInstance<TimelineEntry.SubagentGroup>().single()
        assertEquals(listOf("a1", "a2", "a3", "a4"), group.runs.map { it.meta.callId })
        assertEquals(listOf("b1", "b2"), entries.filterIsInstance<TimelineEntry.Subagent>().map { it.meta.callId })
    }
}
