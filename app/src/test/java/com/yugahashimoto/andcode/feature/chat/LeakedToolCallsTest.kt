package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LeakedToolCallsTest {
    private val dsml =
        """
        <|DSML| calls>
        <|DSML| invoke name="execute">
        <|DSML| parameter name="code" string="true">return "paused";</|DSML| parameter>
        </|DSML| invoke>
        </|DSML| calls>
        """.trimIndent()

    @Test
    fun `a leaked DeepSeek envelope is taken out`() {
        assertEquals("", dsml.withoutLeakedToolCalls())
        assertEquals("Checking.\n\nDone.", "Checking.\n\n$dsml\n\nDone.".withoutLeakedToolCalls())
        val older = "<｜tool▁calls▁begin｜><｜tool▁call▁begin｜>f<｜tool▁sep｜>{}<｜tool▁call▁end｜><｜tool▁calls▁end｜>"
        assertEquals("Hi", "$older\nHi".withoutLeakedToolCalls())
    }

    @Test
    fun `an invoke block is taken out, and one still streaming is cut to the end`() {
        assertEquals("After", "<invoke name=\"read\">\n<parameter name=\"path\">a</parameter>\n</invoke>\nAfter".withoutLeakedToolCalls())
        assertEquals("Intro", "Intro\n<|DSML| calls>\n<|DSML| invoke name=\"e\">".withoutLeakedToolCalls())
    }

    @Test
    fun `markup in code, in prose or in other tags is kept`() {
        val fenced = "```xml\n<invoke name=\"x\">\n</invoke>\n```"
        assertSame(fenced, fenced.withoutLeakedToolCalls())
        val prose = "<invoke> is the tag Claude uses."
        assertSame(prose, prose.withoutLeakedToolCalls())
        val html = "Plain <b>text</b>"
        assertSame(html, html.withoutLeakedToolCalls())
        val explained = "<|DSML| calls> is the outer wrapper.\nIt holds the calls."
        assertSame(explained, explained.withoutLeakedToolCalls())
    }

    @Test
    fun `gaps in kept code are left as they are`() {
        val code = "```\na\n\n\n\nb\n```"
        assertEquals("$code\n\nDone.", "$code\n\n$dsml\n\nDone.".withoutLeakedToolCalls())
    }

    @Test
    fun `the notice for a reply that was only markup is shown as its own card`() {
        assertEquals(ChatErrorKind.MALFORMED_TOOL_CALL, classifyChatError(MALFORMED_TOOL_CALL_MESSAGE))
    }

    @Test
    fun `spaced DSML function_calls envelope is removed while keeping trailing prose on the closing line`() {
        val spaced =
            """
            < | DSML | function_calls>
            < | DSML | invoke name="read">
            < | DSML | parameter name="path" string="true">/tmp/guide.md</ | DSML | parameter>
            </ | DSML | invoke>
            </ | DSML | calls>Starting all three in parallel.
            """.trimIndent()
        assertEquals("Starting all three in parallel.", spaced.withoutLeakedToolCalls())
    }

    @Test
    fun `trailing prose after a single-line or XML closing tag is kept`() {
        val singleLine = "<｜tool▁calls▁begin｜><｜tool▁call▁begin｜>f<｜tool▁call▁end｜><｜tool▁calls▁end｜>Done."
        assertEquals("Done.", singleLine.withoutLeakedToolCalls())
        val xmlWithTrailing = "<invoke name=\"read\">\n<parameter name=\"path\">a</parameter>\n</invoke>Next step."
        assertEquals("Next step.", xmlWithTrailing.withoutLeakedToolCalls())
    }

    @Test
    fun `a line of many leaked blocks is cleaned without running out of stack`() {
        val block = "<｜tool▁calls▁begin｜><｜tool▁call▁begin｜>f<｜tool▁call▁end｜><｜tool▁calls▁end｜>"
        assertEquals("Done.", (block.repeat(2_000) + "Done.").withoutLeakedToolCalls())
    }
}
