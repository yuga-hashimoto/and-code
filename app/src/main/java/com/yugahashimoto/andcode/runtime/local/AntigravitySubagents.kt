package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodePart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.RandomAccessFile
import java.net.URI

/** Tool name agy gives the step that launches subagents (`step_type: "subagent"`). */
internal const val ANTIGRAVITY_SUBAGENT_TOOL = "invoke_subagent"

/**
 * Key in an `invoke_subagent` part's `state` holding the child's `log_uri` as agy reported it, a
 * guest path. It is kept as reported and mapped to the host only when read, so a stored card keeps
 * working if the rootfs location changes.
 */
internal const val ANTIGRAVITY_SUBAGENT_LOG_URI_STATE_KEY = "subagent_log_uri"

/**
 * Turns a subagent's live `transcript.jsonl` into the same grouped child parts a Claude Code
 * subagent card carries (`ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY`), so the shared card and
 * the read-only subagent view render it without an Antigravity-specific path.
 *
 * Record shapes (agy 1.5.25): `SYSTEM_MESSAGE` wraps the prompt the parent sent, `PLANNER_RESPONSE`
 * carries the model's `content` and/or `tool_calls`, and any other type (`GENERIC`, ...) is the
 * output of the tool calls of the planner step before it.
 */
internal object AntigravitySubagentTranscript {
    /** What a transcript currently says about the child. */
    data class Snapshot(
        val parts: List<OpenCodePart>,
        /** The child's turn ended: see [parse] for the rule. */
        val finished: Boolean,
        /** The child's closing message, for the card's result preview. */
        val reply: String?,
        val recordCount: Int,
    )

    /** The most of a transcript's end that is read; a longer run only loses its oldest steps. */
    private const val MAX_READ_BYTES = 1L shl 20

    /** The newest steps kept as child parts, so one long run cannot bloat the stored history. */
    private const val MAX_STEPS = 200

    /**
     * Maps a guest `file:///root/...` URI to the file inside [rootfs], or null when it is not a file
     * URI or would leave the rootfs. The guest's `/root` is `<rootfs>/root` on the host (see
     * [AntigravityMcp] and [AntigravityGuestSettings], which address the same tree this way).
     */
    fun hostFile(
        rootfs: File,
        logUri: String,
    ): File? {
        val path =
            runCatching {
                val uri = URI(logUri)
                if (uri.scheme == null) logUri else uri.takeIf { it.scheme == "file" }?.path
            }.getOrNull()?.takeIf { it.startsWith("/") } ?: return null
        val base = rootfs.toPath().normalize()
        // Lexical check, not canonical: guest symlinks have absolute targets that mean nothing on
        // the host, but `..` must not climb out of the rootfs.
        val resolved = base.resolve(path.trimStart('/')).normalize()
        return resolved.takeIf { it.startsWith(base) && it != base }?.toFile()
    }

