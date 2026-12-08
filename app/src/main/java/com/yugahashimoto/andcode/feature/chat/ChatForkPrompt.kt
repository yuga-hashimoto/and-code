package com.yugahashimoto.andcode.feature.chat

private const val MAX_FORK_CONTEXT_CHARS = 4_000

/**
 * Builds a concise context-carryover prompt from [messages] up to and including [targetMessageId]
 * for runtimes without a server-side fork endpoint (Claude Code, Codex, Antigravity).
 */
internal fun buildForkContextPrompt(
    messages: List<ChatMessage>,
    targetMessageId: String?,
): String {
    val cutoff =
        if (targetMessageId != null) {
            messages.indexOfFirst { it.id == targetMessageId }.takeIf { it >= 0 } ?: (messages.size - 1)
        } else {
            messages.size - 1
        }
    if (cutoff < 0 || messages.isEmpty()) return ""
    val slice = messages.subList(0, cutoff + 1)
    val lines =
        slice.mapNotNull { msg ->
            val body = msg.text.trim()
            if (body.isEmpty()) {
                null
            } else {
                val role = if (msg.isUser) "User" else "Assistant"
                "$role: $body"
            }
        }
    if (lines.isEmpty()) return ""
    val joined = lines.joinToString("\n\n")
    val trimmed =
        if (joined.length > MAX_FORK_CONTEXT_CHARS) {
            "...\n" + joined.takeLast(MAX_FORK_CONTEXT_CHARS)
        } else {
            joined
        }
    return "Continuing from a forked conversation. Previous context:\n\n$trimmed\n\nNext request:\n"
}
