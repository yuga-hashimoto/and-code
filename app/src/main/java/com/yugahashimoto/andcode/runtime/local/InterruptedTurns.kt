package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import kotlinx.serialization.json.JsonPrimitive

/** The error name of a reply that stopped because the app's process went away mid-turn (#992). */
internal const val INTERRUPTED_TURN_ERROR_NAME = "InterruptedTurnError"

/** What the chat classifies the interrupted reply by; see `ChatErrorKind.INTERRUPTED`. */
internal const val INTERRUPTED_TURN_MESSAGE = "The app closed while this reply was running."

/** How often a streaming reply is saved, so a process kill loses at most this much of it. */
internal const val LIVE_REPLY_CHECKPOINT_MS = 3_000L

/**
 * A reply saved while it streamed that never got its end: no completion time and no error. Only a
 * process that went away mid-turn leaves one behind, since every turn that ends in the app closes it.
 */
internal fun OpenCodeMessage.isLeftBehindReply(): Boolean =
    info.role == "assistant" && info.time.completed == null && info.error == null

/** [this] closed as interrupted at [at], keeping its text and tool cards as the record of the turn. */
internal fun OpenCodeMessage.settledAsInterrupted(at: Long): OpenCodeMessage =
    copy(
        info =
            info.copy(
                time = info.time.copy(completed = at),
                error =
                    OpenCodeMessageError(
                        name = INTERRUPTED_TURN_ERROR_NAME,
                        data = mapOf("message" to JsonPrimitive(INTERRUPTED_TURN_MESSAGE)),
                    ),
            ),
    )

/**
 * The history replay rebuilds the transcript from OpenCode's own record, which may end at the prompt
 * of a turn the app was killed in. Interrupted replies the app saved itself are kept after it then,
 * so the turn does not vanish. A replay that has its own reply after that prompt keeps only its own.
 */
internal fun keepInterruptedReplies(
    replayed: List<OpenCodeMessage>,
    cached: List<OpenCodeMessage>,
): List<OpenCodeMessage> {
    val interrupted = cached.lastOrNull()?.takeIf { it.info.error?.name == INTERRUPTED_TURN_ERROR_NAME } ?: return replayed
    if (replayed.lastOrNull()?.info?.role != "user") return replayed
    if (replayed.any { it.info.id == interrupted.info.id }) return replayed
    return replayed + interrupted
}
