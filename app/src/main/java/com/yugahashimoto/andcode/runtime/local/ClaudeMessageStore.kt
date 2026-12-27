package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File

/**
 * Chat history for the local Claude Code agent, kept in memory and flushed to disk.
 *
 * Streaming a single answer produces hundreds of message updates, so writes are coalesced: the
 * in-memory map is authoritative and [flush] is called at turn boundaries rather than per update.
 *
 * The history is read and written as a stream. Going through `readText`/`encodeToString` held the
 * whole file as a String on top of the decoded messages, several times the size of the history in
 * heap at once, which is enough to hit the app's heap limit on a long history (issue #350). The
 * write also goes to a temporary file first, so an allocation failure or a killed process
 * mid-write cannot truncate the history that was already on disk. A history that cannot be read is
 * set aside before the first write rather than overwritten.
 */
@OptIn(ExperimentalSerializationApi::class)
class ClaudeMessageStore(
    private val file: File,
    private val json: Json,
) {
    /** Read from [file] on first use, see [preload]. Use it only while holding this store's lock. */
    private val messages by lazy(::read)
    private var loaded = false
    private var dirty = false

    private fun read(): MutableMap<String, MutableList<OpenCodeMessage>> {
        val history = linkedMapOf<String, MutableList<OpenCodeMessage>>()
        var shrunk = false
        // No history yet is normal, not a read failure.
        loaded =
            !file.exists() ||
            runCatching {
                file.inputStream().buffered().use { json.decodeFromStream<Map<String, List<OpenCodeMessage>>>(it) }
            }.mapCatching { decoded ->
                decoded.forEach { (sessionId, sessionMessages) ->
                    // A history written before tool output was bounded can hold megabytes per tool call.
                    // Bounding it as it loads shrinks what stays in the heap.
                    history[sessionId] =
                        sessionMessages
                            .map { message ->
                                message.withBoundedToolOutput().also { if (it !== message) shrunk = true }
                            }.toMutableList()
                }
            }.onFailure { Log.w(TAG, "Could not read the history in ${file.name}", it) }
                .isSuccess
        // Shrink the file now rather than at the next turn boundary: someone who only reads their
        // history would otherwise decode the full oversized file on every launch.
        if (shrunk && loaded) dirty = runCatching { write(history) }.isFailure
        return history
    }

    /**
     * Reads the history now instead of on first use. The stores are created while the app starts, on
     * the main thread, and reading a long history there delayed the first frame. Called in the
     * background, this lets the start go on, and a caller that needs the history sooner waits for it.
     */
    @Synchronized
    fun preload() {
        messages.size
    }

    @Synchronized
    fun list(sessionId: String): List<OpenCodeMessage> = messages[sessionId].orEmpty().toList()

    /**
     * Converts tool calls left in an in-flight state by a process that disappeared into a
     * terminal error. This is also applied to history loaded after an app restart, where there is
     * no stream event left to do the cleanup.
     */
    @Synchronized
    fun settleRunningTools(
        sessionId: String,
        error: String,
    ): List<OpenCodeMessage> {
        val existing = messages[sessionId].orEmpty()
        val updated =
            existing.map { message ->
                message.copy(
                    parts =
                        message.parts.map { part ->
                            if (part.type == "tool") part.copy(state = part.state?.settled(error)) else part
                        },
                )
            }
        if (updated != existing) {
            messages[sessionId] = updated.toMutableList()
            dirty = true
            flush()
        }
        return updated.toList()
    }

    /**
     * Adds [message], replacing any earlier version of the same message id. Tool output is kept
     * only up to [MAX_STORED_TOOL_OUTPUT_CHARS]; the chat never shows more than its tail.
     */
    @Synchronized
    fun upsert(
        sessionId: String,
        message: OpenCodeMessage,
    ) {
        val stored = message.withBoundedToolOutput()
        val sessionMessages = messages.getOrPut(sessionId) { mutableListOf() }
        val existing = sessionMessages.indexOfFirst { it.info.id == stored.info.id }
        if (existing >= 0) sessionMessages[existing] = stored else sessionMessages += stored
        dirty = true
    }

    /**
     * Saves a reply that is still streaming, unless the store already holds it as finished: a save
     * that lands after the turn ended must not turn the finished reply back into a running one.
     */
    @Synchronized
    fun upsertUnlessFinished(
        sessionId: String,
        message: OpenCodeMessage,
    ) {
        val stored = messages[sessionId]?.firstOrNull { it.info.id == message.info.id }
        if (stored != null && (stored.info.time.completed != null || stored.info.error != null)) return
        upsert(sessionId, message)
    }

    /** Commit a recovered transcript only if no live notification has changed the snapshot. */
    @Synchronized
    internal fun restoreIfUnchanged(
        sessionId: String,
        snapshot: List<OpenCodeMessage>,
        recovered: List<OpenCodeMessage>,
    ): Boolean {
        if (messages[sessionId].orEmpty() != snapshot) return false
        if (snapshot != recovered) {
            messages[sessionId] = recovered.map { it.withBoundedToolOutput() }.toMutableList()
            dirty = true
            flush()
        }
        return true
    }

    /**
     * Names assistant messages saved before the runtime recorded their model with [model].
     * Messages that already carry a model keep it, so a chat that switched models keeps each turn's
     * own.
     */
    @Synchronized
    fun backfillAssistantModel(
        sessionId: String,
        model: OpenCodeModelReference,
    ): List<OpenCodeMessage> {
        val existing = messages[sessionId].orEmpty()
        if (existing.isEmpty()) return emptyList()
        var changed = false
        val updated =
            existing.map { message ->
                val hasModel =
                    message.info.effectiveModel?.let { it.providerId.isNotBlank() && it.modelId.isNotBlank() } == true
                if (message.info.role == "assistant" && !hasModel) {
                    changed = true
                    message.copy(info = message.info.copy(model = model))
                } else {
                    message
                }
            }
        if (changed) {
            messages[sessionId] = updated.toMutableList()
            dirty = true
            flush()
        }
        return updated.toList()
    }

    @Synchronized
    fun remove(sessionId: String) {
        if (messages.remove(sessionId) != null) dirty = true
        flush()
    }

    @Synchronized
    fun removeMessage(
        sessionId: String,
        messageId: String,
    ): Boolean {
        val list = messages[sessionId] ?: return false
        val removed = list.removeAll { it.info.id == messageId }
        if (removed) {
            dirty = true
            flush()
        }
        return removed
    }

    @Synchronized
    fun flush() {
        if (!dirty) return
        runCatching {
            if (!loaded) {
                preserveUnreadableHistory(file)
                loaded = true
            }
            write(messages)
            dirty = false
        }.onFailure { Log.w(TAG, "Could not write the history in ${file.name}", it) }
    }

    private fun write(history: Map<String, List<OpenCodeMessage>>) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.outputStream().buffered().use { output ->
            json.encodeToStream(history.mapValues { it.value.toList() }, output)
        }
        if (!temporary.renameTo(file)) {
            temporary.delete()
            error("Could not replace ${file.name}")
        }
    }

    private companion object {
        const val TAG = "ClaudeMessageStore"
    }
}

