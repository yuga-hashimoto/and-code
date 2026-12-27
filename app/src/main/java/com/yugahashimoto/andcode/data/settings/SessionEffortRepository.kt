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
    ): SessionEffort? = decode(preferences.getString(key(runtimeId, sessionId), null))

    fun loadForModel(
        runtimeId: String,
        sessionId: String,
        providerId: String,
        modelId: String,
    ): SessionEffort? =
        decode(preferences.getString(modelKey(runtimeId, sessionId, providerId, modelId), null))
            ?: load(runtimeId, sessionId)?.takeIf { it.providerId == providerId && it.modelId == modelId }

    fun save(
        runtimeId: String,
        sessionId: String,
        effort: SessionEffort,
    ) {
        val encoded = Json.encodeToString(effort)
        preferences
            .edit()
            .putString(key(runtimeId, sessionId), encoded)
            .putString(modelKey(runtimeId, sessionId, effort.providerId, effort.modelId), encoded)
            .apply()
    }

    /** Clears the active session effort while keeping per-model choices for when the user switches back. */
    fun clearActive(
        runtimeId: String,
        sessionId: String,
    ) {
        preferences.edit().remove(key(runtimeId, sessionId)).apply()
    }

    fun clear(
        runtimeId: String,
        sessionId: String,
    ) {
        val prefix = modelPrefix(runtimeId, sessionId)
        val editor = preferences.edit().remove(key(runtimeId, sessionId))
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.apply()
    }

    private fun decode(raw: String?): SessionEffort? = runCatching { raw?.let { Json.decodeFromString<SessionEffort>(it) } }.getOrNull()

    // Either id may contain a separator, especially on a remote server.
    private fun key(
        runtimeId: String,
        sessionId: String,
    ): String = "${runtimeId.length}:$runtimeId$sessionId"

    private fun modelPrefix(
        runtimeId: String,
        sessionId: String,
    ): String = "m:${runtimeId.length}:$runtimeId${sessionId.length}:$sessionId"

    private fun modelKey(
        runtimeId: String,
        sessionId: String,
        providerId: String,
        modelId: String,
    ): String = "${modelPrefix(runtimeId, sessionId)}${providerId.length}:$providerId$modelId"
}
