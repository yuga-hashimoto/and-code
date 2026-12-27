package com.yugahashimoto.andcode.feature.chat

/** How much text a section holds before the next blank line ends it: half a phone screen of English, a whole one of Japanese. */
internal const val MIN_SECTION_CHARS = 1_000

private const val FENCE = "```"
private const val MATH = "$$"

/**
 * Cuts a long reply into the sections that the chat shows as rows of their own. Only the rows on
 * screen are built, and while a reply streams in, only its last section changes.
 *
 * The cuts are at blank lines outside code fences and `$$` blocks, where [MarkdownLite] starts
 * afresh, so the sections look like the whole text. Text added at the end moves no earlier cut.
 */
internal fun replySections(text: String): List<String> {
    if (text.length <= MIN_SECTION_CHARS) return listOf(text)
    val sections = mutableListOf<String>()
    var start = 0
    var lineStart = 0
    var inFence = false
    var inMath = false
    while (lineStart < text.length) {
        val lineEnd = text.indexOf('\n', lineStart).takeIf { it >= 0 } ?: text.length
        val line = text.substring(lineStart, lineEnd).trim()
        when {
            line.startsWith(FENCE) -> inFence = !inFence
            inFence -> Unit
            line == MATH -> inMath = !inMath
            line.isEmpty() && !inMath && lineStart - start >= MIN_SECTION_CHARS -> {
                // Blank lines at the end are no section of their own.
                if ((lineEnd until text.length).all { text[it].isWhitespace() }) break
                sections += text.substring(start, lineStart)
                start = lineEnd + 1
            }
        }
        lineStart = lineEnd + 1
    }
    return sections + text.substring(start)
}

/**
 * Cuts the replies of a timeline with [replySections]. It keeps the cuts of the texts it saw last,
 * because the timeline is built again with every piece of a streaming reply.
 */
internal class ReplySections {
    private var known = emptyMap<String, List<String>>()

    fun cut(entries: List<TimelineEntry>): List<TimelineEntry> {
        val seen = HashMap<String, List<String>>()
        val rows =
            entries.flatMap { entry ->
                // A question for the user is shown as one card instead of its text.
                if (entry !is TimelineEntry.Body || entry.part.asyncQuestions.isNotEmpty()) return@flatMap listOf(entry)
                val text = entry.part.text
                val sections = seen.getOrPut(text) { known[text] ?: replySections(text) }
                sections.mapIndexed { index, section ->
                    val id = if (index == 0) entry.id else "${entry.id}/$index"
                    entry.copy(id = id, section = section, continued = index > 0)
                }
            }
        known = seen
        return rows
    }
}
