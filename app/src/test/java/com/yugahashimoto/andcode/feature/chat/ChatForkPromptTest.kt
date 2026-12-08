package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatForkPromptTest {
    @Test
    fun `slices transcript up to target message id`() {
        val messages =
            listOf(
                ChatMessage(id = "m1", isUser = true, parts = listOf(ChatPart.Text("First question"))),
                ChatMessage(id = "m2", isUser = false, parts = listOf(ChatPart.Text("First answer"))),
                ChatMessage(id = "m3", isUser = true, parts = listOf(ChatPart.Text("Later question"))),
            )

        val prompt = buildForkContextPrompt(messages, "m2")
        assertTrue(prompt.contains("User: First question"))
        assertTrue(prompt.contains("Assistant: First answer"))
        assertFalse(prompt.contains("Later question"))
    }

    @Test
    fun `returns empty string when transcript has no text`() {
        assertEquals("", buildForkContextPrompt(emptyList(), null))
    }
}