/**
 * Moves a history [file] that could not be read out of the way, so that the next write does not
 * destroy it. A failed load (corrupt JSON, or an OOM while decoding a long history) leaves an empty
 * map behind, which would otherwise silently replace the real history with only the messages written
 * since. Throws if the file cannot be moved, and then nothing may be written over it.
 */
internal fun preserveUnreadableHistory(file: File) {
    // The backup name is fixed: a second unreadable history replaces the first, which keeps one
    // copy for manual recovery without piling up files on every failure.
    file.takeIf(File::exists)?.let { unreadable ->
        val backup = File(unreadable.parentFile, "${unreadable.name}.unreadable")
        if (backup.exists()) backup.delete()
        check(unreadable.renameTo(backup)) { "Cannot preserve unreadable ${unreadable.name}" }
    }
}

/** The state of a tool whose process is gone: if it was still running it has failed, and so has what was running inside it. */
private fun Map<String, JsonElement>.settled(error: String): Map<String, JsonElement> {
    val status = (this["status"] as? JsonPrimitive)?.contentOrNull
    if (status != "running" && status != "pending") return this
    val failed = this + mapOf("status" to JsonPrimitive("error"), "error" to JsonPrimitive(error))
    val inside = this[ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY] as? JsonArray ?: return failed
    val settledInside =
        inside.map { element ->
            val part = element as? JsonObject ?: return@map element
            val state = part["state"] as? JsonObject ?: return@map element
            JsonObject(part + ("state" to JsonObject(state.settled(error))))
        }
    return failed + (ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY to JsonArray(settledInside))
}
