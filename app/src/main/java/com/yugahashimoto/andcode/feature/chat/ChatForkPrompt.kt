package com.yugahashimoto.andcode.feature.chat

private const val MAX_FORK_CONTEXT_CHARS = 4_000
private const val FORK_TITLE_SUFFIX = " (Fork)"
private const val CODE_FENCE = "```"

/** How far the cut may move forward to start on a whole line before it gives up and cuts mid-line. */
private const val MAX_LINE_SNAP_CHARS = 200

internal fun formatForkedTitle(title: String): String? {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.endsWith(FORK_TITLE_SUFFIX)) trimmed else "$trimmed$FORK_TITLE_SUFFIX"
}

/**
 * Builds a concise context-carryover prompt from [messages] up to and including [targetMessageId]
 * for runtimes without a server-side fork endpoint (Claude Code, Codex, Antigravity).
 *
 * Drops oldest whole messages first to stay within [MAX_FORK_CONTEXT_CHARS]; if the newest message
 * alone exceeds the budget, snaps the cut to a safe UTF-16 / line boundary and balances any
 * unmatched Markdown code fence so the user's follow-up prompt is not swallowed as code.
 */
internal fun buildForkContextPrompt(
    messages: List<ChatMessage>,
    targetMessageId: String?,
): String {
    if (messages.isEmpty()) return ""
    val cutoff =
        if (targetMessageId != null) {
            messages.indexOfFirst { it.id == targetMessageId }
        } else {
            messages.lastIndex
        }
    if (cutoff < 0) return ""

    val entries =
        messages.subList(0, cutoff + 1).mapNotNull { msg ->
            val body = msg.text.trim()
            if (body.isEmpty()) {
                null
            } else {
                val role = if (msg.isUser) "User" else "Assistant"
                "$role: $body"
            }
        }
    if (entries.isEmpty()) return ""

    val body = trimEntriesToBudget(entries, MAX_FORK_CONTEXT_CHARS)
    return "Continuing from a forked conversation.\n<forked_context>\n$body\n</forked_context>\n\nNext request:\n"
}

private fun trimEntriesToBudget(
    entries: List<String>,
    maxChars: Int,
): String {
    val full = entries.joinToString("\n\n")
    if (full.length <= maxChars) return full

    val kept = ArrayDeque<String>()
    var length = 0
    for (entry in entries.asReversed()) {
        val separator = if (kept.isEmpty()) 0 else 2
        if (length + separator + entry.length <= maxChars) {
            kept.addFirst(entry)
            length += separator + entry.length
        } else {
            break
        }
    }
    if (kept.isNotEmpty()) {
        return "...\n\n" + kept.joinToString("\n\n")
    }

    val tail = safeTakeLast(entries.last(), maxChars)
    val balanced = balanceCodeFences(tail)
    return "...\n$balanced"
}

private fun safeTakeLast(
    text: String,
    maxChars: Int,
): String {
    if (text.length <= maxChars) return text
    var start = text.length - maxChars
    if (start < text.length && Character.isLowSurrogate(text[start])) {
        start++
    }
    val newlineIndex = text.indexOf('\n', start)
    val snapped =
        if (newlineIndex in start until text.length - 1 && newlineIndex - start <= MAX_LINE_SNAP_CHARS) {
            newlineIndex + 1
        } else {
            start
        }
    return text.substring(snapped)
}

private fun balanceCodeFences(text: String): String {
    val fenceCount = Regex("(?m)^\\s*$CODE_FENCE").findAll(text).count()
    return if (fenceCount % 2 != 0) "$CODE_FENCE\n$text" else text
}
