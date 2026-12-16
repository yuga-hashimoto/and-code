package com.yugahashimoto.andcode.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ContinuityAttachment(
    val filename: String,
    val mime: String,
    val url: String = "",
)

/** One prior message kept so a chat continued on another agent still reads as one conversation. */
@Serializable
data class ContinuityMessage(
    val id: String,
    val isUser: Boolean,
    val text: String,
    val timestamp: Long,
    val completedAt: Long? = null,
    val attachments: List<ContinuityAttachment> = emptyList(),
)

/**
 * The transcript carried into a session after an agent switch.
 *
 * [delivered] stays false until the first prompt actually sends the handoff context to the new
 * backend, so reopening the session after a failed first send still carries that context on retry.
 */
@Serializable
data class ContinuityRecord(
    val messages: List<ContinuityMessage> = emptyList(),
    val sourceLabel: String = "",
    val delivered: Boolean = false,
)

/** Where the transcript that precedes an agent switch is kept for the new session. */
interface SessionContinuityStore {
    fun load(
        runtimeId: String,
        sessionId: String,
    ): ContinuityRecord?

    fun save(
        runtimeId: String,
        sessionId: String,
        record: ContinuityRecord,
    )

    fun clear(
        runtimeId: String,
        sessionId: String,
    )
}

class SessionContinuityRepository(context: Context) : SessionContinuityStore {
    private val preferences: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    @Synchronized
    override fun load(
        runtimeId: String,
        sessionId: String,
    ): ContinuityRecord? =
        runCatching {
            preferences.getString(key(runtimeId, sessionId), null)
                ?.let { json.decodeFromString<ContinuityRecord>(it) }
        }.getOrNull()

    @Synchronized
    override fun save(
        runtimeId: String,
        sessionId: String,
        record: ContinuityRecord,
    ) {
        val trimmed = record.copy(messages = record.messages.takeLast(MAX_STORED_MESSAGES))
        if (trimmed.messages.isEmpty()) {
            clear(runtimeId, sessionId)
            return
        }
        runCatching {
            preferences.edit()
                .putString(key(runtimeId, sessionId), json.encodeToString(trimmed))
                .apply()
        }
    }

    @Synchronized
    override fun clear(
        runtimeId: String,
        sessionId: String,
    ) {
        preferences.edit().remove(key(runtimeId, sessionId)).apply()
    }

    private fun key(
        runtimeId: String,
        sessionId: String,
    ): String = "$KEY_PREFIX${runtimeId}_$sessionId"

    private companion object {
        const val PREFS_NAME = "opencode_android_session_continuity"
        const val KEY_PREFIX = "continuation_"
        const val MAX_STORED_MESSAGES = 120
    }
}
