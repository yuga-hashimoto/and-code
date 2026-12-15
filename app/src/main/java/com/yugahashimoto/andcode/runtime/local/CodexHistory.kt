package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap

internal const val THREAD_ITEMS_LIST_METHOD = "thread/items/list"

private const val STARTED_AT_MS_KEY = "startedAtMs"
private const val LEGACY_ITEM_PREFIX = "item-"
private const val USER_ROLE = "user"
private const val DEFAULT_PAGE_SIZE = 100
private const val DEFAULT_MAX_PAGES = 50
private const val METHOD_NOT_FOUND = -32601L
private const val SEND_WAIT_TIMEOUT_MILLIS = 20_000L
private const val FETCH_TIMEOUT_MILLIS = 60_000L
private const val TAG = "CodexHistory"

/**
 * The `thread/items/list` params for one newest-first page of [threadId]'s item history.
 *
 * Paging from the newest end is what keeps the newest items when [CodexHistoryBackfill] hits its
 * page cap; the fetched pages are reversed back into chronological order before conversion. Full
 * history hydration via `thread/read` with `includeTurns` is deprecated for paginated threads on
 * Codex 0.172+, but remains the only way to read a `legacy` history-mode thread.
 */
internal fun codexThreadItemsListParams(
    threadId: String,
    cursor: String? = null,
    limit: Int = DEFAULT_PAGE_SIZE,
): JsonObject =
    buildJsonObject {
        put("threadId", JsonPrimitive(threadId))
        cursor?.takeIf(String::isNotBlank)?.let { put("cursor", JsonPrimitive(it)) }
        put("limit", JsonPrimitive(limit))
        put("sortDirection", JsonPrimitive("desc"))
    }

// The server records background commands when they exit, sometimes after the final answer.
// Move only commands with a known start. Equal or missing timestamps keep their original order.
internal fun commandsInStartOrder(entries: List<JsonObject>): List<JsonObject> {
    fun JsonObject.start() = longOrNull(STARTED_AT_MS_KEY) ?: (get("item") as? JsonObject)?.longOrNull(STARTED_AT_MS_KEY)
    val ordered = entries.toMutableList()
    for (i in ordered.indices) {
        val entry = ordered[i]
        if ((entry["item"] as? JsonObject)?.string("type") != "commandExecution") continue
        val start = entry.start() ?: continue
        val turn = entry.string(CODEX_TURN_ID_KEY) ?: continue
        var position = i
        while (position > 0) {
            val previous = ordered[position - 1]
            if (previous.string(CODEX_TURN_ID_KEY) != turn || (previous.start() ?: start) <= start) break
            ordered[position--] = previous
        }
        ordered[position] = entry
    }
    return ordered
}

/**
 * Converts `thread/items/list` [entries] for [sessionId] into [OpenCodeMessage]s in display order.
 *
 * Uses a dedicated [CodexItemParser] instance so the runtime's live parser (and any in-progress
 * turns it is assembling) is untouched. Live UI events are discarded; only the assembled messages
 * are kept, carrying the historical `startedAtMs`/`completedAtMs` timestamps from each entry or
 * item rather than the parser's wall-clock `now()`.
 *
 * Tool parts still in flight at the end are settled to "error": a history snapshot has no live
 * notification stream left to complete them, so leaving them "running" would spin forever.
 */
internal fun codexHistoryMessages(
    sessionId: String,
    entries: List<JsonObject>,
): List<OpenCodeMessage> {
    if (entries.isEmpty()) return emptyList()
    val parser = CodexItemParser()
    val messagesById = linkedMapOf<String, OpenCodeMessage>()
    val finalAnswerEnds = mutableMapOf<String, Long>()

    // No turn is forgotten along the way: the parser is thrown away with this call, and keeping its
    // turns means items of one turn still merge if another turn's items come between them.
    for (entry in commandsInStartOrder(entries)) {
        val turnId = entry.string(CODEX_TURN_ID_KEY) ?: continue
        val item = entry["item"] as? JsonObject ?: continue

        val body =
            buildJsonObject {
                put("threadId", JsonPrimitive(sessionId))
                put(CODEX_TURN_ID_KEY, JsonPrimitive(turnId))
                put("item", item)
            }
        val parsed = parser.handleNotification(sessionId, "item/completed", body)
        val startedAtMs = entry.longOrNull(STARTED_AT_MS_KEY) ?: item.longOrNull(STARTED_AT_MS_KEY)
        val completedAtMs = entry.longOrNull("completedAtMs") ?: item.longOrNull("completedAtMs")

        for (message in parsed.messages) {
            val previous = messagesById[message.info.id]
            val merged = mergeHistoryTime(previous?.info?.time, message.info.time, startedAtMs, completedAtMs)
            // Commands without a known start can still follow the final answer.
            if (item.string("phase") == "final_answer" && completedAtMs != null) {
                finalAnswerEnds[message.info.id] = completedAtMs
            }
            val mergedTime = finalAnswerEnds[message.info.id]?.let { merged.copy(completed = it) } ?: merged
            messagesById[message.info.id] = message.copy(info = message.info.copy(time = mergedTime))
        }
    }
    return settleRunningTools(messagesById.values.toList())
}

