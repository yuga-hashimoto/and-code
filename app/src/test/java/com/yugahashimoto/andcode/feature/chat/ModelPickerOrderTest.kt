package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelPickerOrderTest {
    private val first = OpenCodeModel(id = "a", name = "Zeta")
    private val second = OpenCodeModel(id = "b", name = "alpha")
    private val catalog = listOf(first, second)

    @Test
    fun `Codex keeps catalog order even when the names sort differently`() {
        assertEquals(listOf(first, second), catalog.inPickerOrder(LocalAgent.CODEX.targetId))
    }

    @Test
    fun `Claude Code keeps catalog order`() {
        assertEquals(listOf(first, second), catalog.inPickerOrder(LocalAgent.CLAUDE_CODE.targetId))
    }

    @Test
    fun `OpenCode and an unset runtime sort by name ignoring case`() {
        val alphabetical = listOf(second, first)
        assertEquals(alphabetical, catalog.inPickerOrder(LocalAgent.OPEN_CODE.targetId))
        assertEquals(alphabetical, catalog.inPickerOrder(null))
    }
}
