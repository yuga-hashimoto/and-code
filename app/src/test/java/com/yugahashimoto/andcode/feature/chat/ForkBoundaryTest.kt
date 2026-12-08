package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val UNKNOWN_ID = "msg_unknown"

class ForkBoundaryTest {
    private val messages =
        listOf(
            ChatMessage(id = "msg_1", isUser = true),
            ChatMessage(id = "msg_2", isUser = false),
            ChatMessage(id = "msg_3", isUser = true),
            ChatMessage(id = "msg_4", isUser = false),
        )

    @Test
    fun `forking at a response keeps it by passing the next message as the boundary`() {
        assertEquals("msg_3", forkBoundaryAfter(messages, "msg_2"))
    }

    @Test
    fun `forking at the last message copies the whole chat`() {
        assertNull(forkBoundaryAfter(messages, "msg_4"))
    }

    @Test
    fun `an unknown message id is passed through unchanged`() {
        assertEquals(UNKNOWN_ID, forkBoundaryAfter(messages, UNKNOWN_ID))
    }

    @Test
    fun `a blank message id copies the whole chat`() {
        assertNull(forkBoundaryAfter(messages, " "))
    }
}
