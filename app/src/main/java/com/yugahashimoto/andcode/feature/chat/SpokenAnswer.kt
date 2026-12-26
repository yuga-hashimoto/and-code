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

/** A stretch of reply text that a later step closed, keyed by the id of its first text part. */
internal data class ProgressStretch(
    val key: String,
    val text: String,
)

/**
 * The stretches of the current turn's reply text that the agent has finished: each one is followed
 * by a tool call or other card, or by a later reply message (#873). The stretch still being written
 * is left out, so a piece is read only once it is complete.
 */
internal fun finishedStretches(messages: List<ChatMessage>): List<ProgressStretch> {
    val replies = messages.drop(messages.indexOfLast { it.isUser } + 1).filter { !it.isUser }
    val stretches = StretchCollector()
    replies.forEachIndexed { index, message ->
        message.parts.forEach(stretches::add)
        if (index < replies.lastIndex) stretches.close()
    }
    return stretches.finished
}

/** Gathers reply text into stretches for [finishedStretches]; a step closes the one in progress. */
internal class StretchCollector {
    val finished = mutableListOf<ProgressStretch>()
    private var key: String? = null
    private val text = StringBuilder()

    fun add(part: ChatPart) {
        when (part) {
            is ChatPart.Text -> {
                if (key == null) key = part.id
                text.append(part.text)
            }
            is ChatPart.Reasoning -> Unit
            else -> close()
        }
    }

    fun close() {
        key?.takeIf { text.isNotBlank() }?.let { finished += ProgressStretch(it, text.toString().trim()) }
        key = null
        text.clear()
    }
}

/**
 * The part of a turn's error worth reading out: its first line without URLs and request ids, cut at
 * a sentence end where one comes early enough, and never longer than [FAILURE_CHARS] (#873). Raw
 * errors carry those details after the reason, and nobody wants them read out.
 */
internal fun spokenFailure(message: String): String {
    val firstLine = message.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
    val line = FAILURE_DETAILS.replace(firstLine, "").replace(Regex("""\s{2,}"""), " ").trim().trimEnd(',', ';', ' ')
    if (line.length <= FAILURE_CHARS) return line
    val cut = line.take(FAILURE_CHARS)
    val sentenceEnd = cut.lastIndexOfAny(listOf(". ", "! ", "? "))
    return if (sentenceEnd > FAILURE_CHARS / 2) cut.take(sentenceEnd + 1) else cut.trimEnd() + "…"
}

/** `, url: …`, bare links and `request id: …` with what follows them up to the next comma. */
private val FAILURE_DETAILS =
    Regex("""[,;]?\s*(?:url:\s*\S+|https?://\S+|request[ _-]?id[:=]?\s*[^,;\s]+)""", RegexOption.IGNORE_CASE)

private const val FAILURE_CHARS = 160
