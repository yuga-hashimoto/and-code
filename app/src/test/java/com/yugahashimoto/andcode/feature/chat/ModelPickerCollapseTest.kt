package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerCollapseTest {
    private fun collapsed(
        choices: Map<String, Boolean> = emptyMap(),
        holdsSelection: Boolean = false,
        onlyGroup: Boolean = false,
        query: String = "",
    ) = isProviderGroupCollapsed("rt/openai", choices, holdsSelection, onlyGroup, query)

    @Test
    fun `groups start collapsed except the one holding the selected model or the only one`() {
        assertTrue(collapsed())
        assertFalse(collapsed(holdsSelection = true))
        assertFalse(collapsed(onlyGroup = true))
    }

    @Test
    fun `the user's own open or close of a group wins over the default`() {
        val closed = emptyMap<String, Boolean>().withGroupToggled("rt/openai", collapsed = false)
        assertEquals(mapOf("rt/openai" to false), closed)
        assertTrue(collapsed(closed, holdsSelection = true))

        val reopened = closed.withGroupToggled("rt/openai", collapsed = true)
        assertFalse(collapsed(reopened))
    }

    @Test
    fun `active search query expands collapsed provider groups so matches remain visible`() {
        assertFalse(collapsed(query = "gpt"))
        assertFalse(collapsed(mapOf("rt/openai" to false), query = "gpt"))
        assertTrue(collapsed(query = "   "))
    }

    @Test
    fun `a row outside its provider's group names the provider`() {
        assertEquals("DeepSeek · deepseek-v4.1-flash", modelRowSubtitle("DeepSeek", "deepseek-v4.1-flash"))
        assertEquals("deepseek-v4.1-flash", modelRowSubtitle(null, "deepseek-v4.1-flash"))
        assertEquals("deepseek-v4.1-flash", modelRowSubtitle(" ", "deepseek-v4.1-flash"))
    }
}
