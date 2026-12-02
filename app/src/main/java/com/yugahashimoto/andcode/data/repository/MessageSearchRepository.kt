package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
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

/** One chat that matched a search, with a line of context around its first match. */
data class MessageSearchHit(
    val ref: RuntimeSessionRef,
    /** True when the chat was found by its title rather than (or as well as) its messages. */
    val titleMatch: Boolean,
    /** How many messages contain the query. */
    val messageMatches: Int,
    /** The first matching message, cut to a short window around the match; empty for a title-only hit. */
    val snippet: String,
    /** Where the match sits in [snippet], for highlighting; -1 when [snippet] is empty. */
    val snippetMatchStart: Int,
)

/** A search in progress: the hits so far and how many of the chats have been read. */
data class MessageSearchProgress(
    val hits: List<MessageSearchHit>,
    val searched: Int,
    val total: Int,
) {
    val done: Boolean get() = searched >= total
}

/**
 * Searches the text of every chat's messages, not just titles. The query is matched as one phrase,
 * case-insensitively.
 *
 * The runtimes keep the messages (the local agents in memory or on disk, OpenCode behind its
 * server), so there is no index to query: each chat's messages are read through its runtime, a few
 * chats at a time, and results stream in as chats are read. On-device runtimes, and chats whose
 * runtime is unknown, share one pool of reads; each remote runtime has a pool of its own, so a
 * server that stops answering delays only its own chats and not the cheap on-device reads.
 *
 * Messages are read with [RuntimeTarget.listMessagesForScan], so a search never makes a runtime
 * fetch and keep a chat's whole history (Codex holds only the chats already opened; the rest are
 * found by title). Only a remote server's chats are cached: reading them is a network call, and a
 * remote chat's `updated` time moves with every message, so a cached copy is reused only while it
 * is current. A local agent's messages are cheap to read again and its `updated` time does not
 * always move with a turn, so they are read fresh each time.
 */
