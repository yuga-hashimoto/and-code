package com.yugahashimoto.andcode.feature.chat

/**
 * The part of a finished reply that is read aloud: the text after the reply's last tool call or
 * other card, so the commentary written while the agent worked is not read out before the result
 * (#873). Reasoning is not shown as reply text and does not split it. When nothing but cards follow
 * the last text, the last stretch of text before them is used.
 */
internal fun spokenAnswer(message: ChatMessage): String {
    val stretches = mutableListOf(StringBuilder())
    message.parts.forEach { part ->
        when (part) {
            is ChatPart.Text -> stretches.last().append(part.text)
            is ChatPart.Reasoning -> Unit
            else -> if (stretches.last().isNotEmpty()) stretches += StringBuilder()
        }
    }
    return stretches.lastOrNull { it.isNotBlank() }?.toString()?.trim() ?: message.text.trim()
}
