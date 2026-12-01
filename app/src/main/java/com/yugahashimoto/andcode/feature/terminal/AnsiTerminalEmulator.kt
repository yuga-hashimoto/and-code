package com.yugahashimoto.andcode.feature.terminal

import kotlin.math.max
import kotlin.math.min

/**
 * A small VT100/xterm interpreter that turns a shell's byte stream into styled lines.
 *
 * It is deliberately line oriented: there is one growing list of lines (the scrollback) and a
 * cursor inside it. That is enough for everything a shell session does - prompts, line editing,
 * colours, progress bars that rewrite a line, `clear` - without a fixed-size screen. The last [rows]
 * lines are "the screen" that absolute positions and scroll regions address, which is also enough
 * for TUIs that draw inline below the shell (Codex and Claude Code in their inline modes): they ask
 * where the cursor is, and insert history above themselves with a scroll region. What it does not
 * do is the alternate screen or mouse input, so `vim` or `htop` will not render. Sequences it does
 * not know are consumed and ignored rather than printed, so they never corrupt the text.
 *
 * Not thread-safe; callers serialise [feed], [resize], [resetScrollRegion], [clear], [snapshot] and
 * [takeReplies].
 *
 * @param columns the width the program was told about; text wraps there like on a real terminal
 * @param rows the height the program was told about; the last [rows] lines are the screen
 * @param maxLines how many lines of scrollback to keep; the oldest are dropped first
 */
