package com.yugahashimoto.andcode.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** The separate, user-supplied model that writes the project memory. Blank key means switched off. */
data class MemoryModelConfig(
    val baseUrl: String,
    val model: String,
    val apiKey: String,
) {
    val isUsable: Boolean
        get() = apiKey.isNotBlank() && model.isNotBlank() && baseUrl.startsWith("https://")
}

private const val MIN_NEW_MESSAGES = 4
private const val MAX_BATCH = 30
private const val DEFAULT_COOLDOWN_MS = 60_000L

/**
 * After a turn ends, asks the memory model (OpenAI-compatible chat completions) to update the
 * project memory. Failures never change the memory, and a rate-limited provider is left alone
 * until the time it asked for.
 */
class MemoryKeeper(
    private val store: FreeAssistMemoryStore,
    private val config: () -> MemoryModelConfig,
    private val client: OkHttpClient = OkHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val seen = mutableMapOf<String, String>()
    private val busy = mutableSetOf<String>()

    @Volatile
    private var blockedUntil = 0L

    fun onTurnFinished(
        directory: String?,
        messages: List<ChatMessage>,
    ) {
        if (directory.isNullOrBlank()) return
        scope.launch {
            store.rememberProject(directory)
            update(directory, messages)
        }
    }

    /** Returns true when the memory was updated and saved. Blocking; call off the main thread. */
    internal fun update(
        directory: String,
        messages: List<ChatMessage>,
    ): Boolean {
        val settings = config()
        if (!settings.isUsable || now() < blockedUntil) return false
        val withText = messages.filter { it.text.isNotBlank() }
        synchronized(this) {
            val last = withText.indexOfLast { it.id == seen[directory] }
            if (withText.size - (last + 1) < MIN_NEW_MESSAGES || !busy.add(directory)) return false
        }
        return try {
            val last = withText.indexOfLast { it.id == seen[directory] }
            val batch = withText.drop(last + 1).takeLast(MAX_BATCH)
            val old = store.load(directory)
            val reply = ask(settings, buildMemoryUpdatePrompt(old, batch)) ?: return false
            // Reload so a manual edit made while the model was answering is not overwritten.
            val current = store.load(directory)
            val updated = applyMemoryUpdate(current, reply)
            val saved = updated != current && store.save(directory, updated)
            if (saved) synchronized(this) { seen[directory] = batch.last().id }
            saved
        } finally {
            synchronized(this) { busy.remove(directory) }
        }
    }

    private fun ask(
        settings: MemoryModelConfig,
        prompt: String,
    ): String? {
        val body =
            JSONObject()
                .put("model", settings.model)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                .toString()
        return try {
            val request =
                Request
                    .Builder()
                    .url(settings.baseUrl.trimEnd('/') + "/chat/completions")
                    .header("Authorization", "Bearer " + settings.apiKey.trim())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
            client.newCall(request).execute().use { response ->
                if (response.code == 429) {
                    val seconds = response.header("Retry-After")?.toLongOrNull()
                    blockedUntil = now() + (seconds?.times(1000) ?: DEFAULT_COOLDOWN_MS)
                }
                if (!response.isSuccessful) return null
                JSONObject(response.body?.string().orEmpty())
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
            }
        } catch (_: java.io.IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