/**
 * Rewrites tool parts left "running"/"pending" by the snapshot to "error", the same settled state
 * [ClaudeMessageStore.settleRunningTools] records when a process disappears. No error text is added:
 * this is a historical status, not a failure worth showing a new string for.
 */
private fun settleRunningTools(messages: List<OpenCodeMessage>): List<OpenCodeMessage> =
    messages.map { message ->
        message.copy(
            parts =
                message.parts.map { part ->
                    val status = part.state?.get("status")?.jsonPrimitive?.contentOrNull
                    if (part.asyncQuestions.isNotEmpty()) {
                        // History has no indication whether a non-blocking question was already answered.
                        part.copy(asyncQuestions = emptyList())
                    } else if (part.type == "tool" && status in setOf("running", "pending")) {
                        part.copy(state = part.state.orEmpty() + ("status" to JsonPrimitive("error")))
                    } else {
                        part
                    }
                },
        )
    }

private fun mergeHistoryTime(
    previous: OpenCodeTime?,
    fallback: OpenCodeTime,
    startedAtMs: Long?,
    completedAtMs: Long?,
): OpenCodeTime {
    if (previous == null) {
        val created = startedAtMs ?: completedAtMs ?: return fallback
        return OpenCodeTime(
            created = created,
            updated = completedAtMs ?: created,
            completed = completedAtMs,
        )
    }
    val created = if (startedAtMs != null && startedAtMs < previous.created) startedAtMs else previous.created
    val updated = listOfNotNull(previous.updated, startedAtMs, completedAtMs).maxOrNull() ?: created
    val completed = listOfNotNull(previous.completed, completedAtMs).maxOrNull()
    return previous.copy(
        created = created,
        updated = updated,
        completed = completed,
    )
}

/**
 * Reconcile an interrupted transcript with the bounded server history. Keep the older
 * local prefix, insert missing turns in replay order and preserve cached-only messages.
 */
internal fun recoverCodexMessages(
    cached: List<OpenCodeMessage>,
    replay: List<OpenCodeMessage>,
): List<OpenCodeMessage> {
    if (cached.isEmpty()) return replay
    if (replay.isEmpty()) return cached
    val positions = cached.withIndex().associate { it.value.info.id to it.index }
    val matches =
        replay.mapIndexed { index, message ->
            positions[message.info.id] ?: legacyPromptIndex(cached, replay, positions, index)
        }
    val result = mutableListOf<OpenCodeMessage>()
    val matched = matches.filterNotNull().toSet()
    var cursor = 0

    fun keepCachedBefore(end: Int) {
        while (cursor < end) {
            if (cursor !in matched) result.add(cached[cursor])
            cursor++
        }
    }
    keepCachedBefore(matched.minOrNull() ?: cached.size)
    replay.forEachIndexed { index, message ->
        val local = matches[index]
        if (local == null) {
            result.add(message)
        } else {
            keepCachedBefore(local)
            result.add(mergeCachedMessage(cached[local], message))
            cursor = maxOf(cursor, local + 1)
        }
    }
    keepCachedBefore(cached.size)
    return result
}

// Legacy rollouts can regenerate user item ids. Match the prompt immediately
// before the same assistant turn so identical prompts in different turns stay distinct.
private fun legacyPromptIndex(
    cached: List<OpenCodeMessage>,
    replay: List<OpenCodeMessage>,
    positions: Map<String, Int>,
    index: Int,
): Int? {
    val prompt = replay[index]
    if (prompt.info.role != USER_ROLE || !prompt.info.id.startsWith(LEGACY_ITEM_PREFIX)) return null
    val reply = replay.getOrNull(index + 1)?.takeIf { it.info.role == "assistant" } ?: return null
    val previous = positions[reply.info.id]?.minus(1) ?: return null
    val local = cached.getOrNull(previous)
    return previous.takeIf { local?.info?.role == "user" && local.text == prompt.text }
}

