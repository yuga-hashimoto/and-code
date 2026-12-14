package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatQuoteTest {
    @Test
    fun `quote prefixes every selected line and keeps the draft separate`() {
        assertEquals("> one\n> \n> two\n\nwhy?", quotedPrompt("one\n\ntwo", "why?"))
    }

    @Test
    fun `a quote can be sent alone and missing quotes preserve slash commands`() {
        assertEquals("> one", quotedPrompt("one", ""))
        val command = "/help"
        assertEquals(command, quotedPrompt(null, command))
        assertEquals(command, quotedPrompt("  ", command))
    }
}
