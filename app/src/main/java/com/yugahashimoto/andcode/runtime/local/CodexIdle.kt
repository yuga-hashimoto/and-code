package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun codexThreadIsIdle(status: JsonObject?): Boolean =
    when ((status?.get("type") as? JsonPrimitive)?.content) {
        "idle", "notLoaded", "systemError" -> true
        else -> false
    }

internal fun List<OpenCodeMessage>.hasUnsettledCodexTools(): Boolean =
    any { message ->
        message.parts.any { part ->
            val status = (part.state?.get("status") as? JsonPrimitive)?.content
            part.type == "tool" && (status == "running" || status == "pending")
        }
    }

/**
 * A status notification can precede the final items of a turn. Give normal completion
 * priority, then check the live thread. A failed or stale read proves nothing.
 * The caller must also check ownership when committing the result.
 */
internal suspend fun confirmCodexIdle(
    expected: String?,
    current: () -> String?,
    readThread: suspend () -> JsonObject,
    graceMillis: Long = 0,
    timeoutMillis: Long = 5_000,
): Boolean {
    if (graceMillis > 0) delay(graceMillis)
    if (current() != expected) return false
    val thread =
        runCatching {
            withTimeoutOrNull(timeoutMillis) { readThread() }
        }.getOrElse { error ->
            if (error is CancellationException || error !is Exception) throw error
            null
        }
    return codexThreadIsIdle(thread?.get("status") as? JsonObject) && current() == expected
}