class AnsiTerminalEmulator(
    columns: Int = DEFAULT_COLUMNS,
    rows: Int = DEFAULT_ROWS,
    private val maxLines: Int = DEFAULT_MAX_LINES,
) {
    private var columns = columns
    private var rows = rows

    init {
        require(columns > 0) { "columns must be positive" }
        require(rows > 0) { "rows must be positive" }
        require(maxLines > 0) { "maxLines must be positive" }
    }

    private enum class Mode { GROUND, ESCAPE, CSI, STRING, STRING_ESCAPE, SKIP_ONE }

    private val lines = ArrayDeque<Row>().apply { addLast(Row()) }
    private val styleTable = arrayListOf(TerminalStyle())
    private val styleIds = hashMapOf(TerminalStyle() to DEFAULT_STYLE)

    private var mode = Mode.GROUND
    private val csiBuffer = StringBuilder()

    private var cursorRow = 0
    private var cursorColumn = 0

    /** True after a character landed in the last column: the wrap happens on the next one. */
    private var wrapPending = false
    private var savedRow = 0
    private var savedColumn = 0

    /** The scroll region as screen rows; a null bottom means the last row. */
    private var marginTop = 0
    private var marginBottom: Int? = null

    /** Answers to the program's queries, waiting for [takeReplies]. */
    private val replies = StringBuilder()

    private var style = TerminalStyle()
    private var styleId = DEFAULT_STYLE

    /** Whether the running program has enabled bracketed paste (`CSI ?2004h`). */
    var bracketedPaste: Boolean = false
        private set

    private var revision = 0L
    private var cachedSnapshot: TerminalSnapshot? = null

    fun feed(chunk: String) {
        if (chunk.isEmpty()) return
        chunk.forEach(::process)
        revision++
    }

    /**
     * Follows a change of screen size. Text already on screen stays as it was wrapped; new output
     * wraps at the new width, and absolute cursor addressing uses the new height.
     */
    fun resize(
        columns: Int,
        rows: Int,
    ) {
        require(columns > 0) { "columns must be positive" }
        require(rows > 0) { "rows must be positive" }
        if (columns == this.columns && rows == this.rows) return
        // A wrap that is pending means the last column is filled. On a wider screen the line has
        // room again, so the next character goes after it; otherwise the wrap still has to happen,
        // or that character would overwrite the last one.
        if (wrapPending && columns > this.columns) {
            cursorColumn++
            wrapPending = false
        }
        if (rows < this.rows) dropBlankLinesBelowCursor(screenRows = rows, most = this.rows - rows)
        this.columns = columns
        this.rows = rows
        cursorColumn = cursorColumn.coerceAtMost(columns - 1)
        savedColumn = savedColumn.coerceAtMost(columns - 1)
        // As on xterm, a new size resets the scroll region.
        marginTop = 0
        marginBottom = null
        revision++
    }

    /**
     * As on xterm, a shorter screen first gives up the blank lines below the cursor, at most as many
     * as it lost. Pushing them into view instead would leave a cursor near the top of a cleared screen
     * above it, with nothing but blank rows left to show.
     */
    private fun dropBlankLinesBelowCursor(
        screenRows: Int,
        most: Int,
    ) {
        var remaining = most
        while (remaining > 0 && lines.size > screenRows && lines.size > cursorRow + 1 && lines.last().isBlank) {
            lines.removeLast()
            remaining--
        }
    }

    /**
     * What the program asked the terminal (where the cursor is, what kind of terminal this is), to be
     * written back to its input. Programs that ask wait for the answer, and without it guess wrong:
     * Codex draws its inline screen at the top, over earlier output. Empty when nothing was asked.
     */
    fun takeReplies(): String {
        if (replies.isEmpty()) return ""
        return replies.toString().also { replies.setLength(0) }
    }

    /** Gives the whole screen back after a program ended without releasing its scroll region. */
    fun resetScrollRegion() {
        marginTop = 0
        marginBottom = null
    }

    /** Empties the scrollback and homes the cursor; the current text style is kept. */
    fun clear() {
        lines.clear()
        lines.addLast(Row())
        cursorRow = 0
        cursorColumn = 0
        savedRow = 0
        savedColumn = 0
        marginTop = 0
        marginBottom = null
        wrapPending = false
        revision++
    }

    fun snapshot(): TerminalSnapshot {
        cachedSnapshot?.takeIf { it.revision == revision }?.let { return it }
        return TerminalSnapshot(
            lines = lines.map { it.styled(styleTable) },
            cursorRow = cursorRow,
            cursorColumn = cursorColumn,
            revision = revision,
            bracketedPaste = bracketedPaste,
        ).also { cachedSnapshot = it }
    }

    private fun process(ch: Char) {
        when (mode) {
            Mode.GROUND -> ground(ch)
            Mode.ESCAPE -> escape(ch)
            Mode.CSI -> csi(ch)
            Mode.STRING -> string(ch)
            Mode.STRING_ESCAPE -> stringEscape(ch)
            Mode.SKIP_ONE -> mode = Mode.GROUND
        }
    }

    private fun ground(ch: Char) {
        when {
            ch == ESC -> mode = Mode.ESCAPE
            ch == '\r' -> carriageReturn()
            ch == '\n' || ch == VERTICAL_TAB || ch == FORM_FEED -> lineFeed()
            ch == '\b' -> moveColumn(cursorColumn - 1)
            ch == '\t' -> moveColumn(min(((cursorColumn / TAB_WIDTH) + 1) * TAB_WIDTH, columns - 1))
            ch < ' ' || ch == DELETE -> Unit
            else -> print(ch)
        }
    }

    private fun escape(ch: Char) {
        mode = Mode.GROUND
        when (ch) {
            '[' -> {
                csiBuffer.setLength(0)
                mode = Mode.CSI
            }
            ']', 'P', 'X', '^', '_' -> mode = Mode.STRING
            '(', ')', '*', '+', '#' -> mode = Mode.SKIP_ONE
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> lineFeed()
            'E' -> {
                carriageReturn()
                lineFeed()
            }
            'M' -> reverseIndex()
            'c' -> reset()
            ESC -> mode = Mode.ESCAPE
            else -> Unit
        }
    }

    private fun csi(ch: Char) {
        when {
            ch == ESC -> mode = Mode.ESCAPE
            ch == CAN || ch == SUB -> mode = Mode.GROUND
            ch in '@'..'~' -> {
                mode = Mode.GROUND
                dispatchCsi(ch, csiBuffer.toString())
            }
            csiBuffer.length >= MAX_CSI_LENGTH -> mode = Mode.GROUND
            else -> csiBuffer.append(ch)
        }
    }

    /** Operating-system and device-control strings (window titles and the like) carry no text. */
    private fun string(ch: Char) {
        when (ch) {
            BEL, CAN, SUB -> mode = Mode.GROUND
            ESC -> mode = Mode.STRING_ESCAPE
        }
    }

    private fun stringEscape(ch: Char) {
        if (ch == '\\') {
            mode = Mode.GROUND
        } else {
            mode = Mode.GROUND
            escape(ch)
        }
    }

    private fun dispatchCsi(
        command: Char,
        raw: String,
    ) {
        // Private modes (`?25l`, `?1049h`...) switch features this emulator does not have, except
        // bracketed paste (`?2004h`/`l`) which the paste action uses to wrap multi-line pastes.
        if (raw.isNotEmpty() && raw[0] in "?<=>") {
            if (raw[0] == '?' && (command == 'h' || command == 'l')) {
                dispatchPrivateMode(enable = command == 'h', raw = raw.substring(1))
            }
            return
        }
        val parsed = raw.split(';', ':').map { it.toIntOrNull() }
        // No valid parameter is negative, and an absent one means "default" (which SGR reads as 0), so
        // a sequence that carries one is garbage: ignore it whole rather than guess.
        if (parsed.any { it != null && it < 0 }) return
        // The stream is untrusted (a `cat` of any file will do): an absurd count must clamp, not
        // overflow the arithmetic below. Digits beyond Int already parse as absent.
        val params = parsed.map { it?.coerceAtMost(MAX_PARAMETER) }
        val first = params.firstOrNull()
        val count = max(1, first ?: 1)
        when (command) {
            'A' -> moveRow(cursorRow - count)
            'B' -> moveRow(cursorRow + count)
            'C' -> moveColumn(cursorColumn + count)
            'D' -> moveColumn(cursorColumn - count)
            'E' -> {
                moveRow(cursorRow + count)
                moveColumn(0)
            }
            'F' -> {
                moveRow(cursorRow - count)
                moveColumn(0)
            }
            'G' -> moveColumn(count - 1)
            'H', 'f' -> position(row = max(1, first ?: 1), column = max(1, params.getOrNull(1) ?: 1))
            'd' -> position(row = count, column = cursorColumn + 1)
            'J' -> eraseDisplay(first ?: 0)
            'K' -> eraseLine(first ?: 0)
            'P' -> current().delete(cursorColumn, count)
            '@' -> current().insert(cursorColumn, count, columns)
            'X' -> current().erase(cursorColumn, cursorColumn + count - 1)
            'm' -> sgr(params)
            's' -> saveCursor()
            'u' -> restoreCursor()
            'r' -> setScrollRegion(params.getOrNull(0), params.getOrNull(1))
            'S' -> scrollUp(count)
            // With more parameters this is an old mouse-tracking request, not a scroll.
            'T' -> if (params.size <= 1) scrollDown(count)
            'n' -> reportStatus(first)
            'c' -> if (first == null || first == 0) replies.append(DEVICE_ATTRIBUTES)
            else -> Unit
        }
    }

    private fun print(ch: Char) {
        if (wrapPending) {
            carriageReturn()
            lineFeed()
        }
        current().write(cursorColumn, ch, styleId)
        if (cursorColumn >= columns - 1) {
            wrapPending = true
        } else {
            cursorColumn++
        }
    }

    private fun carriageReturn() {
        cursorColumn = 0
        wrapPending = false
    }

    private fun lineFeed() {
        wrapPending = false
        if (hasScrollRegion() && screenRow() == bottomMargin()) {
            scrollUp(1)
            return
        }
        if (cursorRow >= lines.size - 1) {
            lines.addLast(Row())
            cursorRow = lines.size - 1
            trimScrollback()
        } else {
            cursorRow++
        }
    }

    private fun trimScrollback() {
        while (lines.size > maxLines) {
            lines.removeFirst()
            cursorRow = max(0, cursorRow - 1)
            savedRow = max(0, savedRow - 1)
        }
    }

    /** Up one line, or at the top of the scroll region, scrolls the region down to make room. */
    private fun reverseIndex() {
        wrapPending = false
        // Not [screenRow]: a cursor in the scrollback is not on the top row, and just moves up.
        if (cursorRow - screenTop() == marginTop) scrollDown(1) else moveRow(cursorRow - 1)
    }

    private fun screenTop(): Int = max(0, lines.size - rows)

    /** The cursor's row on the screen; 0 when it was moved up into the scrollback. */
    private fun screenRow(): Int = max(0, cursorRow - screenTop())

    private fun bottomMargin(): Int = min(marginBottom ?: (rows - 1), rows - 1)

    private fun hasScrollRegion(): Boolean = marginTop > 0 || bottomMargin() < rows - 1

    /** Sets the scroll region (1-based, inclusive) and homes the cursor; anything invalid resets it. */
    private fun setScrollRegion(
        top: Int?,
        bottom: Int?,
    ) {
        val first = max(1, top ?: 1) - 1
        val last = min(bottom?.takeIf { it > 0 } ?: rows, rows) - 1
        if (first < last) {
            marginTop = first
            marginBottom = last.takeIf { it < rows - 1 }
        } else {
            marginTop = 0
            marginBottom = null
        }
        position(row = 1, column = 1)
    }

    /** Gives every screen row a line, so rows below the output can scroll like the rest. */
    private fun fillScreen() {
        while (lines.size < rows) lines.addLast(Row())
    }

    /**
     * Moves the scroll region's lines up by [count], blank lines entering at its bottom. When the
     * region starts at the top of the screen the lines leaving it go to the scrollback, as on xterm:
     * a line is added below the region, which moves the screen down by one in the list.
     */
    private fun scrollUp(count: Int) {
        fillScreen()
        val top = marginTop
        val bottom = bottomMargin()
        val cursorOnScreen = cursorRow - screenTop()
        val savedOnScreen = savedRow - screenTop()
        repeat(min(count, bottom - top + 1)) {
            val screen = screenTop()
            if (top == 0) {
                lines.add(screen + bottom + 1, Row())
            } else {
                lines.removeAt(screen + top)
                lines.add(screen + bottom, Row())
            }
        }
        cursorRow = (screenTop() + cursorOnScreen).coerceIn(0, lines.size - 1)
        savedRow = (screenTop() + savedOnScreen).coerceIn(0, lines.size - 1)
        trimScrollback()
    }

    /** Moves the scroll region's lines down by [count]; the bottom ones are lost, blank ones enter at the top. */
    private fun scrollDown(count: Int) {
        fillScreen()
        val top = marginTop
        val bottom = bottomMargin()
        repeat(min(count, bottom - top + 1)) {
            val screen = screenTop()
            lines.removeAt(screen + bottom)
            lines.add(screen + top, Row())
        }
        trimScrollback()
    }

    private fun reportStatus(request: Int?) {
        when (request) {
            5 -> replies.append("$ESC[0n")
            6 -> replies.append("$ESC[${screenRow() + 1};${cursorColumn + 1}R")
        }
    }

    private fun moveColumn(target: Int) {
        wrapPending = false
        cursorColumn = target.coerceIn(0, columns - 1)
    }

    private fun moveRow(target: Int) {
        wrapPending = false
        cursorRow = target.coerceIn(0, lines.size - 1)
    }

    /** Addresses the last [rows] lines, which is what an "absolute" position means with scrollback. */
    private fun position(
        row: Int,
        column: Int,
    ) {
        val windowTop = max(0, lines.size - rows)
        val target = windowTop + min(row, rows) - 1
        while (lines.size <= target) lines.addLast(Row())
        trimScrollback()
        moveRow(min(target, lines.size - 1))
        moveColumn(column - 1)
    }

    private fun eraseLine(mode: Int) {
        val row = current()
        when (mode) {
            0 -> row.truncate(cursorColumn)
            1 -> row.erase(0, cursorColumn)
            else -> row.truncate(0)
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                current().truncate(cursorColumn)
                for (index in cursorRow + 1 until lines.size) lines[index].truncate(0)
                // Lines below can go only while that does not move a screen the cursor is on: once it
                // is full, dropping one would shift every row a program addresses afterwards. A cursor
                // moved up into the scrollback is on no screen row, so what follows it goes, and new
                // output stays in view.
                val onScreen = cursorRow >= screenTop()
                while (lines.size > cursorRow + 1 && (!onScreen || lines.size <= rows)) lines.removeLast()
            }
            1 -> {
                val windowTop = max(0, lines.size - rows)
                for (index in windowTop until cursorRow) lines[index].truncate(0)
                current().erase(0, cursorColumn)
            }
            else -> {
                lines.clear()
                lines.addLast(Row())
                cursorRow = 0
                savedRow = 0
                wrapPending = false
            }
        }
    }

    private fun saveCursor() {
        savedRow = cursorRow
        savedColumn = cursorColumn
    }

    private fun restoreCursor() {
        moveRow(savedRow)
        moveColumn(savedColumn)
    }

    private fun dispatchPrivateMode(
        enable: Boolean,
        raw: String,
    ) {
        for (part in raw.split(';')) {
            if (part.toIntOrNull() == MODE_BRACKETED_PASTE) {
                bracketedPaste = enable
            }
        }
    }

    private fun reset() {
        clear()
        style = TerminalStyle()
        styleId = DEFAULT_STYLE
        bracketedPaste = false
    }

    private fun current(): Row = lines[cursorRow]

    private fun sgr(params: List<Int?>) {
        var next = style
        var index = 0
        val codes = params.ifEmpty { listOf(0) }
        while (index < codes.size) {
            val code = codes[index] ?: 0
            index++
            when (code) {
                0 -> next = TerminalStyle()
                1 -> next = next.copy(bold = true)
                3 -> next = next.copy(italic = true)
                4 -> next = next.copy(underline = true)
                7 -> next = next.copy(inverse = true)
                22 -> next = next.copy(bold = false)
                23 -> next = next.copy(italic = false)
                24 -> next = next.copy(underline = false)
                27 -> next = next.copy(inverse = false)
                in 30..37 -> next = next.copy(foreground = TerminalPalette.ansi(code - 30))
                in 40..47 -> next = next.copy(background = TerminalPalette.ansi(code - 40))
                in 90..97 -> next = next.copy(foreground = TerminalPalette.ansi(code - 90 + 8))
                in 100..107 -> next = next.copy(background = TerminalPalette.ansi(code - 100 + 8))
                39 -> next = next.copy(foreground = null)
                49 -> next = next.copy(background = null)
                38, 48 -> {
                    val color = extendedColor(codes, index)
                    index = color.nextIndex
                    if (color.value != null) {
                        next = if (code == 38) next.copy(foreground = color.value) else next.copy(background = color.value)
                    }
                }
            }
        }
        style = next
        styleId = styleIds[next] ?: internStyle(next)
    }

    /**
     * Styles are interned so a cell costs one int. A stream that never repeats a colour (a truecolour
     * gradient, or random bytes that happen to spell SGR codes) would grow the table without end, so
     * past [MAX_STYLES] new styles are drawn in the default style instead.
     */
    private fun internStyle(next: TerminalStyle): Int {
        if (styleTable.size >= MAX_STYLES) return DEFAULT_STYLE
        styleTable.add(next)
        return styleTable.lastIndex.also { styleIds[next] = it }
    }

    private class ExtendedColor(val value: Int?, val nextIndex: Int)

    /** Reads the `5;n` or `2;r;g;b` that follows a 38/48 code, tolerating a truncated sequence. */
    private fun extendedColor(
        codes: List<Int?>,
        start: Int,
    ): ExtendedColor =
        when (codes.getOrNull(start)) {
            EXTENDED_INDEXED ->
                ExtendedColor(
                    value = codes.getOrNull(start + 1)?.let { TerminalPalette.indexed(it.coerceIn(0, 255)) },
                    nextIndex = start + 2,
                )
            EXTENDED_RGB ->
                ExtendedColor(
                    value =
                        if (start + 3 < codes.size) {
                            TerminalPalette.rgb(codes[start + 1] ?: 0, codes[start + 2] ?: 0, codes[start + 3] ?: 0)
                        } else {
                            null
                        },
                    nextIndex = start + 4,
                )
            else -> ExtendedColor(value = null, nextIndex = start)
        }

    /** One line of cells: characters and, per character, an index into the style table. */
    private class Row {
        private var chars = CharArray(INITIAL_CAPACITY)
        private var styles = IntArray(INITIAL_CAPACITY)
        private var length = 0
        private var cached: StyledLine? = null

        val isBlank: Boolean get() = length == 0

        fun write(
            column: Int,
            ch: Char,
            styleId: Int,
        ) {
            ensureCapacity(column + 1)
            if (column > length) fill(length, column, ' ', DEFAULT_STYLE)
            chars[column] = ch
            styles[column] = styleId
            if (column >= length) length = column + 1
            cached = null
        }

        fun truncate(column: Int) {
            if (column < length) {
                length = column
                cached = null
            }
        }

        /** Blanks `[from, toInclusive]`; when that reaches the end of the text the blanks are dropped. */
        fun erase(
            from: Int,
            toInclusive: Int,
        ) {
            if (from >= length) return
            val end = min(toInclusive, length - 1)
            fill(from, end + 1, ' ', DEFAULT_STYLE)
            if (end >= length - 1) length = from
            cached = null
        }

        fun delete(
            column: Int,
            count: Int,
        ) {
            if (column >= length) return
            val removed = min(count, length - column)
            System.arraycopy(chars, column + removed, chars, column, length - column - removed)
            System.arraycopy(styles, column + removed, styles, column, length - column - removed)
            length -= removed
            cached = null
        }

        fun insert(
            column: Int,
            count: Int,
            maxLength: Int,
        ) {
            if (column >= length) return
            val newLength = min(length + count, maxLength)
            ensureCapacity(newLength)
            val moved = newLength - (column + count)
            if (moved > 0) {
                System.arraycopy(chars, column, chars, column + count, moved)
                System.arraycopy(styles, column, styles, column + count, moved)
            }
            fill(column, min(column + count, newLength), ' ', DEFAULT_STYLE)
            length = newLength
            cached = null
        }

        fun styled(table: List<TerminalStyle>): StyledLine = cached ?: build(table).also { cached = it }

        private fun build(table: List<TerminalStyle>): StyledLine {
            val spans = ArrayList<TerminalSpan>()
            var start = 0
            while (start < length) {
                val id = styles[start]
                var end = start + 1
                while (end < length && styles[end] == id) end++
                if (id != DEFAULT_STYLE) spans += TerminalSpan(start, end, table[id])
                start = end
            }
            return StyledLine(String(chars, 0, length), spans)
        }

        private fun fill(
            from: Int,
            until: Int,
            ch: Char,
            styleId: Int,
        ) {
            for (index in from until until) {
                chars[index] = ch
                styles[index] = styleId
            }
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= chars.size) return
            val grown = max(needed, chars.size * 2)
            chars = chars.copyOf(grown)
            styles = styles.copyOf(grown)
        }

        private companion object {
            const val INITIAL_CAPACITY = 16
        }
    }

    companion object {
        const val DEFAULT_COLUMNS = 80
        const val DEFAULT_ROWS = 24
        const val DEFAULT_MAX_LINES = 10_000

        private const val ESC = '\u001b'
        private const val BEL = '\u0007'
        private const val CAN = '\u0018'
        private const val SUB = '\u001a'
        private const val DELETE = '\u007f'
        private const val VERTICAL_TAB = '\u000b'
        private const val FORM_FEED = '\u000c'
        private const val TAB_WIDTH = 8
        private const val MAX_CSI_LENGTH = 128
        private const val MAX_PARAMETER = 9_999
        private const val MAX_STYLES = 4_096

        /** A VT220 with ANSI colour, the usual answer; programs only need some answer to stop waiting. */
        private const val DEVICE_ATTRIBUTES = "\u001b[?62;22c"
        private const val DEFAULT_STYLE = 0
        private const val EXTENDED_INDEXED = 5
        private const val EXTENDED_RGB = 2
        private const val MODE_BRACKETED_PASTE = 2004
    }
}
