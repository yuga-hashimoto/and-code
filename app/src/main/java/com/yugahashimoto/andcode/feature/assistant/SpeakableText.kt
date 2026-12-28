package com.yugahashimoto.andcode.feature.assistant

/**
 * [markdown] as it reads on screen, for the speech engine (#1027). Read-aloud used to hand the raw
 * Markdown over, so the listener heard the asterisks, pipes and fence markers, and code read out as
 * prose. Fenced code is left out entirely, markers are dropped, a link is read as its label, rules
 * and table borders are skipped, and a heading, list item or table row ends as a sentence so it is
 * not run into the next. Inline code keeps its content. Text that is nothing but code comes back
 * empty, which the reader takes as nothing to read.
 */
internal fun speakableText(markdown: String): String {
    val lines = mutableListOf<String>()
    var fence: String? = null
    markdown.lineSequence().forEach { raw ->
        val line = raw.trim()
        val open = fence
        if (open != null) {
            if (closesFence(line, open)) fence = null
            return@forEach
        }
        val marker = FENCE_OPEN.matchEntire(line)?.groupValues?.get(1)
        if (marker != null) {
            fence = marker
            return@forEach
        }
        speakableLine(line)?.let(lines::add)
    }
    return lines.joinToString("\n").replace(EXTRA_BLANK_LINES, "\n\n").trim()
}

private fun closesFence(
    line: String,
    open: String,
): Boolean = line.length >= open.length && line.all { it == open[0] }

/** One line outside code: its block markers turned into speech, then its inline markup; null for a rule or border. */
private fun speakableLine(line: String): String? {
    if (line.isEmpty()) return ""
    if (RULE.matches(line) || TABLE_BORDER.matches(line)) return null
    var text = line
    var ended = false
    HEADING.find(text)?.let {
        text = text.substring(it.range.last + 1)
        ended = true
    }
    text = text.replace(QUOTE, "")
    LIST_ITEM.find(text)?.let {
        text = text.substring(it.range.last + 1)
        ended = true
    }
    if (text.startsWith('|') || text.endsWith('|')) {
        text = text.trim('|').split('|').map(String::trim).filter(String::isNotEmpty).joinToString(", ")
        ended = true
    }
    text = speakableInline(text).trim()
    return if (ended && text.isNotEmpty() && text.last() !in SENTENCE_ENDS) "$text." else text
}

/** Inline markup dropped. Inline code is read as its content and is never taken for emphasis. */
private fun speakableInline(text: String): String {
    val out = StringBuilder()
    var last = 0
    INLINE_CODE.findAll(text).forEach { span ->
        out.append(speakableProse(text.substring(last, span.range.first)))
        out.append(span.groupValues[2].trim())
        last = span.range.last + 1
    }
    out.append(speakableProse(text.substring(last)))
    return out.toString()
}

private fun speakableProse(text: String): String =
    text
        .replace(IMAGE_OR_LINK, "$1")
        .replace(REFERENCE_LINK, "$1")
        .replace(AUTOLINK, "")
        .replace(BARE_URL, "")
        .replace(HTML_TAG, " ")
        .replace(STRONG_STARS, "$1")
        .replace(STRONG_UNDERSCORES, "$1")
        .replace(STRIKE, "$1")
        .replace(EMPHASIS_STAR, "$1")
        .replace(EMPHASIS_UNDERSCORE, "$1")
        .replace(SPACES, " ")

private const val SENTENCE_ENDS = ".!?:;…。！？؟"
private val FENCE_OPEN = Regex("""(`{3,}|~{3,}).*""")
private val RULE = Regex("""(?:[-*_]\s*){3,}""")
private val TABLE_BORDER = Regex("""\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)*\|?""")
private val HEADING = Regex("""^#{1,6}\s+""")
private val QUOTE = Regex("""^(?:>\s?)+""")
private val LIST_ITEM = Regex("""^(?:[-*+]|\d{1,9}[.)])\s+(?:\[[ xX]]\s+)?""")
private val INLINE_CODE = Regex("""(`+)(.+?)\1""")
private val IMAGE_OR_LINK = Regex("""!?\[([^\]]*)]\([^)]*\)""")
private val REFERENCE_LINK = Regex("""\[([^\]]+)]\[[^\]]*]""")
private val AUTOLINK = Regex("""<https?://[^>\s]+>""")
private val BARE_URL = Regex("""https?://\S+""")
private val HTML_TAG = Regex("""</?[A-Za-z][^>]*>|<\|[^>]*>""")
private val STRONG_STARS = Regex("""\*\*(.+?)\*\*""")
private val STRONG_UNDERSCORES = Regex("""(?<![\w])__(.+?)__(?![\w])""")
private val STRIKE = Regex("""~~(.+?)~~""")
private val EMPHASIS_STAR = Regex("""(?<![\w*])\*(?!\s)(.+?)(?<!\s)\*(?![\w*])""")
private val EMPHASIS_UNDERSCORE = Regex("""(?<![\w_])_(?!\s)(.+?)(?<!\s)_(?![\w_])""")
private val SPACES = Regex("""[ \t]{2,}""")
private val EXTRA_BLANK_LINES = Regex("""\n{3,}""")
