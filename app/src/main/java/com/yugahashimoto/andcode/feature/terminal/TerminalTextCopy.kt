package com.yugahashimoto.andcode.feature.terminal

/**
 * Plain-text extraction for copying terminal output.
 *
 * Styled spans and the cursor highlight exist only for display; copied text drops all styling,
 * trims trailing spaces per row, and caps bulk copies so a large scrollback cannot exceed
 * Android's clipboard binder transaction limit.
 */
object TerminalTextCopy {
    /** Maximum number of trailing scrollback lines copied by "Copy all". */
    const val DEFAULT_MAX_LINES = 2_000

    /** Extracts one line as plain text without styling, cursor cell, or trailing spaces. */
    fun plainLine(line: StyledLine): String = line.text.trimEnd()

    /**
     * Extracts the scrollback as plain text, one line per row, capped at the last [maxLines].
     */
    fun plainOutput(
        lines: List<StyledLine>,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): CopiedOutput {
        require(maxLines > 0) { "maxLines must be positive" }
        val truncated = lines.size > maxLines
        val slice = if (truncated) lines.takeLast(maxLines) else lines
        val text = slice.joinToString("\n", transform = ::plainLine)
        return CopiedOutput(text = text, lineCount = slice.size, truncated = truncated)
    }
}

/** Result of [TerminalTextCopy.plainOutput], recording whether older lines were dropped. */
data class CopiedOutput(
    val text: String,
    val lineCount: Int,
    val truncated: Boolean,
)
