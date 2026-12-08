package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatForkPromptTest {
    @Test
    fun `slices transcript up to target message id and wraps in forked_context`() {
        val messages =
            listOf(
                ChatMessage(id = "m1", isUser = true, parts = listOf(ChatPart.Text("First question"))),
                ChatMessage(id = "m2", isUser = false, parts = listOf(ChatPart.Text("First answer"))),
                ChatMessage(id = "m3", isUser = true, parts = listOf(ChatPart.Text("Later question"))),
            )

        val prompt = buildForkContextPrompt(messages, "m2")
        assertTrue(prompt.contains("<forked_context>"))
        assertTrue(prompt.contains("</forked_context>"))
        assertTrue(prompt.contains("User: First question"))
        assertTrue(prompt.contains("Assistant: First answer"))
        assertFalse(prompt.contains("Later question"))
    }

    @Test
    fun `returns empty string for empty transcript, unknown id, or non-text-only messages`() {
        assertEquals("", buildForkContextPrompt(emptyList(), null))

        val messages =
            listOf(
                ChatMessage(id = "m1", isUser = true, parts = listOf(ChatPart.Text("Hello"))),
            )
        assertEquals("", buildForkContextPrompt(messages, "missing-id"))

        val nonTextOnly =
            listOf(
                ChatMessage(id = "m1", isUser = false, parts = listOf(ChatPart.Reasoning("thinking"))),
            )
        assertEquals("", buildForkContextPrompt(nonTextOnly, "m1"))
    }

    @Test
    fun `drops oldest whole messages when exceeding budget`() {
        val oldText = "A".repeat(2_500)
        val recentText = "B".repeat(2_500)
        val messages =
            listOf(
                ChatMessage(id = "m1", isUser = true, parts = listOf(ChatPart.Text(oldText))),
                ChatMessage(id = "m2", isUser = false, parts = listOf(ChatPart.Text(recentText))),
            )

        val prompt = buildForkContextPrompt(messages, "m2")
        assertFalse(prompt.contains(oldText))
        assertTrue(prompt.contains("Assistant: $recentText"))
    }

    @Test
    fun `preserves UTF-16 surrogate pairs and balances unmatched code fences on oversized message`() {
        val prefix = "😀".repeat(2_500)
        val oversized = "$prefix\n```kotlin\nval x = 1\n```\n"
        val messages =
            listOf(
                ChatMessage(id = "m1", isUser = false, parts = listOf(ChatPart.Text(oversized))),
            )

        val prompt = buildForkContextPrompt(messages, "m1")
        assertFalse(prompt.any { Character.isLowSurrogate(it) && prompt.indexOf(it) == 0 })
        val fenceCount = Regex("(?m)^\\s*```").findAll(prompt).count()
        assertEquals(0, fenceCount % 2)
    }

    @Test
    fun `formatForkedTitle avoids duplicating Fork suffix`() {
        assertNull(formatForkedTitle("   "))
        assertEquals("Chat (Fork)", formatForkedTitle("Chat"))
        assertEquals("Chat (Fork)", formatForkedTitle("Chat (Fork)"))
    }
}