    /** The parsed records of [file], reading at most the last [MAX_READ_BYTES]. Half-written lines are skipped. */
    fun readRecords(
        file: File,
        json: Json,
    ): List<JsonObject> {
        val bytes =
            runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val length = raf.length()
                    val start = (length - MAX_READ_BYTES).coerceAtLeast(0)
                    raf.seek(start)
                    ByteArray((length - start).toInt()).also { raf.readFully(it) } to start
                }
            }.getOrNull() ?: return emptyList()
        // After a seek the first line is probably cut in half, and the last may still be being written.
        return String(bytes.first, Charsets.UTF_8)
            .lineSequence()
            .drop(if (bytes.second > 0) 1 else 0)
            .mapNotNull { line ->
                if (line.isBlank()) null else runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
            }.toList()
    }

    /**
     * Whether the child is finished, decided from its own transcript. agy has no "child done" event
     * (the launching step goes `DONE` in under a second while the child keeps running), but a child
     * ends its turn with a model response that makes no tool call, so the run is finished when the
     * last record is a completed `PLANNER_RESPONSE` with content and no `tool_calls`. A child that
     * reports with `send_message` and then keeps working is therefore not cut short.
     */
    private data class ParseContext(
        val partId: String,
        val sessionId: String,
        val childMessageId: String,
    )

    fun parse(
        records: List<JsonObject>,
        partId: String,
        sessionId: String,
    ): Snapshot {
        val context = ParseContext(partId = partId, sessionId = sessionId, childMessageId = "$partId-child")
        val parts = mutableListOf<OpenCodePart>()
        for (i in records.indices) {
            val record = records[i]
            if (record.string(KEY_TYPE) == PLANNER) {
                appendPlannerStep(records, i, record, context, parts)
            }
        }
        val reply = extractFinalReply(records)
        return Snapshot(parts.takeLast(MAX_STEPS), finished = reply != null, reply = reply, recordCount = records.size)
    }

    private fun appendPlannerStep(
        records: List<JsonObject>,
        index: Int,
        record: JsonObject,
        context: ParseContext,
        parts: MutableList<OpenCodePart>,
    ) {
        val step = record.string("step_index") ?: index.toString()
        record.string(KEY_CONTENT)?.takeIf { it.isNotBlank() }?.let { text ->
            parts += OpenCodePart("${context.partId}-c$step-text", context.sessionId, context.childMessageId, type = "text", text = text)
        }
        var next = index + 1
        val outputs = mutableListOf<JsonObject>()
        while (next < records.size && records[next].string(KEY_TYPE) !in STRUCTURAL_TYPES) {
            outputs += records[next++]
        }
        // A later planner step proves every call before it returned, even one without a record.
        val laterStep = next < records.size
        (record["tool_calls"] as? JsonArray).orEmpty().forEachIndexed { k, element ->
            val call = element as? JsonObject ?: return@forEachIndexed
            parts +=
                buildToolCallPart(
                    call = call,
                    output = outputs.getOrNull(k),
                    laterStep = laterStep,
                    toolId = "${context.partId}-c$step-tool-$k",
                    context = context,
                )
        }
    }

    private fun buildToolCallPart(
        call: JsonObject,
        output: JsonObject?,
        laterStep: Boolean,
        toolId: String,
        context: ParseContext,
    ): OpenCodePart {
        val done = laterStep || (output != null && (output.string(KEY_STATUS) ?: STATUS_DONE) == STATUS_DONE)
        return OpenCodePart(
            id = toolId,
            sessionId = context.sessionId,
            messageId = context.childMessageId,
            type = "tool",
            tool = call.string("name") ?: "tool",
            callID = toolId,
            state =
                buildMap {
                    put(KEY_STATUS, JsonPrimitive(if (done) "completed" else STATUS_RUNNING))
                    put("input", call["args"] ?: JsonObject(emptyMap()))
                    output?.string(KEY_CONTENT)?.let { put("output", JsonPrimitive(it)) }
                },
        )
    }

    private fun extractFinalReply(records: List<JsonObject>): String? {
        val last = records.lastOrNull { it.string(KEY_TYPE) != null }
        return last
            ?.takeIf {
                it.string(KEY_TYPE) == PLANNER &&
                    (it.string(KEY_STATUS) ?: STATUS_DONE) == STATUS_DONE &&
                    (it["tool_calls"] as? JsonArray).orEmpty().isEmpty()
            }?.string(KEY_CONTENT)
            ?.takeIf { it.isNotBlank() }
    }

    /** [part] carrying [snapshot]'s child parts, and its status and result for the card. */
    fun apply(
        part: OpenCodePart,
        snapshot: Snapshot,
        json: Json,
    ): OpenCodePart =
        part.withState(
            if (snapshot.finished) "completed" else STATUS_RUNNING,
            JsonArray(snapshot.parts.map { json.encodeToJsonElement(OpenCodePart.serializer(), it) }),
            snapshot.reply,
        )

    /** [part] settled without reading the transcript: [status] is `completed` or `error`. */
    fun settled(
        part: OpenCodePart,
        status: String,
    ): OpenCodePart = part.withState(status, part.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY), null)

    fun isRunning(part: OpenCodePart): Boolean =
        part.tool == ANTIGRAVITY_SUBAGENT_TOOL && (part.state?.get(KEY_STATUS) as? JsonPrimitive)?.contentOrNull == STATUS_RUNNING

    fun logUri(part: OpenCodePart): String? =
        (part.state?.get(ANTIGRAVITY_SUBAGENT_LOG_URI_STATE_KEY) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun OpenCodePart.withState(
        status: String,
        children: JsonElement?,
        reply: String?,
    ): OpenCodePart {
        val updated = state.orEmpty().toMutableMap()
        updated[KEY_STATUS] = JsonPrimitive(status)
        children?.let { updated[ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY] = it }
        reply?.let { updated["output"] = JsonPrimitive(it) }
        return copy(state = updated)
    }

    private const val KEY_TYPE = "type"
    private const val KEY_STATUS = "status"
    private const val KEY_CONTENT = "content"
    private const val STATUS_DONE = "DONE"
    private const val STATUS_RUNNING = "running"
    private const val PLANNER = "PLANNER_RESPONSE"
    private val STRUCTURAL_TYPES = setOf<String?>(PLANNER, "SYSTEM_MESSAGE", null)

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
