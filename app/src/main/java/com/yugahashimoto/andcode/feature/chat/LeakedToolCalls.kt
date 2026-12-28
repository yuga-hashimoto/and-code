package com.yugahashimoto.andcode.feature.chat

/**
 * What a reply shows when all it held was tool-call markup (#1028): the model wrote its call as
 * text, so the runtime never ran it. Matched by [classifyChatError] to show a translated card.
 */
internal const val MALFORMED_TOOL_CALL_MESSAGE = "The model wrote a tool call as text instead of making it."

/**
 * [this] without tool-call markup a model leaked into its reply text (#1028), such as DeepSeek's
 * `<|DSML| calls>` envelope or an `<invoke name="...">` block. A provider that sends a call this way
 * instead of as a structured call leaves the runtime nothing to run, and the bubble showed the tags.
 * Only a block that opens a line is taken out, from its opening tag to the line that closes it, or
 * to the end while it is still streaming. Fenced code is left alone, so a reply that shows such
 * markup on purpose keeps it.
 */
internal fun String.withoutLeakedToolCalls(): String {
    if (!contains("<")) return this
    val kept = mutableListOf<String>()
    var fence: String? = null
    var closing: Regex? = null
    var changed = false
    lineSequence().forEach { line ->
        val trimmed = line.trim()
        val close = closing
        val open = fence
        when {
            close != null -> {
                changed = true
                if (close.containsMatchIn(trimmed)) closing = null
            }
            open != null -> {
                kept += line
                if (trimmed.length >= open.length && trimmed.all { it == open[0] }) fence = null
            }
            else -> {
                val marker = FENCE_START.matchEntire(trimmed)?.groupValues?.get(1)
                val opened = leakClosing(trimmed)
                when {
                    marker != null -> {
                        fence = marker
                        kept += line
                    }
                    opened != null -> {
                        changed = true
                        if (!opened.containsMatchIn(trimmed.substringAfter('>'))) closing = opened
                    }
                    else -> kept += line
                }
            }
        }
    }
    return if (changed) kept.joinToString("\n").replace(EXTRA_BLANK_LINES, "\n\n").trim() else this
}

/** The pattern that closes the leaked block [line] opens, or null when it opens none. */
private fun leakClosing(line: String): Regex? {
    BAR_TAG.matchEntire(line)?.let { match ->
        val name = Regex.escape(match.groupValues[2])
        return Regex("""</[|｜][^>]*\b$name\b[^>]*>|<[|｜][^>]*\b${name}[▁_ ]end\b[^>]*>""")
    }
    XML_TAG.matchEntire(line)?.let { match ->
        val name = Regex.escape(match.groupValues[1])
        return Regex("""</$name\s*>""")
    }
    return null
}

private val EXTRA_BLANK_LINES = Regex("""\n{3,}""")
private val FENCE_START = Regex("""(`{3,}|~{3,}).*""")

// `<|DSML| calls>`, `<|tool_calls_begin|>`, `<｜tool▁calls▁begin｜>`: a bar-delimited token naming calls.
private val BAR_TAG = Regex("""<([|｜])[^>]*?\b(calls|invoke|tool[▁_ ]calls)(?:[▁_ ]begin)?\b[^>]*>.*""")

// `<function_calls>`, `<invoke name="...">`, `<tool_call>`, `<tool_use>` on a line of their own (or
// followed by more tags), so prose that starts by naming one is not taken for a call.
private val XML_TAG = Regex("""<(function_calls|invoke|tool_call|tool_use)(?:\s[^>]*)?>\s*(?:<.*)?""")