private fun mergeCachedMessage(
    local: OpenCodeMessage,
    remote: OpenCodeMessage,
): OpenCodeMessage {
    if (local.info.role == USER_ROLE) return local
    // A legacy replay assigns synthetic part ids. Combining both sets would duplicate the reply.
    if (remote.parts.any {
            it.id?.startsWith(LEGACY_ITEM_PREFIX) == true
        } && local.parts.none { it.id?.startsWith(LEGACY_ITEM_PREFIX) == true }
    ) {
        return if (local.text.length > remote.text.length) local else remote
    }
    val parts = local.parts.associateBy { it.id }
    val recovered =
        remote.parts.map { part ->
            val saved = parts[part.id]
            if (saved != null && part.type == "text" && saved.text.orEmpty().startsWith(part.text.orEmpty())) saved else part
        }
    val ids = recovered.mapTo(mutableSetOf()) { it.id }
    // Repair older cached replies whose end time was taken from a trailing command.
    val lastText = local.parts.indexOfLast { it.type == "text" && !it.text.isNullOrBlank() }
    val repaired =
        lastText >= 0 && local.parts.drop(lastText + 1).any { it.tool == "bash" } &&
            remote.parts.lastOrNull { it.type == "text" }?.id == local.parts[lastText].id
    val time =
        if (repaired && remote.info.time.completed != null) {
            local.info.time.copy(completed = remote.info.time.completed)
        } else {
            local.info.time.copy(completed = local.info.time.completed ?: remote.info.time.completed)
        }
    return local.copy(info = local.info.copy(time = time), parts = recovered + local.parts.filterNot { it.id in ids })
}

/**
 * Reconciles [messageStore] with Codex history on first access after each process start.
 *
 * Threads with a turn in flight in AndCode are skipped because the live notification stream owns
 * them. Successful reads, including empty histories, are remembered until the process exits.
 * Failed reads keep the local transcript available and allow retry on the next open.
 *
 * Calls are serialised per session so two callers (opening a chat and sending its first prompt)
 * cannot fetch the same history twice: the waiter sees the store the first caller just filled.
 *
 * `legacy` history-mode threads predate `thread/items/list` and answer it with JSON-RPC
 * `-32601`; for those only, the whole thread is read with `thread/read` and converted into the
 * same entry shape. Any other failure is left to the normal retry-on-next-open path.
 */
