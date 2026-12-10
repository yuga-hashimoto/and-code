package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeApiException

internal enum class ChatErrorKind {
    RUNTIME_NOT_READY,
    TRANSIENT_CONNECTION,
    AUTH_ERROR,
    RATE_LIMITED,
    SERVER_ERROR,
    NOT_FOUND,
    ZEN_FREE_TIER,

    /** The provider refuses the model where the device is (#521): another model has to be picked. */
    MODEL_REGION_LOCKED,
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
        runtimeNotReadySignals.any(normalized::contains) -> ChatErrorKind.RUNTIME_NOT_READY
        zenFreeTierSignals.any(normalized::contains) -> ChatErrorKind.ZEN_FREE_TIER
        regionLockedSignals.any(normalized::contains) -> ChatErrorKind.MODEL_REGION_LOCKED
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
 * The title and body string resources that explain a [ChatErrorKind] with a known way out, in place
 * of the runtime's raw message, or null when the raw message is shown as it is.
 */
internal fun guidedErrorText(kind: ChatErrorKind?): Pair<Int, Int>? =
    when (kind) {
        ChatErrorKind.ZEN_FREE_TIER ->
            R.string.chat_error_zen_free_tier_title to R.string.chat_error_zen_free_tier_body
        ChatErrorKind.MODEL_REGION_LOCKED ->
            R.string.chat_error_region_locked_title to R.string.chat_error_region_locked_body
        else -> null
    }
