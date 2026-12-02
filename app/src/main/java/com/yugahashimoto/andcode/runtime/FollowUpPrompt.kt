package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long [followUpPrompt] waits for the transcript.
 *
 * Running out of time now fails the reply instead of sending it on the runtime's defaults, so this
 * is long enough for a slow runtime to answer, not just a ceiling on a read that may be skipped.
 */
const val FOLLOW_UP_LOOKUP_TIMEOUT_MS = 20_000L

/**
 * A prompt that continues [sessionId] from outside the chat screen - a reply from the inbox - with
 * the agent and model the chat's last prompt used.
 *
 * The lookup fails closed. A transcript that cannot be read, or that does not arrive within
 * [FOLLOW_UP_LOOKUP_TIMEOUT_MS], throws and no prompt is returned, so nothing can be sent. Without
 * the agent and model OpenCode 1.x falls back to its default agent, and answering a chat that runs
 * the read-only `plan` agent would then run this turn with an agent that can write files. Global
 * settings are no stand-in: they may belong to another runtime and get the prompt rejected outright.
 *
 * The OpenCode clients cancel a read when its caller is cancelled (see `Call.await`), so running out
 * of time while waiting for the server's response ends the HTTP call too, rather than leaving it to
 * the client's own, much longer, read timeout.
 *
 * A transcript that was read but names no agent or model is not a failure: with no user message, or
 * a user message that carries neither (OpenCode 2.x keeps both as session state), the prompt goes
 * out with those fields null and the runtime uses the chat's own state.
 *
 * Genuine cancellation of the caller propagates as cancellation. The timeout deliberately uses
 * [withTimeoutOrNull] rather than `withTimeout`: the latter throws `TimeoutCancellationException`,
 * which is a `CancellationException`, and callers take that to mean the reply was cancelled rather
 * than that the transcript could not be read.
 */
suspend fun followUpPrompt(
    backend: OpenCodeBackend,
    sessionId: String,
    text: String,
): PromptRequest {
    val messages =
        withTimeoutOrNull(FOLLOW_UP_LOOKUP_TIMEOUT_MS) { backend.listMessages(sessionId) }
            ?: error("Could not read the chat's transcript within $FOLLOW_UP_LOOKUP_TIMEOUT_MS ms")
    val last = messages.lastOrNull { it.info.role == "user" }?.info
    return PromptRequest(
        text = text,
        providerId = last?.model?.providerId?.takeIf { it.isNotEmpty() },
        modelId = last?.model?.modelId,
        agent = last?.agent,
    )
}