internal class CodexHistoryBackfill(
    private val messageStore: ClaudeMessageStore,
    private val isTurnInFlight: (String) -> Boolean,
    private val fetchPage: suspend (JsonObject) -> JsonObject,
    private val readThread: suspend (JsonObject) -> JsonObject = { error("thread/read is not configured") },
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val fetchTimeoutMillis: Long = FETCH_TIMEOUT_MILLIS,
) {
    private val syncedSessions = ConcurrentHashMap.newKeySet<String>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun listMessages(sessionId: String): List<OpenCodeMessage> =
        locks.getOrPut(sessionId) { Mutex() }.withLock { listMessagesLocked(sessionId) }

    /**
     * [listMessages] ahead of a send: gives up after [timeoutMillis], because the app-server client
     * has no timeout of its own and an unanswered history read must not hold the prompt back.
     */
    suspend fun awaitBeforeSend(
        sessionId: String,
        timeoutMillis: Long = SEND_WAIT_TIMEOUT_MILLIS,
    ) {
        withTimeoutOrNull(timeoutMillis) { listMessages(sessionId) }
            ?: Log.w(TAG, "Sending without Codex history for $sessionId: the read took too long")
    }

    /** Marks [sessionId] as having no server-side history, e.g. a thread this process just created. */
    fun markEmpty(sessionId: String) {
        syncedSessions += sessionId
    }

    private suspend fun listMessagesLocked(sessionId: String): List<OpenCodeMessage> {
        val stored = messageStore.list(sessionId)
        if (isTurnInFlight(sessionId) || sessionId in syncedSessions) {
            return stored
        }
        val entries =
            try {
                // Bounded while the lock is held: an unanswered read would otherwise block every
                // later read of this transcript.
                val budget = if (stored.isEmpty()) fetchTimeoutMillis else minOf(fetchTimeoutMillis, 15_000L)
                withTimeoutOrNull(budget) { fetchEntries(sessionId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Could not backfill Codex history for $sessionId", error)
                return messageStore.list(sessionId)
            }
        if (entries == null) {
            Log.w(TAG, "Gave up reading Codex history for $sessionId")
            return messageStore.list(sessionId)
        }
        // Re-check after suspending: a live turn may have started or populated the store while the
        // RPC was in flight, in which case the live stream owns the transcript.
        val current = messageStore.list(sessionId)
        if (current != stored || isTurnInFlight(sessionId)) {
            return current
        }
        val replay = codexHistoryMessages(sessionId, entries.forReplay(stored))
        val recovered = recoverCodexMessages(stored, replay)
        if (!isTurnInFlight(sessionId) && messageStore.restoreIfUnchanged(sessionId, stored, recovered)) {
            syncedSessions += sessionId
        }
        return messageStore.list(sessionId)
    }

    fun forget(sessionId: String) {
        syncedSessions -= sessionId
    }

    private class HistoryWindow(
        val items: List<JsonObject>,
        val truncated: Boolean,
    ) {
        // A page cap can split a turn just before a steer. Without the earlier assistant item
        // the parser would give the post-steer reply the original bubble id. Never merge that
        // uncertain turn into a cache that already has it. Cold loads still show the full window.
        fun forReplay(stored: List<OpenCodeMessage>): List<JsonObject> {
            if (!truncated || stored.isEmpty()) return items
            val boundary = items.firstOrNull()?.string(CODEX_TURN_ID_KEY) ?: return items
            val id = "codex-turn-$boundary"
            val cached = stored.any { it.info.id == id || it.info.id.startsWith("$id-after-") }
            return if (cached) items.filterNot { it.string(CODEX_TURN_ID_KEY) == boundary } else items
        }
    }

    private suspend fun fetchEntries(sessionId: String): HistoryWindow =
        try {
            fetchAllEntries(sessionId)
        } catch (error: CodexJsonRpcClient.RpcError) {
            if (error.code != METHOD_NOT_FOUND) throw error
            readLegacyEntries(sessionId)
        }

    private suspend fun fetchAllEntries(sessionId: String): HistoryWindow {
        val newestFirst = mutableListOf<JsonObject>()
        var cursor: String? = null
        repeat(maxPages) {
            val response = fetchPage(codexThreadItemsListParams(sessionId, cursor = cursor, limit = pageSize))
            (response["data"] as? JsonArray)?.mapNotNullTo(newestFirst) { it as? JsonObject }
            val nextCursor = response.string("nextCursor")?.takeIf(String::isNotBlank)
            if (nextCursor == null || nextCursor == cursor) {
                return HistoryWindow(newestFirst.chronological(), nextCursor != null || newestFirst.size > maxEntries())
            }
            cursor = nextCursor
        }
        return HistoryWindow(newestFirst.chronological(), truncated = true)
    }

    /**
     * Reads a `legacy` thread whole: `thread/read` returns its turns chronologically, each with
     * `startedAt`/`completedAt` in Unix seconds and items that carry no timestamps of their own.
     * The item order inside a turn is preserved so a prompt still precedes the reply that shares
     * the turn's timestamps. Only the newest [maxEntries] survive, like the paged path.
     */
    private suspend fun readLegacyEntries(sessionId: String): HistoryWindow {
        val response =
            readThread(
                buildJsonObject {
                    put("threadId", JsonPrimitive(sessionId))
                    put("includeTurns", JsonPrimitive(true))
                },
            )
        val turns = (response["thread"] as? JsonObject)?.get("turns") as? JsonArray ?: return HistoryWindow(emptyList(), truncated = false)
        val entries = mutableListOf<JsonObject>()
        for (turnElement in turns) {
            val turn = turnElement as? JsonObject ?: continue
            val turnId = turn.string("id") ?: continue
            val items = turn["items"] as? JsonArray ?: continue
            val startedAtMs = turn.longOrNull("startedAt")?.times(1000)
            val completedAtMs = turn.longOrNull("completedAt")?.times(1000)
            for (itemElement in items) {
                val item = itemElement as? JsonObject ?: continue
                entries +=
                    buildJsonObject {
                        put(CODEX_TURN_ID_KEY, JsonPrimitive(turnId))
                        put("item", item)
                        startedAtMs?.let { put(STARTED_AT_MS_KEY, JsonPrimitive(it)) }
                        completedAtMs?.let { put("completedAtMs", JsonPrimitive(it)) }
                    }
            }
        }
        return HistoryWindow(entries.takeLast(maxEntries()), entries.size > maxEntries())
    }

    /** Newest-first pages reversed into chronological order, keeping only the newest [maxEntries]. */
    private fun List<JsonObject>.chronological(): List<JsonObject> = take(maxEntries()).asReversed()

    private fun maxEntries(): Int = maxPages * pageSize
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.longOrNull(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
