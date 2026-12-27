package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class RepeatedErrorTimelineTest {
    private val busy = "Internal error: Session already has an active ACP prompt: ses_1"

    private fun error(
        id: String,
        message: String = busy,
    ) = TimelineEntry.Error("error:$id", ChatPart.Error(id, message))

    private val footer = TimelineEntry.Footer("footer:m1", completedAt = 2L, durationMs = 1L)

    private val ask = TimelineEntry.UserMessage("user:u1", ChatMessage(id = "u1", isUser = true))

    @Test
    fun `an error the chat's own card shows is not drawn again in the transcript`() {
        val entries = listOf(ask, error("e1"), footer).withoutRepeatedErrors(busy)

        assertEquals(listOf(ask, footer), entries)
    }

    @Test
    fun `a reloaded copy of the same error is drawn once`() {
        val entries = listOf(ask, error("e1"), footer, error("e1-reloaded")).withoutRepeatedErrors(null)

        assertEquals(listOf(ask, error("e1"), footer), entries)
    }

    @Test
    fun `other errors and earlier ones stay`() {
        val older = error("e0", "Provider overloaded")
        val entries = listOf(older, ask, error("e1")).withoutRepeatedErrors("Provider overloaded")

        assertEquals(listOf(older, ask, error("e1")), entries)
    }
}
