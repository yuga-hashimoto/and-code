package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.feature.chat.isSafeToAutoResume
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Resumes turns that ended on a transient provider failure: a dropped stream (ECONNRESET and
 * friends), or the provider being briefly overloaded, unavailable or behind a failed gateway.
 *
 * The runtime persists that failure on the assistant message and stops there: it may retry a
 * rate limit itself, but a reset connection or a provider that stayed overloaded ends the turn
 * outright, leaving the user to notice the red card and re-prompt by hand. Every session shares
 * one server and one network path, so one reset takes all of them at once; resuming from the
 * repository - the one place that sees every session's events - covers the background chats the
 * open chat's own recovery cannot.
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
    private val onGaveUp: (RuntimeTarget, String, ResumeFailure) -> Unit = { _, _, _ -> },
) {
    private val lock = Any()

    /** Consecutive dropped turns already resumed, per session. */
    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val inFlight = mutableSetOf<String>()

    /** The failed message each session's streak last looked at, so a retry is not a new failure. */
    private val lastFailedMessageIds = mutableMapOf<String, String>()

    /** True while another resume may still be sent for [sessionId]'s current failure streak. */
    fun canResume(sessionId: String): Boolean = delaysMillis.isNotEmpty() && failures(sessionId) < delaysMillis.size

    /**
     * The resume plan for [sessionId]'s transcript, or null when there is nothing to resume.
     *
     * Also the streak's reset point for clean endings: asked on every idle, this is where a
     * transcript that settled on anything other than a transient failure ends the session's failure
     * streak, so the next drop starts its backoff from the first delay again. A failed fetch
     * returns null without resetting - the next idle whose fetch succeeds settles it then.
     */
    suspend fun resumePlan(
        target: RuntimeTarget,
        sessionId: String,
    ): TransportResumePlan? {
        val messages = fetchMessages(target, sessionId) ?: return null
        val plan = transportResumePlan(messages)
        if (plan == null) resetIfSettled(messages, sessionId) else resetIfManualTurn(messages, sessionId, plan)
        return plan
    }

    /**
     * Schedules [sessionId]'s resume if its turn ended on a transient provider failure. Safe to
     * call from every signal that ends a turn; concurrent calls for one session collapse into
     * one, and the transcript is re-read immediately before anything is sent, so a user prompt
     * sent during the backoff wins over the resume.
     *
     * [failure] is what the caller knows about the failure, used to report it through
     * [onGaveUp] when the resume cannot go ahead: a transcript that cannot be read, or resumes
     * whose sends kept failing until the streak ran out. The caller skipped its own failure
     * report on the promise of this resume, so without that report the turn would stay dead
     * with no notification at all.
     */
    fun schedule(
        target: RuntimeTarget,
        sessionId: String,
        failure: ResumeFailure = ResumeFailure(),
    ) {
        if (sessionId.isBlank() || delaysMillis.isEmpty()) return
        val claimed = synchronized(lock) { inFlight.add(sessionId) }
        if (!claimed) return
        scope.launch {
            try {
                var outcome = attemptResume(target, sessionId)
                var lastPlan: TransportResumePlan? = null
                while (outcome is Attempt.Retry) {
                    lastPlan = outcome.plan
                    outcome = attemptResume(target, sessionId)
                }
                if (outcome is Attempt.GaveUp) {
                    val plan = outcome.plan ?: lastPlan
                    onGaveUp(
                        target,
                        sessionId,
                        failure.copy(
                            message = plan?.errorMessage ?: failure.message,
                            name = plan?.errorName ?: failure.name,
                        ),
                    )
                }
            } finally {
                synchronized(lock) { inFlight.remove(sessionId) }
            }
        }
    }

    /**
     * One resume attempt. [Attempt.Retry] only when the send itself failed and the remaining
     * attempts should be tried; [Attempt.GaveUp] when the turn is still dead and nothing more
     * will be tried; [Attempt.Done] for every other outcome (sent, user took over, settled).
     */
    private suspend fun attemptResume(
        target: RuntimeTarget,
        sessionId: String,
    ): Attempt {
        val planned = plannedResume(target, sessionId)
        val ready = planned as? Planned.Ready ?: return (planned as Planned.Stop).outcome
        delay(ready.delayMillis)
        return if (isActive(sessionId)) Attempt.Done else sendIfStillFailed(target, sessionId, ready.plan)
    }

    private suspend fun plannedResume(
        target: RuntimeTarget,
        sessionId: String,
    ): Planned {
        val messages = fetchMessages(target, sessionId) ?: return Planned.Stop(Attempt.GaveUp(null))
        val plan = transportResumePlan(messages)
        if (plan == null) resetIfSettled(messages, sessionId) else resetIfManualTurn(messages, sessionId, plan)
        val delayMillis = plan?.let { delaysMillis.getOrNull(failures(sessionId)) }
        return when {
            plan == null -> Planned.Stop(Attempt.Done)
            delayMillis == null -> Planned.Stop(Attempt.GaveUp(plan))
            else -> Planned.Ready(plan, delayMillis)
        }
    }

    private suspend fun sendIfStillFailed(
        target: RuntimeTarget,
        sessionId: String,
        planned: TransportResumePlan,
    ): Attempt {
        val messages = fetchMessages(target, sessionId) ?: return Attempt.GaveUp(planned)
        val fresh = transportResumePlan(messages)
        if (fresh == null) resetIfSettled(messages, sessionId)
        return when {
            fresh == null || fresh.errorMessageId != planned.errorMessageId -> Attempt.Done
            else -> {
                incrementFailures(sessionId)
                if (sendResume(target, sessionId, fresh)) Attempt.Done else Attempt.Retry(fresh)
            }
        }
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
     * transient failure or the resume prompt itself: a clean completion, a failure that is not
     * resumed, or the user re-prompting by hand all mean the next drop starts a fresh streak.
     * The resume prompt must not reset it - it is this scheduler's own doing, and counting it
     * would hand a permanently resetting provider a fresh budget every attempt.
     */
    private fun resetIfSettled(
        messages: List<OpenCodeMessage>,
        sessionId: String,
    ) {
        val last = messages.lastOrNull() ?: return
        if (!(last.info.role == "user" && last.isResumePrompt())) {
            synchronized(lock) { consecutiveFailures.remove(sessionId) }
        }
    }

    /**
     * Ends the session's failure streak when a newly failed turn answered a prompt the user
     * sent by hand rather than this scheduler's resume prompt: a manual re-prompt starts a fresh
     * budget, even after an earlier streak ran out, while the resumes' own prompts keep counting
     * against the current one. Only a failure not seen before counts - a resume whose send
     * failed leaves the same failed turn (after the same manual prompt) on top of the
     * transcript, and resetting on it would retry a refusing runtime forever.
     */
    private fun resetIfManualTurn(
        messages: List<OpenCodeMessage>,
        sessionId: String,
        plan: TransportResumePlan,
    ) {
        val newFailure =
            synchronized(lock) { lastFailedMessageIds.put(sessionId, plan.errorMessageId) != plan.errorMessageId }
        val lastPrompt = messages.lastOrNull { it.info.role == "user" }
        if (newFailure && lastPrompt != null && !lastPrompt.isResumePrompt()) {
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

    private fun OpenCodeMessage.isResumePrompt(): Boolean =
        parts.any { part -> part.type == "text" && part.text == TRANSPORT_RESUME_PROMPT }

    private sealed interface Attempt {
        data object Done : Attempt

        data class Retry(
            val plan: TransportResumePlan,
        ) : Attempt

        data class GaveUp(
            val plan: TransportResumePlan?,
        ) : Attempt
    }

    private sealed interface Planned {
        data class Ready(
            val plan: TransportResumePlan,
            val delayMillis: Long,
        ) : Planned

        data class Stop(
            val outcome: Attempt,
        ) : Planned
    }
}

/**
 * A failure a resume was scheduled for, as the caller saw it: what to report if the resume
 * cannot go ahead, and whether the caller already wrote it to the activity log.
 */
internal data class ResumeFailure(
    val message: String? = null,
    val name: String? = null,
    val alreadyLogged: Boolean = false,
)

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
 * transient provider failure, or null when there is nothing to resume.
 *
 * A transient failure is a dropped connection, a provider that was briefly overloaded,
 * unavailable or behind a failed gateway, or a content-safety screening service that was itself
 * unreachable (nothing was judged, so the prompt can be retried, #682). Deliberately stopped turns
 * are excluded by their abort error, and auth, rate-limit (429), content-safety refusals and other
 * server failures keep their existing reporting - replaying them would just fail again at the same
 * wall. A user message on top of the failure means the user already re-prompted, so there is
 * nothing left to resume.
 */
internal fun transportResumePlan(messages: List<OpenCodeMessage>): TransportResumePlan? {
    val last = messages.lastOrNull() ?: return null
    val error = last.info.error
    val text = error?.message ?: error?.name
    val model = last.info.effectiveModel
    return when {
        last.info.role == "user" -> null
        error == null || error.isAbort -> null
        text == null || !isSafeToAutoResume(text) -> null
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
