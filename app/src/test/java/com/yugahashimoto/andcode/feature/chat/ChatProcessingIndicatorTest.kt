package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatProcessingIndicatorTest {
    @Test
    fun `dots advance every 400 ms and wrap after the third dot`() {
        val times = listOf(0L, 399L, 400L, 799L, 800L, 1199L, 1200L)
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 1), times.map(::processingDotCount))
    }

    @Test
    fun `a read-only child with its own session can still show its times`() {
        val child = ChatUiState(sessionId = "child", parentSession = ParentSessionRef("parent"), isReadOnly = true)
        assertTrue(child.hasIndependentRunClock())
        assertFalse(child.copy(inlineSubagentCallId = "nested").hasIndependentRunClock())
    }

    @Test
    fun `only a fresh user prompt starts the clock`() {
        val prompt = ChatMessage(id = "first", isUser = true, timestamp = 1000L)
        val history = listOf(prompt.copy(id = carriedMessageId(prompt.id)))
        assertNull(processingStartTime(history))
        assertNull(processingStartTime(listOf(prompt.copy(timestamp = 0L))))
        val reply = ChatMessage(isUser = false, timestamp = 2000L)
        val messages = history + prompt + reply + prompt.copy(steered = true, timestamp = 3000L)
        assertEquals(1000L, processingStartTime(messages))
        val waiting = prompt.copy(id = "waiting", timestamp = 3500L, queuedOffline = true)
        assertNull(processingStartTime(listOf(waiting)))
        assertEquals(1000L, processingStartTime(messages + waiting))
        assertEquals(4000L, processingStartTime(messages + prompt.copy(id = "second", timestamp = 4000L)))
    }

    @Test
    fun `history cannot time another run from a finished reply but an unfinished tool keeps its prompt`() {
        val prompt = ChatMessage(isUser = true, timestamp = 1_000L)
        val reply = ChatMessage(isUser = false, timestamp = 2_000L, completedAt = 3_000L)
        assertNull(processingStartTime(listOf(prompt, reply)))
        for (status in listOf(ToolStatus.PENDING, ToolStatus.RUNNING)) {
            val working = reply.copy(parts = listOf(ChatPart.Tool("tool", "bash", status)))
            assertEquals(1_000L, processingStartTime(listOf(prompt, working)))
        }
        assertEquals(4_000L, processingStartTime(listOf(prompt, reply, prompt.copy(id = "next", timestamp = 4_000L))))
    }

    @Test
    fun `quiet time includes the first thirty seconds and stays in seconds across minutes`() {
        assertNull(processingQuietSeconds(null))
        assertNull(processingQuietSeconds(-1L))
        assertNull(processingQuietSeconds(29_999L))
        assertEquals(30L, processingQuietSeconds(30_000L))
        assertEquals(43L, processingQuietSeconds(43_999L))
        assertEquals(60L, processingQuietSeconds(60_000L))
        assertNull(processingQuietSeconds(0L))
    }

    @Test
    fun `elapsed seconds follow the timestamp even after a pause or a clock correction`() {
        assertEquals(0L, processingSeconds(1000L, 900L))
        assertEquals(59L, processingSeconds(1000L, 60999L))
        assertEquals(60L, processingSeconds(1000L, 61000L))
        assertEquals(3600L, processingSeconds(1000L, 3601000L))
    }
}
