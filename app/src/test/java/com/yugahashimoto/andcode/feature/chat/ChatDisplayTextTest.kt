package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers [boundTextForDisplay], the cap that keeps runaway messages from being measured on main. */
class ChatDisplayTextTest {
    @Test
    fun `text under the cap is returned unchanged`() {
        val text = "a".repeat(MAX_CHAT_DISPLAY_CHARS)

        val bounded = boundTextForDisplay(text)

        assertFalse(bounded.shortened)
        assertEquals(text, bounded.text)
    }

    @Test
    fun `head mode keeps the beginning of a long message`() {
        val text = "a".repeat(MAX_CHAT_DISPLAY_CHARS) + "tail"

        val bounded = boundTextForDisplay(text)

        assertTrue(bounded.shortened)
        assertEquals("a".repeat(MAX_CHAT_DISPLAY_CHARS), bounded.text)
    }

    @Test
    fun `tail mode keeps the newest end of streaming reasoning`() {
        val text = "head" + "b".repeat(MAX_CHAT_DISPLAY_CHARS)

        val bounded = boundTextForDisplay(text, keepTail = true)

        assertTrue(bounded.shortened)
        assertEquals("b".repeat(MAX_CHAT_DISPLAY_CHARS), bounded.text)
    }

    @Test
    fun `head mode never splits a surrogate pair at the cut`() {
        val text = "a".repeat(MAX_CHAT_DISPLAY_CHARS - 1) + "\uD83D\uDE00" + "tail"

        val bounded = boundTextForDisplay(text)

        assertTrue(bounded.shortened)
        // The pair straddles the cap, so the high surrogate must be dropped rather than rendered
        // on its own (which shows a replacement glyph).
        assertEquals(MAX_CHAT_DISPLAY_CHARS - 1, bounded.text.length)
        assertFalse(bounded.text.last().isHighSurrogate())
    }

    @Test
    fun `tail mode never splits a surrogate pair at the cut`() {
        val text = "a".repeat(5) + "\uD83D\uDE00" + "b".repeat(MAX_CHAT_DISPLAY_CHARS - 1)

        val bounded = boundTextForDisplay(text, keepTail = true)

        assertTrue(bounded.shortened)
        assertEquals("b".repeat(MAX_CHAT_DISPLAY_CHARS - 1), bounded.text)
    }

    @Test
    fun `a custom cap is honoured without splitting a pair`() {
        val text = "a\uD83D\uDE00bc"

        val head = boundTextForDisplay(text, maxChars = 2)
        val tail = boundTextForDisplay(text, keepTail = true, maxChars = 2)

        assertEquals("a", head.text)
        assertFalse(head.text.last().isHighSurrogate())
        assertEquals("bc", tail.text)
        assertFalse(tail.text.first().isLowSurrogate())
    }
}
