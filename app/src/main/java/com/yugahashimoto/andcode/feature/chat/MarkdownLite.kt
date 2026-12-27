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

    data class DisplayMath(val formula: AnnotatedString) : MarkdownBlock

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
    private val TABLE_SEP_REGEX = Regex("^\\|?[\\s:|-]*-[\\s:|-]*\\|?$")

    fun parse(source: String): List<MarkdownBlock> {
        val lines = source.split("\n")
        val blocks = mutableListOf<MarkdownBlock>()
        val paragraphBuffer = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraphBuffer.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(parseInline(paragraphBuffer.joinToString("\n")))
                paragraphBuffer.clear()
            }
        }

        var inDollarFallback = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            val delimiter = trimmed.trimEnd()
            val closingDollar = inDollarFallback && delimiter == "$$"
            val math = if (closingDollar) null else displayMath(lines, i, delimiter)
            // A rendered block consumes both markers. On fallback Markdown still
            // handles every line, but the matching $$ must not open another block.
            if (delimiter == "$$" && math == null) inDollarFallback = !inDollarFallback
            when {
                math != null -> {
                    flushParagraph()
                    blocks += MarkdownBlock.DisplayMath(math)
                    i += 2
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
                trimmed.contains("|") && i + 1 < lines.size &&
                    TABLE_SEP_REGEX.matches(lines[i + 1].trim()) -> {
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
                else -> paragraphBuffer += line
            }
            i++
        }
        flushParagraph()
        return blocks
    }

    // Only accept a single formula line between standalone delimiters. Inline
    // delimiters can be escaped regex brackets or shell syntax in coding chats.
    private fun displayMath(
        lines: List<String>,
        start: Int,
        first: String,
    ): AnnotatedString? {
        val close =
            when (first) {
                "\\[" -> "\\]"
                "$$" -> "$$"
                else -> return null
            }
        if (lines.getOrNull(start + 2)?.trim() != close) return null
        val body = lines[start + 1].trim()
        if (body.startsWith("- ") || body.startsWith(">") || ORDERED_REGEX.containsMatchIn(body)) return null
        return renderDisplayMath(body)
    }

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
