package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeApiException
import com.yugahashimoto.andcode.core.api.RunRetry

internal enum class ChatErrorKind {
    RUNTIME_NOT_READY,
    TRANSIENT_CONNECTION,
    AUTH_ERROR,
    RATE_LIMITED,
    SERVER_ERROR,
    NOT_FOUND,
    ZEN_FREE_TIER,

    /** OpenCode Zen's free models used up their free allowance (#989): it resets, or another model goes on now. */
    ZEN_FREE_QUOTA,

    /** The provider refuses the model where the device is (#521): another model has to be picked. */
    MODEL_REGION_LOCKED,

    /** The app's process went away while the reply ran (#992): the reply so far is kept, and the user can go on. */
    INTERRUPTED,

    /** The local runtime's process ended while the reply ran (#1016): kept, and the user can go on as after [INTERRUPTED]. */
    RUNTIME_STOPPED,

    /** The model wrote its tool call as reply text, so nothing ran (#1028). */
    MALFORMED_TOOL_CALL,
    GENERIC,
}

internal fun classifyChatError(throwable: Throwable?): ChatErrorKind? {
    if (throwable == null) return null
    if (throwable is OpenCodeApiException) {
        return classifyByStatusCode(throwable.statusCode)
    }
    return classifyChatError(throwable.message)
}

internal fun classifyChatError(message: String?): ChatErrorKind? {
    val normalized = message?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null

    val runtimeNotReadySignals =
        listOf(
            "runtime is not installed",
            "connection is not configured",
            "runtime is not configured",
            "no runtime configured",
        )
    val zenFreeTierSignals =
        listOf(
            "free tier can only be used from within opencode",
            "free tier can only be used in opencode",
        )
    // Zen answers an exhausted free allowance with FreeUsageLimitError, which OpenCode passes on or
    // rewrites as "Free usage exceeded, subscribe to Go" (#989). Matched before the HTTP 429 it comes with.
    val zenFreeQuotaSignals =
        listOf(
            "freeusagelimiterror",
            "free usage limit reached",
            "free usage exceeded",
        )
    // OpenCode's free default model answers a restricted region with a 403 RegionError (#521).
    // Matched before the HTTP code, which alone would read as a plain auth failure.
    val regionLockedSignals =
        listOf(
            "regionerror",
            "not available in your country",
            "not available in your region",
            "unsupported_country_region_territory",
            "unsupported country",
        )
    val rateLimitSignals =
        listOf(
            "too many requests",
            "rate limit",
            "rate_limit",
            "rate-limit",
        )
    val transientSignals =
        listOf(
            "unexpected end of stream",
            "stream was reset",
            "connection reset",
            // Bun reports a dropped provider stream as `ECONNRESET: The socket connection was
            // closed unexpectedly`, which matches none of the older phrasings on its own.
            "econnreset",
            "connection lost",
            "connection was closed",
            "connection refused",
            "connection closed",
            "connection aborted",
            "failed to connect",
            "connect failed",
            "connect timed out",
            "could not connect",
            "cannot connect",
            "unable to connect",
            "can't connect",
            "cant connect",
            "socket closed",
            "socket is closed",
            "closed by peer",
            "timeout",
            "timed out",
            "event stream closed",
        )
    val httpCode = HTTP_CODE_REGEX.find(normalized)?.groupValues?.get(1)?.toIntOrNull()
    return when {
        // The runtime's own wording for a reply it found left behind; see INTERRUPTED_TURN_MESSAGE.
        normalized.contains("app closed while this reply was running") -> ChatErrorKind.INTERRUPTED
        // The same for a reply the runtime's process ending cut off; see RUNTIME_STOPPED_TURN_MESSAGE.
        normalized.contains("local runtime stopped while this reply was running") -> ChatErrorKind.RUNTIME_STOPPED
        // The chat's own notice for leaked call markup; see MALFORMED_TOOL_CALL_MESSAGE.
        normalized.contains("wrote a tool call as text") -> ChatErrorKind.MALFORMED_TOOL_CALL
        runtimeNotReadySignals.any(normalized::contains) -> ChatErrorKind.RUNTIME_NOT_READY
        zenFreeTierSignals.any(normalized::contains) -> ChatErrorKind.ZEN_FREE_TIER
        zenFreeQuotaSignals.any(normalized::contains) -> ChatErrorKind.ZEN_FREE_QUOTA
        regionLockedSignals.any(normalized::contains) -> ChatErrorKind.MODEL_REGION_LOCKED
        rateLimitSignals.any(normalized::contains) -> ChatErrorKind.RATE_LIMITED
        httpCode != null -> classifyByStatusCode(httpCode)
        transientSignals.any(normalized::contains) -> ChatErrorKind.TRANSIENT_CONNECTION
        else -> ChatErrorKind.GENERIC
    }
}

private fun classifyByStatusCode(code: Int): ChatErrorKind =
    when {
        code == 401 || code == 403 -> ChatErrorKind.AUTH_ERROR
        code == 404 -> ChatErrorKind.NOT_FOUND
        code == 429 -> ChatErrorKind.RATE_LIMITED
        code in 500..599 -> ChatErrorKind.SERVER_ERROR
        code == 0 -> ChatErrorKind.TRANSIENT_CONNECTION
        else -> ChatErrorKind.GENERIC
    }

private val HTTP_CODE_REGEX = Regex("""http\s+(\d{3})""")