class MessageSearchRepository(
    private val targets: () -> List<RuntimeTarget>,
    private val parallelism: Int = DEFAULT_PARALLELISM,
    private val maxCachedChats: Int = MAX_CACHED_CHATS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Where matching and ranking run, so a long history is not searched on the main thread. */
    private val matchDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private data class CachedChat(
        val updated: Long,
        val texts: List<String>,
    )

    /** Most recently read chats last; trimmed to [maxCachedChats] so a long history cannot grow it without bound. */
    private val cache = LinkedHashMap<String, CachedChat>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /** Searches [chats] for [query]; emits progress after each chat is read. A blank query finds nothing. */
    fun search(
        query: String,
        chats: List<RuntimeSessionRef>,
    ): Flow<MessageSearchProgress> =
        channelFlow {
            val needle = query.trim()
            if (needle.isEmpty() || chats.isEmpty()) {
                send(MessageSearchProgress(emptyList(), 0, 0))
                return@channelFlow
            }
            val byId = targets().associateBy { it.id }
            // On-device chats (and chats whose runtime is unknown) share one pool, so long local
            // transcripts are still read a few at a time. Each remote runtime gets its own pool, so
            // a silent server holds only its own permits and cannot stall the other runtimes.
            val sharedPermits = Semaphore(parallelism)
            val remotePermits =
                byId.values
                    .filter { it.type == RuntimeType.REMOTE }
                    .associate { it.id to Semaphore(parallelism) }
            val hits = mutableListOf<MessageSearchHit>()
            var searched = 0
            // Tallying and sending happen together under one lock, so progress goes out in order
            // and the last value sent is the complete result.
            val tally = Mutex()
            send(MessageSearchProgress(emptyList(), 0, chats.size))
            chats.forEach { ref ->
                val permits = remotePermits[ref.runtimeId] ?: sharedPermits
                launch {
                    val texts = permits.withPermit { textsOf(ref, byId[ref.runtimeId]) }
                    val hit = withContext(matchDispatcher) { match(ref, texts, needle) }
                    tally.withLock {
                        searched++
                        if (hit != null) hits += hit
                        val ranked = withContext(matchDispatcher) { rank(hits, chats) }
                        send(MessageSearchProgress(ranked, searched, chats.size))
                    }
                }
            }
        }

    /** Forgets a chat's cached text, e.g. after it was deleted. */
    fun forget(sessionId: String) {
        synchronized(cache) { cache.keys.removeAll { it.endsWith("/$sessionId") } }
    }

    private suspend fun textsOf(
        ref: RuntimeSessionRef,
        target: RuntimeTarget?,
    ): List<String> {
        // An unreachable runtime is just left out of the results.
        target ?: return emptyList()
        val cached = target.type == RuntimeType.REMOTE
        val key = "${ref.runtimeId}/${ref.session.id}"
        val updated = ref.session.time.updated ?: ref.session.time.created
        if (cached) synchronized(cache) { cache[key] }?.takeIf { it.updated == updated }?.let { return it.texts }
        // Null when the runtime holds nothing for the chat yet, or it cannot be read: the chat can
        // still be found by its title, and is looked at again next time.
        val messages = withContext(ioDispatcher) { readForScan(target, ref.session.id) } ?: return emptyList()
        val texts = messages.map(OpenCodeMessage::text).filter { it.isNotBlank() }
        if (cached) {
            synchronized(cache) {
                cache[key] = CachedChat(updated, texts)
                while (cache.size > maxCachedChats) cache.remove(cache.keys.first())
            }
        }
        return texts
    }

    private suspend fun readForScan(
        target: RuntimeTarget,
        sessionId: String,
    ): List<OpenCodeMessage>? =
        try {
            target.listMessagesForScan(sessionId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }

    companion object {
        private const val DEFAULT_PARALLELISM = 4
        private const val MAX_CACHED_CHATS = 200
        private const val INITIAL_CAPACITY = 64
        private const val LOAD_FACTOR = 0.75f
        private const val SNIPPET_RADIUS = 48
        private val WHITESPACE = Regex("\\s+")

        internal fun match(
            ref: RuntimeSessionRef,
            texts: List<String>,
            needle: String,
        ): MessageSearchHit? {
            val titleMatch = ref.session.title.contains(needle, ignoreCase = true)
            val matching = texts.filter { it.contains(needle, ignoreCase = true) }
            if (!titleMatch && matching.isEmpty()) return null
            val first = matching.firstOrNull()
            val (snippet, start) = first?.let { snippet(it, needle) } ?: ("" to -1)
            return MessageSearchHit(ref, titleMatch, matching.size, snippet, start)
        }

        /**
         * A short window of [text] around the first match of [needle], whitespace collapsed, with
         * an ellipsis where it was cut, and where the match starts within it.
         */
        internal fun snippet(
            text: String,
            needle: String,
            radius: Int = SNIPPET_RADIUS,
        ): Pair<String, Int> {
            val flat = text.replace(WHITESPACE, " ").trim()
            val at = flat.indexOf(needle, ignoreCase = true)
            if (at < 0) return flat.take(radius * 2) to -1
            val from = (at - radius).coerceAtLeast(0)
            val to = (at + needle.length + radius).coerceAtMost(flat.length)
            val prefix = if (from > 0) "…" else ""
            val suffix = if (to < flat.length) "…" else ""
            return prefix + flat.substring(from, to) + suffix to (at - from + prefix.length)
        }

        /** Title matches first, then by how many messages matched, then in the chats' own (newest first) order. */
        private fun rank(
            hits: List<MessageSearchHit>,
            chats: List<RuntimeSessionRef>,
        ): List<MessageSearchHit> {
            val order = chats.withIndex().associate { (index, ref) -> "${ref.runtimeId}/${ref.session.id}" to index }
            return hits.sortedWith(
                compareByDescending<MessageSearchHit> { it.titleMatch }
                    .thenByDescending { it.messageMatches }
                    .thenBy { order["${it.ref.runtimeId}/${it.ref.session.id}"] ?: Int.MAX_VALUE },
            )
        }
    }
}
