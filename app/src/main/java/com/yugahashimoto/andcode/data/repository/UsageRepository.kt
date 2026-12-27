package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.local.CodexModels
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeTarget
import com.yugahashimoto.andcode.runtime.local.RecordedTurnUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** What one assistant turn used, as the runtime recorded it. */
data class TurnUsage(
    /** Epoch ms the turn was created. */
    val time: Long,
    /** `provider/model`, or empty when the runtime did not say. */
    val model: String,
    val input: Long,
    val output: Long,
    val reasoning: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
    /** USD, or null when the runtime does not report cost. */
    val cost: Double?,
) {
    val tokens: Long get() = input + output + reasoning + cacheRead + cacheWrite
}

/**
 * One chat's turns. A chat whose runtime could not be reached has [unreadable] set and no turns; one
 * without recorded usage or with an unsupported agent has [untracked] set.
 */
data class ChatUsage(
    val ref: RuntimeSessionRef,
    val turns: List<TurnUsage>,
    val unreadable: Boolean = false,
    val untracked: Boolean = false,
)

/** Reading the chats in progress: what was read so far, and how many there are. */
data class UsageProgress(
    val chats: List<ChatUsage>,
    val read: Int,
    val total: Int,
) {
    val done: Boolean get() = read >= total
}

/**
 * Collects token use and cost across every chat for the usage page.
 *
 * The runtimes keep the messages, so each chat is read through its runtime a few at a time and the
 * page fills in as they arrive. Messages are read with [RuntimeTarget.listMessagesForScan], so the
 * page never makes a runtime fetch and keep a chat's whole history. Codex transcripts lack
 * token counts, so Codex chats read their local usage records instead.
 *
 * Chats on a non-remote runtime, and chats whose runtime is not registered, share one pool of
 * [parallelism] permits: reading them means reading this device, and that pool is never widened.
 * Each remote runtime gets its own pool of [parallelism] permits, so a remote server that does not
 * answer holds only itself up and cannot stall the on-device chats or another remote runtime.
 *
 * Only a remote server's chats are cached: reading them is a network call, and a remote chat's
 * `updated` time moves with every message, so a cached copy is reused only while it is current. A
 * local agent's messages are cheap to read again, and Claude Code's `updated` time does not move
 * with a turn, so they are read fresh each time.
 */