/**
 * Wording for a content-safety *availability* failure: the provider could not run its screening
 * service, so nothing was refused and the same prompt usually goes through on a later attempt.
 * This is deliberately narrower than [CONTENT_SAFETY_SIGNAL] - any other content-safety message
 * still means a refusal, which retrying cannot clear (#682).
 */
private val CONTENT_SAFETY_UNAVAILABLE_SIGNALS =
    listOf(
        "content safety screening is temporarily unavailable",
        "content safety screening temporarily unavailable",
    )

/**
 * Whether a failed turn may be re-prompted automatically, so a provider that was briefly overloaded
 * or unavailable can finish the run instead of leaving it dead until the user types "continue".
 *
 * Content-safety refusals and rate limits are never retried this way: repeating them cannot help,
 * and a rate limit would only add load. An HTTP 429 wins over any overload wording in the same
 * message, while a content-safety refusal wins over everything, including a 5xx code. The one
 * content-safety exception is [CONTENT_SAFETY_UNAVAILABLE_SIGNALS], where the screening service
 * itself was unreachable and the prompt was never judged.
 */
internal fun isSafeToAutoResume(message: String?): Boolean {
    val normalized = autoResumeNormalized(message) ?: return false
    val screeningUnavailable = CONTENT_SAFETY_UNAVAILABLE_SIGNALS.any(normalized::contains)
    if (normalized.contains(CONTENT_SAFETY_SIGNAL) && !screeningUnavailable) return false
    val httpCode = autoResumeHttpCode(normalized)
    val kind = classifyChatError(normalized)
    if (httpCode == RATE_LIMIT_STATUS_CODE || kind == ChatErrorKind.RATE_LIMITED) return false
    return screeningUnavailable ||
        kind == ChatErrorKind.TRANSIENT_CONNECTION ||
        (httpCode != null && httpCode in AUTO_RESUME_STATUS_CODES) ||
        AUTO_RESUME_SIGNALS.any(normalized::contains)
}

/** Provider wording for a request that failed for a reason that a later retry can clear. */
private val AUTO_RESUME_SIGNALS =
    listOf(
        "overloaded",
        "service unavailable",
        "bad gateway",
        "gateway timeout",
        // Gemini answers a tool declaration the connection drop left stale with "Function id '…'
        // version 'null': Specified function in account '…' is not found". The task is intact and
        // the next turn regenerates the call (#713), so the same resume that covers a dropped
        // stream covers it - still capped by the bounded streak, so a provider that keeps saying
        // it is reported instead of retried forever.
        "specified function in account",
    )

private val AUTO_RESUME_STATUS_CODES = setOf(502, 503, 504)
private const val RATE_LIMIT_STATUS_CODE = 429
private const val CONTENT_SAFETY_SIGNAL = "content safety"

private fun autoResumeNormalized(message: String?): String? = message?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

private fun autoResumeHttpCode(normalized: String): Int? = HTTP_CODE_REGEX.find(normalized)?.groupValues?.get(1)?.toIntOrNull()

/**
 * The title and body string resources that explain a [ChatErrorKind] with a known way out, in place
 * of the runtime's raw message, or null when the raw message is shown as it is.
 */
internal fun guidedErrorText(kind: ChatErrorKind?): Pair<Int, Int>? =
    when (kind) {
        ChatErrorKind.ZEN_FREE_TIER ->
            R.string.chat_error_zen_free_tier_title to R.string.chat_error_zen_free_tier_body
        ChatErrorKind.ZEN_FREE_QUOTA ->
            R.string.chat_error_zen_free_quota_title to R.string.chat_error_zen_free_quota_body
        ChatErrorKind.MODEL_REGION_LOCKED ->
            R.string.chat_error_region_locked_title to R.string.chat_error_region_locked_body
        ChatErrorKind.INTERRUPTED ->
            R.string.chat_error_interrupted_title to R.string.chat_error_interrupted_body
        ChatErrorKind.RUNTIME_STOPPED ->
            R.string.chat_error_runtime_stopped_title to R.string.chat_error_runtime_stopped_body
        ChatErrorKind.MALFORMED_TOOL_CALL ->
            R.string.chat_error_malformed_tool_call_title to R.string.chat_error_malformed_tool_call_body
        else -> null
    }

/** Whether the turn can be gone on with from where it stopped, so its card offers Continue (#992, #1016). */
internal fun ChatErrorKind?.offersContinue(): Boolean = this == ChatErrorKind.INTERRUPTED || this == ChatErrorKind.RUNTIME_STOPPED

/** Whether the way out of this error is another model, so its card offers the model picker first. */
internal fun ChatErrorKind?.picksAnotherModel(): Boolean = this == ChatErrorKind.ZEN_FREE_QUOTA || this == ChatErrorKind.MODEL_REGION_LOCKED

/** What a failed turn's card can offer; each is left out where it is null. */
data class ErrorCardActions(
    val onOpenProviderSettings: (() -> Unit)? = null,
    /** Opens the model picker, for a failed turn whose way out is another model (#989). */
    val onPickModel: (() -> Unit)? = null,
    /**
     * Sends a prompt to [sessionId] without touching the composer's draft or files, for an
     * interrupted turn the user goes on with (#992). It answers false when nothing was sent.
     */
    val onSendReply: ((sessionId: String, text: String) -> Boolean)? = null,
    val sessionId: String? = null,
)

/** Whether a provider retry is waiting on an exhausted free allowance, which only clears after a while (#1084). */
internal fun RunRetry.waitsOnFreeQuota(): Boolean = classifyChatError(message) == ChatErrorKind.ZEN_FREE_QUOTA
