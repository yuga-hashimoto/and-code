package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerCollapseTest {
    @Test
    fun `toggling a provider id adds it when expanded and removes it when collapsed`() {
        val collapsed = emptyList<String>().toggleCollapsedProvider("openai")
        assertEquals(listOf("openai"), collapsed)

        val bothCollapsed = collapsed.toggleCollapsedProvider("anthropic")
        assertEquals(listOf("openai", "anthropic"), bothCollapsed)

        val reopened = bothCollapsed.toggleCollapsedProvider("openai")
        assertEquals(listOf("anthropic"), reopened)
    }

    @Test
    fun `provider group is collapsed only when its id is in the collapsed list and query is blank`() {
        val collapsed = listOf("openai")

        assertTrue(isProviderGroupCollapsed("openai", collapsed, query = ""))
        assertTrue(isProviderGroupCollapsed("openai", collapsed, query = "   "))
        assertFalse(isProviderGroupCollapsed("anthropic", collapsed, query = ""))
    }

    @Test
    fun `active search query expands collapsed provider groups so matches remain visible`() {
        val collapsed = listOf("openai", "anthropic")

        assertFalse(isProviderGroupCollapsed("openai", collapsed, query = "gpt"))
        assertFalse(isProviderGroupCollapsed("anthropic", collapsed, query = "claude"))
    }
}
