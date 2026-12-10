package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.feature.chat.ChatErrorKind
import com.yugahashimoto.andcode.feature.chat.classifyChatError
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Resumes turns whose provider stream dropped mid-answer (ECONNRESET and friends).
 *
 * The runtime persists that failure on the assistant message and stops there: it retries rate
 * limits and overloads itself, but a reset connection ends the turn outright, leaving the user
 * to notice the red card and re-prompt by hand. Every session shares one server and one network
 * path, so one reset takes all of them at once; resuming from the repository - the one place
 * that sees every session's events - covers the background chats the open chat's own recovery
 * cannot.
 *
 * Bounded three ways. The failure streak is counted per session, not per failed message: a
 * resume prompt that drops the same way produces a new message every time, so counting by
 * message id would reset the cap on every attempt and loop forever against a provider that
 * keeps resetting. The streak resets when the transcript settles on anything else (a clean
 * completion, a non-transient failure, the user re-prompting) and at most [delaysMillis].size
 * resumes are sent per streak, after which the failure is handed back to the ordinary reporting.
 * One resume in flight per session, since one death arrives as both a session error and an
 * idle.
 */
internal class TransportResumeScheduler(
    private val scope: CoroutineScope,
    private val delaysMillis: List<Long>,
    private val isActive: (String) -> Boolean,
) {
    private val lock = Any()

    /** Consecutive dropped turns already resumed, per session. */
    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val inFlight = mutableSetOf<String>()

    /** True while another resume may still be sent for [sessionId]'s current failure streak. */
    fun canResume(sessionId: String): Boolean = delaysMillis.isNotEmpty() && failures(sessionId) < delaysMillis.size

    /**
     * The resume plan for [sessionId]'s transcript, or null when there is nothing to resume.
     *
     * Also the streak's reset point for clean endings: asked on every idle, this is where a
     * transcript that settled on anything other than a dropped turn ends the session's failure
     * streak, so the next drop starts its backoff from the first delay again. A failed fetch
     * returns null without resetting - the next idle whose fetch succeeds settles it then.
     */
    suspend fun resumePlan(
        target: RuntimeTarget,
        sessionId: String,
    ): TransportResumePlan? {
        val messages = fetchMessages(target, sessionId) ?: return null
        val plan = transportResumePlan(messages)
        if (plan == null) resetIfSettled(messages, sessionId)
        return plan
    }

    /**
     * Schedules [sessionId]'s resume if its turn ended on a dropped provider stream. Safe to
     * call from every signal that ends a turn; concurrent calls for one session collapse into
     * one, and the transcript is re-read immediately before anything is sent, so a user prompt
     * sent during the backoff wins over the resume.
     */
    fun schedule(
        target: RuntimeTarget,
        sessionId: String,
    ) {
        if (sessionId.isBlank() || delaysMillis.isEmpty()) return
        val claimed = synchronized(lock) { inFlight.add(sessionId) }
        if (!claimed) return
        scope.launch {
            try {
                var again = true
                while (again) {
                    again = attemptResume(target, sessionId)
                }
            } finally {
                synchronized(lock) { inFlight.remove(sessionId) }
            }
        }
    }

    /**
     * One resume attempt. Returns true only when the send itself failed and the remaining
     * attempts should be tried; every other outcome (sent, user took over, streak exhausted)
     * ends the schedule.
     */
    private suspend fun attemptResume(
        target: RuntimeTarget,
        sessionId: String,
    ): Boolean {
        val planned = plannedResume(target, sessionId) ?: return false
        delay(planned.delayMillis)
        if (isActive(sessionId)) return false
        val fresh = freshPlan(target, sessionId, planned.plan.errorMessageId) ?: return false
        incrementFailures(sessionId)
        return !sendResume(target, sessionId, fresh)
    }

    private suspend fun plannedResume(
        target: RuntimeTarget,
        sessionId: String,
    ): PlannedResume? {
        val messages = fetchMessages(target, sessionId) ?: return null
        val plan = transportResumePlan(messages)
        if (plan == null) {
            resetIfSettled(messages, sessionId)
            return null
        }
        val delayMillis = delaysMillis.getOrNull(failures(sessionId)) ?: return null
        return PlannedResume(plan, delayMillis)
    }

    private suspend fun freshPlan(
        target: RuntimeTarget,
        sessionId: String,
        errorMessageId: String,
    ): TransportResumePlan? {
        val messages = fetchMessages(target, sessionId) ?: return null
        val plan = transportResumePlan(messages)
        if (plan == null) resetIfSettled(messages, sessionId)
        return plan?.takeIf { it.errorMessageId == errorMessageId }
    }

    private suspend fun sendResume(
        target: RuntimeTarget,
        sessionId: String,
        plan: TransportResumePlan,
    ): Boolean {
        val result =
            runCatching {
                target.sendMessage(
                    sessionId,
                    PromptRequest(
                        text = TRANSPORT_RESUME_PROMPT,
                        providerId = plan.providerId,
                        modelId = plan.modelId,
                        agent = plan.agent,
                    ),
                )
            }
        val error = result.exceptionOrNull()
        if (error is CancellationException) throw error
        return error == null
    }

    /**
     * Ends the session's failure streak once its transcript settles on anything other than a
     * dropped turn or the resume prompt itself: a clean completion, a failure that is not
     * resumed, or the user re-prompting by hand all mean the next drop starts a fresh streak.
     * The resume prompt must not reset it - it is this scheduler's own doing, and counting it
     * would hand a permanently resetting provider a fresh budget every attempt.
     */
    private fun resetIfSettled(
        messages: List<OpenCodeMessage>,
        sessionId: String,
    ) {
        val last = messages.lastOrNull() ?: return
        val resumePromptEcho =
            last.info.role == "user" &&
                last.parts.any { part -> part.type == "text" && part.text == TRANSPORT_RESUME_PROMPT }
        if (!resumePromptEcho) {
            synchronized(lock) { consecutiveFailures.remove(sessionId) }
        }
    }

    private suspend fun fetchMessages(
        target: RuntimeTarget,
        sessionId: String,
    ): List<OpenCodeMessage>? {
        val result = runCatching { target.listMessages(sessionId) }
        val error = result.exceptionOrNull()
        if (error is CancellationException) throw error
        return result.getOrNull()
    }

    private fun failures(sessionId: String): Int = synchronized(lock) { consecutiveFailures[sessionId] ?: 0 }

    private fun incrementFailures(sessionId: String) {
        synchronized(lock) { consecutiveFailures[sessionId] = (consecutiveFailures[sessionId] ?: 0) + 1 }
    }

    private data class PlannedResume(
        val plan: TransportResumePlan,
        val delayMillis: Long,
    )
}

