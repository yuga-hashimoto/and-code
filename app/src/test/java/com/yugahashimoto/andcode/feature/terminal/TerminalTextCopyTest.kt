package com.yugahashimoto.andcode.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalTextCopyTest {
    @Test
    fun `plainLine drops styling and trims trailing spaces while keeping leading indent`() {
        val line =
            StyledLine(
                text = "  session-id-1234   ",
                spans = listOf(TerminalSpan(2, 17, TerminalStyle(foreground = TerminalPalette.ansi(2), bold = true))),
            )

        assertEquals("  session-id-1234", TerminalTextCopy.plainLine(line))
    }

    @Test
    fun `plainLine from emulator output does not include the cursor highlight or padding`() {
        val terminal = AnsiTerminalEmulator(columns = 40, rows = 10)
        // Print coloured text, then move the cursor well past the end of the line.
        terminal.feed("\u001b[36mhello\u001b[0m\u001b[10C")

        val snapshot = terminal.snapshot()
        assertEquals(15, snapshot.cursorColumn)
        assertEquals("hello", TerminalTextCopy.plainLine(snapshot.lines.single()))
    }

    @Test
    fun `plainOutput joins lines with newlines and trims trailing spaces on each row`() {
        val lines =
            listOf(
                StyledLine("first   ", listOf(TerminalSpan(0, 5, TerminalStyle(bold = true)))),
                StyledLine("   "),
                StyledLine("  third  "),
            )

        val result = TerminalTextCopy.plainOutput(lines)

        assertEquals("first\n\n  third", result.text)
        assertEquals(3, result.lineCount)
        assertFalse(result.truncated)
    }

    @Test
    fun `plainOutput caps to the last maxLines and reports truncation`() {
        val lines = List(10) { StyledLine("line $it   ") }

        val result = TerminalTextCopy.plainOutput(lines, maxLines = 4)

        assertEquals("line 6\nline 7\nline 8\nline 9", result.text)
        assertEquals(4, result.lineCount)
        assertTrue(result.truncated)
    }

    @Test
    fun `plainOutput at the exact cap is not marked truncated`() {
        val lines = List(4) { StyledLine("line $it") }

        val result = TerminalTextCopy.plainOutput(lines, maxLines = 4)

        assertEquals("line 0\nline 1\nline 2\nline 3", result.text)
        assertEquals(4, result.lineCount)
        assertFalse(result.truncated)
    }
}
