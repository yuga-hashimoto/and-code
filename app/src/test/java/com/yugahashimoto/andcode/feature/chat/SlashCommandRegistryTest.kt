package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlashCommandRegistryTest {
    @Test
    fun `a bare app command typed in full is the app's`() {
        assertEquals(SlashAction.MODEL, SlashCommandRegistry.appCommandFor("/model", emptyList(), emptyList())?.action)
        assertEquals(SlashAction.HELP, SlashCommandRegistry.appCommandFor("  /HELP ", emptyList(), emptyList())?.action)
    }

    @Test
    fun `text that is more than an app command goes to the agent`() {
        assertNull(SlashCommandRegistry.appCommandFor("/model gpt-5", emptyList(), emptyList()))
        assertNull(SlashCommandRegistry.appCommandFor("/mod", emptyList(), emptyList()))
        assertNull(SlashCommandRegistry.appCommandFor("what does /help do?", emptyList(), emptyList()))
    }

    @Test
    fun `a name the backend advertises stays the backend's`() {
        assertNull(SlashCommandRegistry.appCommandFor("/clear", listOf(OpenCodeCommand("clear")), emptyList()))
        assertNull(SlashCommandRegistry.appCommandFor("/help", emptyList(), listOf(OpenCodeSkill("help"))))
    }
}
