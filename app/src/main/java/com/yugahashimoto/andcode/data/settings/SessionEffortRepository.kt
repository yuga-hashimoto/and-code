package com.yugahashimoto.andcode.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** An absent record leaves the backend alone. A saved null variant explicitly asks for the model default. */
@Serializable
data class SessionEffort(
    val providerId: String,
    val modelId: String,
    val variant: String?,
)

class SessionEffortRepository(
    private val preferences: SharedPreferences,
) {
    constructor(context: Context) : this(context.getSharedPreferences("andcode_session_effort", Context.MODE_PRIVATE))

    fun load(
        runtimeId: String,
        sessionId: String,
    ): SessionEffort? =
        runCatching {
            preferences.getString(key(runtimeId, sessionId), null)?.let { Json.decodeFromString<SessionEffort>(it) }
        }.getOrNull()

    fun save(
        runtimeId: String,
        sessionId: String,
        effort: SessionEffort,
    ) {
        preferences.edit().putString(key(runtimeId, sessionId), Json.encodeToString(effort)).apply()
    }

    fun clear(
        runtimeId: String,
        sessionId: String,
    ) {
        preferences.edit().remove(key(runtimeId, sessionId)).apply()
    }

    // Either id may contain a separator, especially on a remote server.
    private fun key(
        runtimeId: String,
        sessionId: String,
    ): String = "${runtimeId.length}:$runtimeId$sessionId"
}