class UsageRepository(
    private val targets: () -> List<RuntimeTarget>,
    private val parallelism: Int = DEFAULT_PARALLELISM,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class CachedChat(
        val updated: Long,
        val turns: List<TurnUsage>,
    )

    private val cache = LinkedHashMap<String, CachedChat>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    fun collect(chats: List<RuntimeSessionRef>): Flow<UsageProgress> =
        channelFlow {
            if (chats.isEmpty()) {
                send(UsageProgress(emptyList(), 0, 0))
                return@channelFlow
            }
            val byId = targets().associateBy { it.id }
            // On-device reads, and chats whose runtime is unknown, all bound each other with one
            // pool. A remote runtime gets its own, so a server that never answers cannot take a
            // local chat's permit while it waits on the network.
            val localPermits = Semaphore(parallelism)
            val remotePermits =
                chats
                    .mapNotNull { ref -> byId[ref.runtimeId]?.takeIf { it.type == RuntimeType.REMOTE }?.id }
                    .distinct()
                    .associateWith { Semaphore(parallelism) }
            val read = mutableListOf<ChatUsage>()
            // Tallying and sending happen together under one lock, so progress goes out in order
            // and the last value sent holds every chat.
            val tally = Mutex()
            send(UsageProgress(emptyList(), 0, chats.size))
            chats.forEach { ref ->
                val target = byId[ref.runtimeId]
                val permits = if (target?.type == RuntimeType.REMOTE) remotePermits.getValue(target.id) else localPermits
                launch {
                    val usage = permits.withPermit { usageOf(ref, target) }
                    tally.withLock {
                        read += usage
                        send(UsageProgress(read.toList(), read.size, chats.size))
                    }
                }
            }
        }

    private suspend fun usageOf(
        ref: RuntimeSessionRef,
        target: RuntimeTarget?,
    ): ChatUsage {
        if (ref.agent == LocalAgent.CODEX) return codexUsage(ref, target as? CodexTarget)
        // Reading a whole transcript off disk to find no counts in it would be wasted work.
        if (ref.agent in UNTRACKED_AGENTS) return ChatUsage(ref, emptyList(), untracked = true)
        target ?: return ChatUsage(ref, emptyList(), unreadable = true)
        val cached = target.type == RuntimeType.REMOTE
        val key = "${ref.runtimeId}/${ref.session.id}"
        val updated = ref.session.time.updated ?: ref.session.time.created
        if (cached) synchronized(cache) { cache[key] }?.takeIf { it.updated == updated }?.let { return ChatUsage(ref, it.turns) }
        // Off the main thread: a local agent reads its message store from disk here.
        // Nothing held yet (a chat never opened) reads as no turns; a failed read as unreadable.
        val messages: List<OpenCodeMessage> =
            withContext(ioDispatcher) {
                try {
                    target.listMessagesForScan(ref.session.id).orEmpty()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    null
                }
            } ?: return ChatUsage(ref, emptyList(), unreadable = true)
        // A local OpenCode chat keeps what each turn used apart from its transcript, which a compaction cuts.
        val recorded = (target as? LocalRuntimeTarget)?.recordedUsage(ref.session.id)
        val turns = recorded?.let { withRecordedUsage(messages, it) } ?: turnsOf(messages)
        if (cached) {
            synchronized(cache) {
                cache[key] = CachedChat(updated, turns)
                while (cache.size > MAX_CACHED_CHATS) cache.remove(cache.keys.first())
            }
        }
        return ChatUsage(ref, turns)
    }

    // Codex transcript snapshots omit usage. Never backfill a chat just to build the report.
    private suspend fun codexUsage(
        ref: RuntimeSessionRef,
        target: CodexTarget?,
    ): ChatUsage {
        if (target == null) return ChatUsage(ref, emptyList(), unreadable = true)
        return try {
            val turns =
                target.recordedUsage(ref.session.id).map { row ->
                    TurnUsage(
                        time = row.time,
                        model = row.model?.let { "${CodexModels.PROVIDER_ID}/$it" }.orEmpty(),
                        input = row.tokens.input,
                        output = row.tokens.output,
                        reasoning = row.tokens.reasoning,
                        cacheRead = row.tokens.cache?.read ?: 0L,
                        cacheWrite = row.tokens.cache?.write ?: 0L,
                        cost = null,
                    )
                }
            ChatUsage(ref, turns, untracked = turns.isEmpty())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ChatUsage(ref, emptyList(), unreadable = true)
        }
    }

    companion object {
        private const val DEFAULT_PARALLELISM = 4
        private const val MAX_CACHED_CHATS = 1_000
        private const val INITIAL_CAPACITY = 64
        private const val LOAD_FACTOR = 0.75f

        /** Agents whose turns carry no token counts or cost yet, so their chats cannot be counted. */
        val UNTRACKED_AGENTS = setOf(LocalAgent.ANTIGRAVITY)

        /**
         * The chat's turns from its recorded usage, which outlasts a compaction and a history replay, and from
         * the transcript for the replies with no record, such as those from before the record was kept.
         */
        internal fun withRecordedUsage(
            messages: List<OpenCodeMessage>,
            recorded: Map<String, RecordedTurnUsage>,
        ): List<TurnUsage> =
            turnsOf(messages.filterNot { it.info.id in recorded }) +
                recorded.values.map { row ->
                    TurnUsage(
                        time = row.time,
                        model = row.model.orEmpty(),
                        input = row.tokens.input,
                        output = row.tokens.output,
                        reasoning = row.tokens.reasoning,
                        cacheRead = row.tokens.cache?.read ?: 0L,
                        cacheWrite = row.tokens.cache?.write ?: 0L,
                        cost = null,
                    )
                }.filter { it.tokens > 0 }

        /** The assistant turns that reported tokens or a cost; the user's own messages use nothing. */
        internal fun turnsOf(messages: List<OpenCodeMessage>): List<TurnUsage> =
            messages
                .filterNot { it.info.role.equals("user", ignoreCase = true) }
                // Without a creation time a turn cannot be put on a day.
                .filter { it.info.time.created > 0 }
                .map { message ->
                    val info = message.info
                    val tokens = info.tokens
                    TurnUsage(
                        time = info.time.created,
                        model = info.effectiveModel?.takeIf { it.providerId.isNotEmpty() }?.let { "${it.providerId}/${it.modelId}" }.orEmpty(),
                        input = tokens?.input ?: 0,
                        output = tokens?.output ?: 0,
                        reasoning = tokens?.reasoning ?: 0,
                        cacheRead = tokens?.cache?.read ?: 0,
                        cacheWrite = tokens?.cache?.write ?: 0,
                        cost = info.cost,
                    )
                }
                // A turn stopped before it used anything, or still starting, is not a turn of use.
                .filter { it.tokens > 0 || (it.cost ?: 0.0) > 0.0 }
    }
}
