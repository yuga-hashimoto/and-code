package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.text.AnnotatedString

sealed interface MarkdownInline {
    val text: String

    data class Plain(override val text: String) : MarkdownInline

    /**
     * Emphasis carries its own parsed children rather than a flat string so a link (or code) nested
     * inside it - e.g. `**http://localhost:4200**` - is still recognized, and rendered clickable,
     * instead of being swallowed as opaque bold text.
     */
    data class Bold(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Italic(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Strikethrough(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Code(override val text: String) : MarkdownInline

    data class Link(override val text: String, val url: String) : MarkdownInline

    data class Image(override val text: String, val url: String) : MarkdownInline
}

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock

    data class DisplayMath(val formula: AnnotatedString, val tex: String) : MarkdownBlock

    data class ComplexMath(val tex: String, val source: String) : MarkdownBlock

    data class CodeBlock(val code: String, val language: String? = null) : MarkdownBlock

    data class BulletList(val items: List<List<MarkdownInline>>) : MarkdownBlock

    data class OrderedList(val items: List<List<MarkdownInline>>) : MarkdownBlock

    data class Blockquote(val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock

    data object HorizontalRule : MarkdownBlock
}

object MarkdownLite {
    private val inlineRegex =
        Regex(
            "`([^`]+)`" +
                "|\\*\\*([^*]+)\\*\\*" +
                "|~~([^~]+)~~" +
                "|!\\[([^\\]]*)\\]\\(([^)\\s]+)\\)" +
                "|\\[([^\\]]+)\\]\\(([^)\\s]+)\\)" +
                "|\\*([^*]+)\\*" +
                "|(?<![\\w@])(https?://[A-Za-z0-9][A-Za-z0-9._~:/?#\\[\\]@!&'()*+,;=%-]*)",
        )
    private val HEADING_REGEX = Regex("^#{1,6}(?=[ \\t]|$)")
    private val ORDERED_REGEX = Regex("^\\d+\\.\\s+")
    private val HR_REGEX = Regex("^(-{3,}|\\*{3,}|_{3,})$")
    private val TABLE_SEP_REGEX = Regex("^[\\s:|]*-[\\s:|-]*$")

    // Accept x+y and 1/2 without treating path names or regex ranges like a-z as arithmetic.
    private val INFIX_MATH = Regex("""(?:\b[a-zA-Z]\b|[0-9)])\s*[+*/<>]\s*(?:\b[a-zA-Z]\b|[0-9(])""")

    fun parse(source: String): List<MarkdownBlock> {
        val lines = source.split("\n")
        val blocks = mutableListOf<MarkdownBlock>()
        val paragraphBuffer = mutableListOf<String>()
        var inCodeSpan = false

        fun flushParagraph() {
            if (paragraphBuffer.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(parseInline(paragraphBuffer.joinToString("\n")))
                paragraphBuffer.clear()
                inCodeSpan = false
            }
        }

        var inDollarFallback = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            val delimiter = trimmed.trimEnd()
            val closingDollar = inDollarFallback && delimiter == "$$"
            val math = if (inCodeSpan || closingDollar) null else displayMath(lines, i, delimiter)
            // A rendered block consumes both markers. On fallback Markdown still
            // handles every line, but the matching $$ must not open another block.
            if (!inCodeSpan && delimiter == "$$" && math == null) inDollarFallback = !inDollarFallback
            when {
                math != null -> {
                    flushParagraph()
                    blocks += math.block
                    i = math.end
                }
                trimmed.startsWith("```") -> {
                    flushParagraph()
                    val language = trimmed.removePrefix("```").trim().ifBlank { null }
                    val codeLines = mutableListOf<String>()
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                        codeLines += lines[i]
                        i++
                    }
                    blocks += MarkdownBlock.CodeBlock(codeLines.joinToString("\n"), language)
                }
                HR_REGEX.matches(trimmed) -> {
                    flushParagraph()
                    blocks += MarkdownBlock.HorizontalRule
                }
                HEADING_REGEX.containsMatchIn(trimmed) -> {
                    flushParagraph()
                    val level = trimmed.takeWhile { it == '#' }.length
                    blocks += MarkdownBlock.Heading(level, parseInline(trimmed.drop(level).trim()))
                }
                trimmed.startsWith("> ") || trimmed == ">" -> {
                    flushParagraph()
                    val quoteLines = mutableListOf<String>()
                    while (i < lines.size && (lines[i].trimStart().startsWith("> ") || lines[i].trimStart() == ">")) {
                        quoteLines += lines[i].trimStart().removePrefix(">").trim()
                        i++
                    }
                    blocks += MarkdownBlock.Blockquote(parseInline(quoteLines.joinToString(" ")))
                    continue
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    flushParagraph()
                    val items = mutableListOf<List<MarkdownInline>>()
                    while (i < lines.size && (lines[i].trimStart().startsWith("- ") || lines[i].trimStart().startsWith("* "))) {
                        items += parseInline(lines[i].trimStart().drop(2).trim())
                        i++
                    }
                    blocks += MarkdownBlock.BulletList(items)
                    continue
                }
                ORDERED_REGEX.containsMatchIn(trimmed) -> {
                    flushParagraph()
                    val items = mutableListOf<List<MarkdownInline>>()
                    while (i < lines.size && ORDERED_REGEX.containsMatchIn(lines[i].trimStart())) {
                        items += parseInline(ORDERED_REGEX.replaceFirst(lines[i].trimStart(), "").trim())
                        i++
                    }
                    blocks += MarkdownBlock.OrderedList(items)
                    continue
                }
                isTableHeader(lines, i) -> {
                    flushParagraph()
                    val headers = splitTableRow(trimmed)
                    i += 2
                    val rows = mutableListOf<List<String>>()
                    while (i < lines.size && lines[i].contains("|") && !lines[i].trimStart().startsWith("```")) {
                        rows += splitTableRow(lines[i].trim())
                        i++
                    }
                    blocks += MarkdownBlock.Table(headers, rows)
                    continue
                }
                trimmed.isBlank() -> flushParagraph()
                else -> {
                    paragraphBuffer += line
                    if ('`' in line) inCodeSpan = continuesCodeSpan(lines, i, inCodeSpan)
                }
            }
            i++
        }
        flushParagraph()
        return blocks
    }

    private fun isTableHeader(
        lines: List<String>,
        i: Int,
    ) = '|' in lines[i] && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1].trim())

    // parseInline protects a multiline code span only when it closes in the same paragraph.
    // Look ahead at most as far as the next backtick, even for a long streaming reply.
    private fun continuesCodeSpan(
        lines: List<String>,
        start: Int,
        wasOpen: Boolean,
    ): Boolean {
        val odd = lines[start].count { it == '`' } % 2 == 1
        if (wasOpen == odd) return false
        for (i in start + 1 until lines.size) {
            val line = lines[i].trimStart()
            if (startsBlock(line) || isTableHeader(lines, i)) return false
            if ('`' in line) return true
        }
        return false
    }

    private fun startsBlock(line: String): Boolean =
        line.isEmpty() || line.startsWith("```") || line.startsWith("- ") || line.startsWith("* ") ||
            line == ">" || line.startsWith("> ") || ORDERED_REGEX.containsMatchIn(line) ||
            HEADING_REGEX.containsMatchIn(line) || HR_REGEX.matches(line)

    private data class Display(val block: MarkdownBlock, val end: Int)

    // Accept a whole display on one line, or markers on their own lines.
    // Leave regex brackets, shell syntax and ordinary prose to Markdown.
    private fun displayMath(
        lines: List<String>,
        start: Int,
        first: String,
    ): Display? {
        val close =
            when {
                first.startsWith("\\[") -> "\\]"
                first.startsWith("$$") -> "$$"
                else -> return null
            }
        val end =
            when {
                first.length == 2 -> closingLine(lines, start, close)
                first.length > 4 && first.endsWith(close) -> start
                else -> null
            } ?: return null
        val tex =
            if (end == start) {
                first.substring(2, first.length - 2).trim()
            } else {
                lines.subList(start + 1, end).joinToString("\n").trim()
            }
        if (!looksLikeMath(tex)) return null
        val native = renderDisplayMath(tex)
        val source = lines.subList(start, end + 1)
        return when {
            native != null -> Display(MarkdownBlock.DisplayMath(native, tex), end)
            // Fallback lays out the entire source, including whitespace, newlines and delimiters.
            source.sumOf { it.length } + (end - start) > MAX_CHAT_DISPLAY_CHARS -> null
            else -> Display(MarkdownBlock.ComplexMath(tex, source.joinToString("\n")), end)
        }
    }

    private fun looksLikeMath(tex: String): Boolean =
        tex.length <= MAX_CHAT_DISPLAY_CHARS &&
            '`' !in tex && "$$" !in tex && "\\]" !in tex &&
            (tex.any { it in "\\_^=" } || INFIX_MATH.containsMatchIn(tex))

    // Stop at Markdown boundaries, especially a new opener in an incomplete streaming reply.
    private fun closingLine(
        lines: List<String>,
        start: Int,
        close: String,
    ): Int? {
        var length = 0
        for (i in start + 1 until lines.size) {
            val line = lines[i].trim()
            if (line == close) return i
            length += lines[i].length
            if (length > MAX_CHAT_DISPLAY_CHARS || isMarkdownBoundary(line)) return null
        }
        return null
    }

    private fun isMarkdownBoundary(line: String): Boolean =
        startsBlock(line) || line.startsWith("$$") || line.startsWith("\\[") || line.startsWith("\\]") ||
            line.startsWith(">") || '`' in line || TABLE_SEP_REGEX.matches(line)

    private fun splitTableRow(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|")
            .split("|")
            .map { it.trim() }

    internal fun parseInline(text: String): List<MarkdownInline> {
        val result = mutableListOf<MarkdownInline>()
        var lastIndex = 0
        // One Matcher for the whole string rather than Regex.findAll, which allocates a new Matcher
        // for every match. On Android each Matcher construction copies the input into ICU, so a
        // long message with many inline spans became O(length x matches) on the main thread.
        val matcher = inlineRegex.toPattern().matcher(text)
        while (matcher.find()) {
            if (matcher.start() > lastIndex) {
                result += MarkdownInline.Plain(text.substring(lastIndex, matcher.start()))
            }
            val code = matcher.group(1)
            val bold = matcher.group(2)
            val strike = matcher.group(3)
            val imageAlt = matcher.group(4)
            val imageUrl = matcher.group(5)
            val linkText = matcher.group(6)
            val linkUrl = matcher.group(7)
            val italic = matcher.group(8)
            val bareUrl = matcher.group(9)
            when {
                code != null -> result += MarkdownInline.Code(code)
                bold != null -> result += MarkdownInline.Bold(parseInline(bold))
                strike != null -> result += MarkdownInline.Strikethrough(parseInline(strike))
                imageAlt != null && imageUrl != null -> result += MarkdownInline.Image(imageAlt, imageUrl)
                linkText != null && linkUrl != null -> result += MarkdownInline.Link(linkText, linkUrl)
                italic != null -> result += MarkdownInline.Italic(parseInline(italic))
                bareUrl != null -> {
                    val url = trimUrlTail(bareUrl)
                    result += MarkdownInline.Link(url, url)
                    if (url.length < bareUrl.length) {
                        result += MarkdownInline.Plain(bareUrl.substring(url.length))
                    }
                }
            }
            lastIndex = matcher.end()
        }
        if (lastIndex < text.length) {
            result += MarkdownInline.Plain(text.substring(lastIndex))
        }
        if (result.isEmpty()) {
            result += MarkdownInline.Plain(text)
        }
        return result
    }

    private fun trimUrlTail(raw: String): String {
        var s = raw
        while (s.isNotEmpty()) {
            when {
                s.last() in ".,!?;:]}" -> s = s.dropLast(1)
                s.last() == ')' && s.count { it == '(' } < s.count { it == ')' } -> s = s.dropLast(1)
                else -> break
            }
        }
        return s
    }
}
