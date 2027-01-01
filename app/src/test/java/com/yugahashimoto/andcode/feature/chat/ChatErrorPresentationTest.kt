package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeApiException
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.runtime.local.INTERRUPTED_TURN_MESSAGE
import com.yugahashimoto.andcode.runtime.local.RUNTIME_STOPPED_TURN_MESSAGE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatErrorPresentationTest {
    @Test
    fun `a provider retry on the free allowance is told apart from an ordinary retry`() {
        assertTrue(RunRetry(attempt = 2, message = "AI.Error: Free usage limit reached").waitsOnFreeQuota())
        assertFalse(RunRetry(attempt = 2, message = "HTTP 429 Too Many Requests").waitsOnFreeQuota())
        assertFalse(RunRetry(attempt = 1, message = null).waitsOnFreeQuota())
    }

    @Test
    fun `classifies missing local runtime as setup required`() {
        assertEquals(
            ChatErrorKind.RUNTIME_NOT_READY,
            classifyChatError("Android local OpenCode runtime is not installed"),
        )
    }

    @Test
    fun `classifies unconfigured connection as setup required`() {
        assertEquals(
            ChatErrorKind.RUNTIME_NOT_READY,
            classifyChatError("OpenCode connection is not configured"),
        )
    }

    @Test
    fun `classifies timeouts as transient connection failures`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("Request timed out"),
        )
    }

    @Test
    fun `returns null when no visible error exists`() {
        assertNull(classifyChatError(null as String?))
        assertNull(classifyChatError("   "))
    }

    @Test
    fun `classifies 401 as auth error via exception`() {
        assertEquals(
            ChatErrorKind.AUTH_ERROR,
            classifyChatError(OpenCodeApiException(401, "OpenCode request failed (HTTP 401)")),
        )
    }

    @Test
    fun `classifies 403 as auth error via exception`() {
        assertEquals(
            ChatErrorKind.AUTH_ERROR,
            classifyChatError(OpenCodeApiException(403, "OpenCode request failed (HTTP 403)")),
        )
    }

    @Test
    fun `classifies 404 as not found via exception`() {
        assertEquals(
            ChatErrorKind.NOT_FOUND,
            classifyChatError(OpenCodeApiException(404, "OpenCode request failed (HTTP 404)")),
        )
    }

    @Test
    fun `classifies 429 as rate limited via exception`() {
        assertEquals(
            ChatErrorKind.RATE_LIMITED,
            classifyChatError(OpenCodeApiException(429, "OpenCode request failed (HTTP 429)")),
        )
    }

    @Test
    fun `classifies 500 as server error via exception`() {
        assertEquals(
            ChatErrorKind.SERVER_ERROR,
            classifyChatError(OpenCodeApiException(500, "OpenCode request failed (HTTP 500)")),
        )
    }

    @Test
    fun `classifies 502 as server error via exception`() {
        assertEquals(
            ChatErrorKind.SERVER_ERROR,
            classifyChatError(OpenCodeApiException(502, "OpenCode request failed (HTTP 502)")),
        )
    }

    @Test
    fun `classifies HTTP codes in message string without exception`() {
        assertEquals(
            ChatErrorKind.AUTH_ERROR,
            classifyChatError("OpenCode request failed (HTTP 401)"),
        )
        assertEquals(
            ChatErrorKind.RATE_LIMITED,
            classifyChatError("OpenCode request failed (HTTP 429): too many requests"),
        )
        assertEquals(
            ChatErrorKind.SERVER_ERROR,
            classifyChatError("OpenCode request failed (HTTP 503): service unavailable"),
        )
    }

    @Test
    fun `classifies connection reset as transient`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("connection reset by peer"),
        )
    }

    @Test
    fun `classifies connection refused as transient`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("Failed to connect to /127.0.0.1:5040: Connection refused"),
        )
    }

    @Test
    fun `classifies a dropped provider stream as transient`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError(
                "Connection lost while reading the response: ECONNRESET: The socket connection was closed " +
                    "unexpectedly. For more information, pass `verbose: true` in the second argument to fetch()",
            ),
        )
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("The socket connection was closed unexpectedly"),
        )
    }

    @Test
    fun `classifies issue 306 provider connectivity failure as transient`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("Cannot connect to API: Unable to connect. Is the computer able to access the url?"),
        )
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError("APIError: Cannot connect to API: Unable to connect. Is the computer able to access the url?"),
        )
    }

    @Test
    fun `classifies non-HTTP throwable by message`() {
        assertEquals(
            ChatErrorKind.TRANSIENT_CONNECTION,
            classifyChatError(java.net.SocketTimeoutException("connect timed out")),
        )
    }

    @Test
    fun `returns null for null throwable`() {
        assertNull(classifyChatError(null as Throwable?))
    }

    @Test
    fun `classifies issue 339 zen free tier client gate`() {
        assertEquals(
            ChatErrorKind.ZEN_FREE_TIER,
            classifyChatError(
                "Error from provider (Console): OpenCode's free tier can only be used from within OpenCode, use the official OpenCode desktop or CLI instead.",
            ),
        )
        assertEquals(
            ChatErrorKind.ZEN_FREE_TIER,
            classifyChatError("OpenCode's free tier can only be used in OpenCode"),
        )
        assertEquals(
            ChatErrorKind.ZEN_FREE_TIER,
            classifyChatError(
                "OpenCode request failed (HTTP 403): OpenCode's free tier can only be used from within OpenCode",
            ),
        )
    }

    @Test
    fun `classifies the zen free allowance running out as its own kind, ahead of the 429 it carries`() {
        // Zen's own answer and OpenCode's rewrite of it (#989).
        assertEquals(
            ChatErrorKind.ZEN_FREE_QUOTA,
            classifyChatError(
                "HTTP 429: {\"type\":\"error\",\"error\":{\"type\":\"FreeUsageLimitError\"," +
                    "\"message\":\"Free usage limit reached.\"}}",
            ),
        )
        assertEquals(ChatErrorKind.ZEN_FREE_QUOTA, classifyChatError("Free usage exceeded, subscribe to Go"))
        assertTrue(ChatErrorKind.ZEN_FREE_QUOTA.picksAnotherModel())
        assertEquals(
            com.yugahashimoto.andcode.R.string.chat_error_zen_free_quota_title,
            guidedErrorText(ChatErrorKind.ZEN_FREE_QUOTA)?.first,
        )
    }

    @Test
    fun `does not treat unrelated provider errors as the zen free tier gate`() {
        assertEquals(
            ChatErrorKind.RATE_LIMITED,
            classifyChatError("Error from provider (Console): rate limit exceeded"),
        )
        assertEquals(
            ChatErrorKind.GENERIC,
            classifyChatError("Error from provider (Console): request rejected"),
        )
    }

    @Test
    fun `classifies a region-locked model as its own kind, ahead of the 403 it carries`() {
        // The wording OpenCode surfaced for its free default model in issue #521.
        assertEquals(
            ChatErrorKind.MODEL_REGION_LOCKED,
            classifyChatError("ProviderAuthError: This model is not available in your country (HTTP 403, RegionError)"),
        )
        assertEquals(ChatErrorKind.MODEL_REGION_LOCKED, classifyChatError("RegionError"))
        assertEquals(
            ChatErrorKind.MODEL_REGION_LOCKED,
            classifyChatError("unsupported_country_region_territory: Country, region, or territory not supported"),
        )
    }

    @Test
    fun `a plain 403 is still an auth error`() {
        assertEquals(ChatErrorKind.AUTH_ERROR, classifyChatError("Forbidden (HTTP 403)"))
    }

    @Test
    fun `explains only the kinds with a known way out`() {
        assertEquals(
            com.yugahashimoto.andcode.R.string.chat_error_region_locked_title,
            guidedErrorText(ChatErrorKind.MODEL_REGION_LOCKED)?.first,
        )
        assertEquals(
            com.yugahashimoto.andcode.R.string.chat_error_zen_free_tier_body,
            guidedErrorText(ChatErrorKind.ZEN_FREE_TIER)?.second,
        )
        assertNull(guidedErrorText(ChatErrorKind.AUTH_ERROR))
        assertNull(guidedErrorText(null))
    }

    @Test
    fun `auto resume accepts transient provider messages`() {
        val safeMessages =
            listOf(
                "connection reset",
                "Timed out waiting for response data",
                "HTTP 502 Bad Gateway",
                "HTTP 503",
                "HTTP 504",
                "http 503: upstream",
                "Service temporarily overloaded",
                "OVERLOADED_ERROR",
                "Service Unavailable",
                "bad gateway",
                "Gateway Timeout",
                // Gemini's wording when the connection drop left a tool declaration stale (#713).
                "Function id 'call_1' version 'null': Specified function in account 'proj-1' is not found.",
                // The screening service was unreachable, so the prompt was never judged (#682).
                "The session failed: content safety screening is temporarily unavailable",
                "Content safety screening temporarily unavailable",
            )

        safeMessages.forEach { message ->
            assertTrue("expected safe to resume: $message", isSafeToAutoResume(message))
        }
    }

    @Test
    fun `auto resume rejects rate limits content safety and non-transient failures`() {
        val unsafeMessages =
            listOf(
                null,
                "",
                "   ",
                "HTTP 429 Too Many Requests",
                "HTTP 429 overloaded",
                "content safety policy violation",
                "HTTP 503 content safety",
                // A rate limit still wins over the temporary-screen wording (#682).
                "HTTP 429 content safety screening is temporarily unavailable",
                // The new transient wording must not outrank the walls that never retry (#713).
                "HTTP 429 Too Many Requests: Specified function in account 'proj-1' is not found",
                "content safety screening failed: Specified function in account 'proj-1' is not found",
                "HTTP 500 Internal Server Error",
                "HTTP 401",
                "HTTP 403",
                "HTTP 404",
                "Invalid API key",
                "regionerror: not available in your country",
                "runtime is not installed",
                "the assistant had a bad day",
            )

        unsafeMessages.forEach { message ->
            assertFalse("expected unsafe to resume: $message", isSafeToAutoResume(message))
        }
    }

    @Test
    fun `auto resume does not change how the errors are classified`() {
        assertEquals(ChatErrorKind.SERVER_ERROR, classifyChatError("HTTP 503"))
        assertEquals(ChatErrorKind.RATE_LIMITED, classifyChatError("HTTP 429 overloaded"))
        assertEquals(ChatErrorKind.GENERIC, classifyChatError("Service temporarily overloaded"))
        assertEquals(ChatErrorKind.TRANSIENT_CONNECTION, classifyChatError("connection reset"))
    }

    @Test
    fun `plain-text rate limits classify as rate limited and stay out of auto resume`() {
        val rateLimitMessages =
            listOf(
                "Too many requests right now. Please retry in a moment.",
                "Rate limit exceeded for model",
                "rate_limit_error: service unavailable",
                "Provider rate-limit hit while overloaded",
            )
        rateLimitMessages.forEach { message ->
            assertEquals("expected RATE_LIMITED: $message", ChatErrorKind.RATE_LIMITED, classifyChatError(message))
            assertFalse("expected unsafe to resume: $message", isSafeToAutoResume(message))
        }
        // Zen's free quota wording still wins over a rate-limit wrapper.
        assertEquals(
            ChatErrorKind.ZEN_FREE_QUOTA,
            classifyChatError("Free usage exceeded: too many requests"),
        )
    }

    @Test
    fun `a reply the app was closed in reads as interrupted, with its own explanation`() {
        val kind = classifyChatError(INTERRUPTED_TURN_MESSAGE)
        assertEquals(ChatErrorKind.INTERRUPTED, kind)
        assertTrue(guidedErrorText(kind) != null)
        assertFalse(kind.picksAnotherModel())
        assertTrue(kind.offersContinue())
    }

    @Test
    fun `a reply the runtime's end cut off reads as stopped, with its own explanation and Continue`() {
        val kind = classifyChatError(RUNTIME_STOPPED_TURN_MESSAGE)
        assertEquals(ChatErrorKind.RUNTIME_STOPPED, kind)
        assertTrue(guidedErrorText(kind) != null)
        assertNotEquals(guidedErrorText(ChatErrorKind.INTERRUPTED), guidedErrorText(kind))
        assertTrue(kind.offersContinue())
        assertFalse(ChatErrorKind.GENERIC.offersContinue())
    }
}
