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
    val filter = LeakFilter()
    lineSequence().forEach(filter::add)
    return if (filter.changed) filter.kept.joinToString("\n").trim() else this
}

/** Line-by-line state for [withoutLeakedToolCalls]: inside a fence, inside a leaked block, or neither. */
private class LeakFilter {
    val kept = mutableListOf<String>()
    var changed = false
        private set
    private var fence: String? = null
    private var closing: Regex? = null

    // A blank line right after a removed block, when one already stands before it: dropped so the
    // gap the block leaves is one paragraph break. Only there, so code and prose keep their own gaps.
    private var dropBlank = false

    fun add(line: String) {
        val trimmed = line.trim()
        val close = closing
        val open = fence
        // Text after a closing tag on the same line is handled in a loop, not by recursion, so a
        // line of many leaked blocks cannot run out of stack.
        var rest =
            when {
                close != null -> skip(trimmed, close)
                open != null -> {
                    keepInFence(line, trimmed, open)
                    null
                }
                else -> addOutside(line, trimmed)
            }
        while (rest != null) rest = addOutside(rest, rest)
    }

    /** Skips a line inside a leaked block; returns the text after its closing tag, if any. */
    private fun skip(
        trimmed: String,
        close: Regex,
    ): String? {
        changed = true
        val match = close.find(trimmed) ?: return null
        closing = null
        return trimmed.substring(match.range.last + 1).trimStart().ifEmpty { null }
    }

    private fun keepInFence(
        line: String,
        trimmed: String,
        open: String,
    ) {
        kept += line
        if (trimmed.length >= open.length && trimmed.all { it == open[0] }) fence = null
    }

    /** Adds a line outside any block; returns the text after a one-line block's closing tag, if any. */
    private fun addOutside(
        line: String,
        trimmed: String,
    ): String? {
        val marker = FENCE_START.matchEntire(trimmed)?.groupValues?.get(1)
        val opened = if (marker == null) leakClosing(trimmed) else null
        val skipBlank = dropBlank && trimmed.isEmpty()
        dropBlank = false
        when {
            marker != null -> {
                fence = marker
                kept += line
            }
            opened != null -> {
                changed = true
                dropBlank = kept.lastOrNull()?.isBlank() != false
                val rest = trimmed.substringAfter('>')
                val match = opened.find(rest)
                if (match == null) {
                    closing = opened
                } else {
                    return rest.substring(match.range.last + 1).trimStart().ifEmpty { null }
                }
            }
            skipBlank -> Unit
            else -> kept += line
        }
        return null
    }
}

/** The pattern that closes the leaked block [line] opens, or null when it opens none. */
private fun leakClosing(line: String): Regex? {
    BAR_TAG.matchEntire(line)?.let { match ->
        val rawName = match.groupValues[2]
        val closeName =
            if (rawName.startsWith("function") && rawName.endsWith("calls")) {
                """(?:function[▁_ ])?calls"""
            } else {
                Regex.escape(rawName)
            }
        return Regex("""</\s*[|｜][^>]*\b$closeName\b[^>]*>|<\s*[|｜][^>]*\b$closeName[▁_ ]end\b[^>]*>""")
    }
    XML_TAG.matchEntire(line)?.let { match ->
        val name = Regex.escape(match.groupValues[1])
        return Regex("""</$name\s*>""")
    }
    return null
}

private val FENCE_START = Regex("""(`{3,}|~{3,}).*""")

// `<|DSML| calls>`, `< | DSML | function_calls>`, `<|tool_calls_begin|>`, `<｜tool▁calls▁begin｜>`:
// a bar-delimited token naming calls, on a line of its own or followed by more tags, so a sentence
// that starts by naming one is kept.
private val BAR_TAG =
    Regex("""<\s*([|｜])[^>]*?\b((?:function[▁_ ])?calls|invoke|tool[▁_ ]calls)(?:[▁_ ]begin)?\b[^>]*>\s*(?:<.*)?""")

// `<function_calls>`, `<invoke name="...">`, `<tool_call>`, `<tool_use>` on a line of their own (or
// followed by more tags), so prose that starts by naming one is not taken for a call.
private val XML_TAG = Regex("""<(function_calls|invoke|tool_call|tool_use)(?:\s[^>]*)?>\s*(?:<.*)?""")
