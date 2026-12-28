package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import kotlinx.serialization.json.JsonPrimitive

/** The error name of a reply that stopped because the app's process went away mid-turn (#992). */
internal const val INTERRUPTED_TURN_ERROR_NAME = "InterruptedTurnError"

/** What the chat classifies the interrupted reply by; see `ChatErrorKind.INTERRUPTED`. */
internal const val INTERRUPTED_TURN_MESSAGE = "The app closed while this reply was running."

/**
 * What a reply cut off by the local runtime's process ending is classified by (#1016); see
 * `ChatErrorKind.RUNTIME_STOPPED`. The reply is kept and the user can go on, as after an app close.
 */
internal const val RUNTIME_STOPPED_TURN_MESSAGE = "The local runtime stopped while this reply was running."

/** What a tool still running when that process ended is settled with; the chat shows it translated (#1016). */
internal const val RUNTIME_STOPPED_TOOL_MESSAGE = "Local OpenCode ACP process exited"

/** How often a streaming reply is saved, so a process kill loses at most this much of it. */
internal const val LIVE_REPLY_CHECKPOINT_MS = 3_000L

/**
 * A reply saved while it streamed that never got its end: no completion time and no error. Only a
 * process that went away mid-turn leaves one behind, since every turn that ends in the app closes it.
 */
internal fun OpenCodeMessage.isLeftBehindReply(): Boolean = info.role == "assistant" && info.time.completed == null && info.error == null

/** [this] closed as interrupted at [at], keeping its text and tool cards as the record of the turn. */
internal fun OpenCodeMessage.settledAsInterrupted(
    at: Long,
    message: String = INTERRUPTED_TURN_MESSAGE,
): OpenCodeMessage =
    copy(
        info =
            info.copy(
                time = info.time.copy(completed = at),
                error =
                    OpenCodeMessageError(
                        name = INTERRUPTED_TURN_ERROR_NAME,
                        data = mapOf("message" to JsonPrimitive(message)),
                    ),
            ),
    )

/**
 * The history replay rebuilds the transcript from OpenCode's own record, which may have no reply
 * for a turn the app was killed in. Each interrupted reply the app saved itself is put back after
 * the prompt it answered then, wherever that turn is in the chat, so it does not vanish on a later
 * replay either. A replay that has its own reply after that prompt keeps its own, marked as the saved one was.
 */
internal fun keepInterruptedReplies(
    replayed: List<OpenCodeMessage>,
    cached: List<OpenCodeMessage>,
): List<OpenCodeMessage> {
    val replayedPrompts = replayed.indices.filter { replayed[it].info.role == ROLE_USER }
    val replayedIds = replayed.mapTo(HashSet()) { it.info.id }
    val inserts = mutableMapOf<Int, OpenCodeMessage>()
    val marks = mutableMapOf<Int, OpenCodeMessage>()
    var prompt: OpenCodeMessage? = null
    var promptOrdinal = -1
    cached.forEach { message ->
        if (message.info.role == ROLE_USER) {
            prompt = message
            promptOrdinal++
        }
        val promptAt = replayedPrompts.getOrNull(promptOrdinal)
        val sameTurn =
            message.info.error?.name == INTERRUPTED_TURN_ERROR_NAME &&
                message.info.id !in replayedIds &&
                promptAt != null &&
                samePrompt(prompt, replayed[promptAt])
        if (!sameTurn || promptAt == null) return@forEach
        val replyAt = lastReplyOfTurn(replayed, promptAt)
        if (replyAt == null) inserts[promptAt] = message else marks[replyAt] = message
    }
    if (inserts.isEmpty() && marks.isEmpty()) return replayed
    return buildList {
        replayed.forEachIndexed { index, message ->
            add(marks[index]?.let { saved -> message.markedInterruptedLike(saved) } ?: message)
            inserts[index]?.let(::add)
        }
    }
}

/** The last reply the replay holds for the turn its prompt at [promptAt] started, or null when it holds none. */
private fun lastReplyOfTurn(
    replayed: List<OpenCodeMessage>,
    promptAt: Int,
): Int? {
    var reply: Int? = null
    for (index in promptAt + 1 until replayed.size) {
        if (replayed[index].info.role == ROLE_USER) break
        if (replayed[index].info.role == ROLE_ASSISTANT) reply = index
    }
    return reply
}

/**
 * A replay's own record of a reply the app saw cut off knows nothing of how it ended, so it takes the
 * saved mark (#1016): the chat keeps saying why it stopped, and keeps offering Continue.
 */
private fun OpenCodeMessage.markedInterruptedLike(saved: OpenCodeMessage): OpenCodeMessage =
    if (info.error != null) {
        this
    } else {
        val completed = info.time.completed ?: saved.info.time.completed
        copy(info = info.copy(error = saved.info.error, time = info.time.copy(completed = completed)))
    }

/** Whether a saved prompt and a replayed one are the same turn; a prompt with no text is matched by position alone. */
private fun samePrompt(
    saved: OpenCodeMessage?,
    replayed: OpenCodeMessage,
): Boolean {
    val savedText = saved?.text?.trim().orEmpty()
    val replayedText = replayed.text.trim()
    return savedText.isEmpty() || replayedText.isEmpty() || savedText == replayedText
}

private const val ROLE_USER = "user"
private const val ROLE_ASSISTANT = "assistant"
