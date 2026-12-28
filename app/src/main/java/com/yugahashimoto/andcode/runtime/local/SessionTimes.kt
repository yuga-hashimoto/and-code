package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import java.time.Instant
import java.time.OffsetDateTime

/** Below this an epoch number counts as seconds, above it as milliseconds (year 5138 in seconds). */
private const val EPOCH_SECONDS_LIMIT = 100_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L

/**
 * A session time as an agent sends it (#1003): an ISO instant ("…Z"), an ISO time with an offset
 * ("…+03:00"), or epoch seconds or milliseconds. Null when it is missing or none of these, so the
 * caller can fall back to something it knows instead of taking the time of the read.
 */
internal fun parseSessionTimeMillis(raw: String?): Long? {
    val text = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    text.toLongOrNull()?.let { number ->
        return if (number in 1 until EPOCH_SECONDS_LIMIT) number * MILLIS_PER_SECOND else number.takeIf { it > 0 }
    }
    return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
}

/** When the newest of [messages] finished, or was sent if it has not; null for a chat with none saved. */
internal fun lastActivityMillis(messages: List<OpenCodeMessage>): Long? =
    messages.maxOfOrNull { it.info.time.completed ?: it.info.time.created }?.takeIf { it > 0 }
