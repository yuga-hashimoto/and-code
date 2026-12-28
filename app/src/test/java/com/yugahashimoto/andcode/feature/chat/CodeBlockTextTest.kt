package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CodeBlockTextTest {
    @Test
    fun `blank lines around the code are dropped`() {
        assertEquals("echo hi", "\n\n  \n\necho hi\n\n".withoutBlankEdgeLines())
        assertEquals("a\n\nb", "\r\n\r\na\n\nb\r\n".withoutBlankEdgeLines())
    }

    @Test
    fun `the first line keeps its indentation`() {
        assertEquals("    if (x) {\n        y()\n    }", "\n    if (x) {\n        y()\n    }\n".withoutBlankEdgeLines())
    }

    @Test
    fun `code with nothing to drop is returned as it is`() {
        val code = "  a\nb"
        assertSame(code, code.withoutBlankEdgeLines())
    }

    @Test
    fun `a fence of blank lines is empty`() {
        assertEquals("", "\n  \n".withoutBlankEdgeLines())
    }
}
