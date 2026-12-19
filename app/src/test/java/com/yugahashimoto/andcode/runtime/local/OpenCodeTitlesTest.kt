package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeTitlesTest {
    private fun message(
        role: String,
        text: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = "m-$role-${text.hashCode()}", sessionId = "s", role = role),
        parts = listOf(OpenCodePart(type = "text", text = text)),
    )

    @Test
    fun `OpenCode placeholders are recognised`() {
        assertTrue(isOpenCodeDefaultTitle("New session - 2026-12-19T14:39:28.123Z"))
        assertTrue(isOpenCodeDefaultTitle("Child session - 2026-12-19T14:39:28Z"))
        assertTrue(isOpenCodeDefaultTitle(""))
        assertFalse(isOpenCodeDefaultTitle("Fix the login bug"))
        assertFalse(isOpenCodeDefaultTitle("New session - planning"))
    }

    @Test
    fun `a placeholder is replaced by the first line of the first prompt`() {
        val messages = listOf(message("user", "\n  Fix the login bug on Android  \nand add a test"), message("assistant", "Sure"))

        assertEquals(
            "Fix the login bug on Android",
            openCodeDisplayTitle("New session - 2026-12-19T14:39:28.123Z", customTitle = null) { messages },
        )
    }

    @Test
    fun `a long first line is cut with an ellipsis`() {
        val prompt = "a".repeat(60)

        val title = openCodeDisplayTitle("", customTitle = null) { listOf(message("user", prompt)) }

        assertEquals("a".repeat(40) + "…", title)
    }

    @Test
    fun `the cut never splits an emoji`() {
        val prompt = "a".repeat(39) + "\uD83D\uDE00 and more text"

        val title = openCodeDisplayTitle("", customTitle = null) { listOf(message("user", prompt)) }

        assertEquals("a".repeat(39) + "…", title)
    }

    @Test
    fun `a real server title and a title the user set both win over the stand-in`() {
        val messages = listOf(message("user", "first prompt"))

        assertEquals("Generated title", openCodeDisplayTitle("Generated title", customTitle = null) { messages })
        assertEquals(
            "My name",
            openCodeDisplayTitle("New session - 2026-12-19T14:39:28.123Z", customTitle = "My name") { messages },
        )
    }

    @Test
    fun `with no stored prompt the placeholder stays`() {
        val placeholder = "New session - 2026-12-19T14:39:28.123Z"

        assertEquals(placeholder, openCodeDisplayTitle(placeholder, customTitle = null) { emptyList() })
    }
}
