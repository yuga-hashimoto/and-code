package com.yugahashimoto.andcode.feature.assistant

/**
 * The longest piece handed to a speech engine at once. Each piece is one utterance with its own
 * playback limit, so a long answer is read to the end as a queue of these (#1008). Around half a
 * minute of speech at a normal rate, and far under any engine's input limit.
 */
internal const val SPEECH_PIECE_MAX_CHARS = 600

private val PARAGRAPH_BREAK = Regex("""\n\s*\n""")

// After sentence-ending punctuation: Latin needs the space that follows it, CJK full stops do not.
private val SENTENCE_BREAK = Regex("""(?<=[.!?;…؟])\s+|(?<=[。！？])""")

/**
 * [text] cut into pieces of at most [maxChars] characters, at paragraph and then sentence ends,
 * and only inside a sentence (at a space, else anywhere) when one sentence is longer than that.
 * Short paragraphs and sentences are joined back up to the limit, so the reading has few pauses.
 */
internal fun speechPieces(
    text: String,
    maxChars: Int = SPEECH_PIECE_MAX_CHARS,
): List<String> {
    val pieces = mutableListOf<String>()
    val current = StringBuilder()

    fun flush() {
        if (current.isNotBlank()) pieces += current.toString().trim()
        current.clear()
    }

    fun add(
        unit: String,
        joiner: String,
    ) {
        if (current.isNotEmpty() && current.length + joiner.length + unit.length > maxChars) flush()
        if (current.isNotEmpty()) current.append(joiner)
        current.append(unit)
    }

    text.trim().split(PARAGRAPH_BREAK).forEach { paragraph ->
        var joiner = "\n\n"
        paragraph.trim().split(SENTENCE_BREAK).filter(String::isNotBlank).forEach { sentence ->
            splitLong(sentence.trim(), maxChars).forEach { part ->
                add(part, joiner)
                joiner = " "
            }
        }
    }
    flush()
    return pieces
}

/** [sentence] in parts of at most [maxChars], cut at the last space before the limit where there is one. */
private fun splitLong(
    sentence: String,
    maxChars: Int,
): List<String> {
    if (sentence.length <= maxChars) return listOf(sentence)
    val parts = mutableListOf<String>()
    var rest = sentence
    while (rest.length > maxChars) {
        val space = rest.lastIndexOf(' ', maxChars).takeIf { it > 0 } ?: hardCut(rest, maxChars)
        parts += rest.substring(0, space).trim()
        rest = rest.substring(space).trim()
    }
    if (rest.isNotEmpty()) parts += rest
    return parts
}

/** [maxChars], moved back one where it would split a surrogate pair such as an emoji. */
private fun hardCut(
    text: String,
    maxChars: Int,
): Int = if (maxChars > 1 && Character.isSurrogatePair(text[maxChars - 1], text[maxChars])) maxChars - 1 else maxChars
