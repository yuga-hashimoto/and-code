package com.yugahashimoto.andcode.feature.chat

/** What the running turn is doing right now, judged from the newest part it produced. */
internal sealed interface RunActivity {
    data object Waiting : RunActivity

    data object Thinking : RunActivity

    data object Writing : RunActivity

    data class UsingTool(val name: String) : RunActivity
}

private const val CHARS_PER_TOKEN = 4

private fun List<ChatMessage>.currentReplies(): List<ChatMessage> {
    val prompt = turnPromptIndex(this)
    return if (prompt < 0) emptyList() else drop(prompt + 1).filter { !it.isUser }
}

/**
 * Antigravity keeps one text part for the whole turn, so text written after a tool call sits before
 * it. [latestPartId] says which part really changed last.
 */
internal fun runActivity(
    messages: List<ChatMessage>,
    latestPartId: String? = null,
): RunActivity {
    val parts = messages.currentReplies().flatMap { it.parts }
    return when (parts.lastOrNull { it.id == latestPartId } ?: parts.lastOrNull()) {
        is ChatPart.Reasoning -> RunActivity.Thinking
        is ChatPart.Text -> RunActivity.Writing
        else ->
            // Tools can run side by side, so the newest one may have finished before an older one.
            parts.filterIsInstance<ChatPart.Tool>()
                .lastOrNull { it.status == ToolStatus.RUNNING || it.status == ToolStatus.PENDING }
                ?.let { RunActivity.UsingTool(shortToolName(it.name)) }
                ?: RunActivity.Waiting
    }
}

/**
 * Some runtimes name a call by its whole command, so the label keeps the first line and cuts it short: the card above
 * already shows the command, and a long name would push the elapsed time onto the command's last line.
 */
internal fun shortToolName(name: String): String {
    // Only a one-word name is an MCP-qualified tool; a command such as `cat __init__.py` keeps its text.
    val tool = if (name.none(Char::isWhitespace)) name.substringAfterLast("__") else name
    val line = tool.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return if (line.length > MAX_TOOL_NAME_CHARS) line.take(MAX_TOOL_NAME_CHARS).trimEnd() + "…" else line
}

private const val MAX_TOOL_NAME_CHARS = 32

/** A rough count of the reply and thinking text received this turn; tool input is not included. */
internal fun estimatedOutputTokens(messages: List<ChatMessage>): Int =
    messages.currentReplies().sumOf { message ->
        message.parts.sumOf { part ->
            when (part) {
                is ChatPart.Text -> part.text.length
                is ChatPart.Reasoning -> part.text.length
                else -> 0
            }
        }
    } / CHARS_PER_TOKEN
