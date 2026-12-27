package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeCacheTokens
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

@Serializable
internal data class CodexTurnUsage(
    val time: Long,
    val model: String? = null,
    val tokens: OpenCodeSessionTokens = OpenCodeSessionTokens(),
)

@Serializable
private data class UsageHistory(
    val highWater: Long = 0,
    val turns: Map<String, CodexTurnUsage> = emptyMap(),
    /** The turn whose call set [highWater]. */
    val highWaterTurn: String? = null,
)

private data class UsageSample(val cumulative: Long, val count: Long, val tokens: OpenCodeSessionTokens)

private fun JsonObject.count(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

// "last" is one model call, not the user turn. A turn can make many calls. Codex includes
// cache hits in input and reasoning in output, while the dashboard sums disjoint buckets.
private fun sample(usage: JsonObject): UsageSample? {
    val last = usage["last"] as? JsonObject ?: return null
    val cumulative = (usage["total"] as? JsonObject)?.count(TOTAL) ?: return null
    val input = last.count("inputTokens") ?: -1L
    val output = last.count("outputTokens") ?: -1L
    val read = last.count("cachedInputTokens") ?: 0L
    val write = last.count("cacheWriteInputTokens") ?: 0L
    val reasoning = last.count("reasoningOutputTokens") ?: 0L
    val count = last.count(TOTAL) ?: 0L
    // A full-context placeholder can have a total with no corresponding input or output.
    val validTotal = count in 1..cumulative && input in 0..count && output == count - input
    val validCache = read in 0..input && write in 0..(input - read)
    if (!validTotal || !validCache || reasoning !in 0..output) return null
    val tokens = OpenCodeSessionTokens(input - read - write, output - reasoning, reasoning, OpenCodeCacheTokens(read, write))
    return UsageSample(cumulative, count, tokens)
}

private const val TOTAL = "totalTokens"

private operator fun OpenCodeSessionTokens.plus(other: OpenCodeSessionTokens) =
    OpenCodeSessionTokens(
        input + other.input,
        output + other.output,
        reasoning + other.reasoning,
        OpenCodeCacheTokens(
            (cache?.read ?: 0L) + (other.cache?.read ?: 0L),
            (cache?.write ?: 0L) + (other.cache?.write ?: 0L),
        ),
    )

/**
 * One small ledger per thread, separate from transcript snapshots, which omit token counts.
 * Only count calls on turns we actually saw start. Resuming an older thread may replay its
 * cumulative usage; never charge that history to the day it was opened.
 */
internal class CodexUsageStore(private val directory: File) {
    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val updates = changes.asSharedFlow()

    // The turn/start response and turn/started notification can arrive in either order.
    private val models = mutableMapOf<String, Pair<String, String>>()
    private val starts = mutableMapOf<String, Pair<String, CodexTurnUsage>>()

    @Synchronized
    fun started(
        session: String,
        turn: String,
    ) {
        val model = models[session]?.takeIf { it.first == turn }?.second
        starts[session] = turn to CodexTurnUsage(System.currentTimeMillis(), model)
    }

    @Synchronized
    fun model(
        session: String,
        turn: String,
        model: String,
    ) {
        models[session] = turn to model
        val start = starts[session] ?: return
        if (start.first != turn) return
        starts[session] = turn to start.second.copy(model = model)
        // The response to turn/start may arrive after the first usage notification.
        update(session) { history ->
            val row = history.turns[turn] ?: return@update null
            history.copy(turns = history.turns + (turn to row.copy(model = model)))
        }
    }

    @Synchronized
    fun record(
        session: String,
        turn: String,
        usage: JsonObject,
    ) {
        val start = starts[session] ?: return
        if (start.first != turn) return
        val next = sample(usage) ?: return
        update(session) { history ->
            // Repeats and out-of-order snapshots must not count twice. Across gaps count
            // only the reported last call, not the unobserved portion of the increase. A later
            // turn whose total is lower than the mark means Codex started counting again, as it
            // can after a compaction; holding to the old mark would count nothing from then on (#922).
            // A ledger from before the mark's turn was kept falls back to its newest turn.
            val markTurn = history.highWaterTurn ?: history.turns.keys.lastOrNull()
            val restarted = next.cumulative < history.highWater && markTurn != null && markTurn != turn
            if (!restarted && next.cumulative - history.highWater < next.count) return@update null
            val row = history.turns[turn] ?: start.second
            val updated = row.copy(tokens = row.tokens + next.tokens)
            UsageHistory(next.cumulative, history.turns + (turn to updated), turn)
        }
    }

    @Synchronized
    fun remove(session: String) {
        starts.remove(session)
        models.remove(session)
        runCatching { file(session).delete() }
        changes.tryEmit(session)
    }

    fun read(session: String): List<CodexTurnUsage> = history(file(session)).turns.values.toList()

    private fun file(session: String): File {
        require(session.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
        return File(directory, "$session.json")
    }

    private fun history(file: File): UsageHistory =
        if (file.exists()) defaultCodexJson.decodeFromString<UsageHistory>(file.readText()) else UsageHistory()

    private fun update(
        session: String,
        change: (UsageHistory) -> UsageHistory?,
    ) {
        // An unreadable ledger must neither stop the notification reader nor be overwritten.
        runCatching {
            val file = file(session)
            val updated = change(history(file)) ?: return
            directory.mkdirs()
            val temporary = File(directory, "${file.name}.tmp")
            temporary.writeText(defaultCodexJson.encodeToString(updated))
            if (temporary.renameTo(file)) changes.tryEmit(session) else temporary.delete()
        }
    }
}