/**
 * What an automatic resume needs from the turn that failed: which message, on what model, and
 * the failure's own words for reporting an exhausted streak.
 */
internal data class TransportResumePlan(
    val errorMessageId: String,
    val providerId: String?,
    val modelId: String?,
    val agent: String?,
    val errorMessage: String?,
    val errorName: String?,
)

/**
 * The resume plan for a transcript whose newest message is an assistant turn that ended on a
 * dropped provider connection, or null when there is nothing to resume.
 *
 * Only a transient connection failure qualifies: deliberately stopped turns are excluded by
 * their abort error, and auth, rate-limit and server failures keep their existing reporting -
 * the runtime retries the ones it can itself, and replaying the rest would just fail again at
 * the same wall. A user message on top of the failure means the user already re-prompted, so
 * there is nothing left to resume.
 */
internal fun transportResumePlan(messages: List<OpenCodeMessage>): TransportResumePlan? {
    val last = messages.lastOrNull() ?: return null
    val error = last.info.error
    val text = error?.message ?: error?.name
    val model = last.info.effectiveModel
    return when {
        last.info.role == "user" -> null
        error == null || error.isAbort -> null
        text == null || classifyChatError(text) != ChatErrorKind.TRANSIENT_CONNECTION -> null
        else ->
            TransportResumePlan(
                errorMessageId = last.info.id,
                providerId = model?.providerId?.takeIf(String::isNotBlank),
                modelId = model?.modelId?.takeIf(String::isNotBlank),
                agent = last.info.agent,
                errorMessage = error.message,
                errorName = error.name,
            )
    }
}

/**
 * Asked of the model when its previous turn died with the connection: pick the task back up
 * after the last completed step rather than starting over (tool calls that already ran must
 * not run twice).
 */
internal const val TRANSPORT_RESUME_PROMPT =
    "The previous turn was interrupted when the provider connection dropped mid-response. " +
        "Continue the task from the last completed step; do not repeat work that already finished."

/** Backoff per resume attempt for one dropped turn: quick first, then increasingly patient. */
internal val DEFAULT_TRANSPORT_RESUME_DELAYS_MILLIS = listOf(3_000L, 10_000L, 30_000L)
