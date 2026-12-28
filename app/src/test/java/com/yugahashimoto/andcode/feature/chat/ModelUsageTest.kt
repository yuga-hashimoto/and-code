package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelUsageTest {
    private fun message(
        id: String,
        role: String,
        model: OpenCodeModelReference?,
        tokens: OpenCodeSessionTokens? = null,
        cost: Double? = null,
    ) = OpenCodeMessage(OpenCodeMessageInfo(id = id, sessionId = "s", role = role, model = model, tokens = tokens, cost = cost))

    private val parentModel = OpenCodeModelReference("a", "xxx")
    private val subagentModel = OpenCodeModelReference("b", "yyy")

    @Test
    fun `usage is split by the model each turn ran on`() {
        val usage =
            summarizeSessionUsage(
                listOf(
                    message("u", "user", parentModel, OpenCodeSessionTokens(input = 999)),
                    message("r1", "assistant", parentModel, OpenCodeSessionTokens(input = 100), cost = 0.01),
                    message("r2", "assistant", subagentModel, OpenCodeSessionTokens(input = 300, output = 20)),
                    message("r3", "assistant", null, OpenCodeSessionTokens(input = 5)),
                ),
            )!!
        assertEquals(
            listOf(ModelUsage("b/yyy", 320L, null), ModelUsage("a/xxx", 100L, 0.01)),
            usage.byModel,
        )
    }

    @Test
    fun `a chat shows the model its last reply ran on, not the one it was asked with`() {
        val messages =
            listOf(
                message("u", "user", parentModel),
                message("r1", "assistant", subagentModel),
                message("u2", "user", parentModel),
            )
        assertEquals(subagentModel, lastReplyModel(messages))
        assertNull(lastReplyModel(listOf(message("u", "user", parentModel))))
    }

    @Test
    fun `sub-agent runs are counted`() {
        val run = ChatPart.Tool(id = "t", name = "task", status = ToolStatus.COMPLETED)
        assertEquals(1, chatStatistics(listOf(ChatMessage(id = "m", isUser = false, parts = listOf(run)))).subagents)
    }
}
