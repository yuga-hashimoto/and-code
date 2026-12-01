package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * On-disk cache of the last fetched Claude Code model list, kept alongside
 * `claude-resolved-models.json` so the model picker never blocks on spawning the CLI.
 *
 * [credentialsModifiedAtMillis] is the state of the guest credentials file when the fetch that
 * produced this list started; null means the file did not exist. A list fetched while one account
 * was signed in must not outlive a sign-in or sign-out, which is exactly what comparing this stamp
 * detects.
 */
@Serializable
internal data class ClaudeModelCatalogSnapshot(
    val fetchedAtMillis: Long,
    val models: List<ClaudeModelInfo>,
    /** Null means no credentials file; see [ClaudeModelCatalog.UNKNOWN_CREDENTIALS] for old caches. */
    val credentialsModifiedAtMillis: Long? = ClaudeModelCatalog.UNKNOWN_CREDENTIALS,
)

/**
 * Caches Claude Code's model list and schedules the background `initialize` fetch that refreshes it.
 *
 * The fetch and the credentials stamp are injected so tests can drive both without a real process.
 * The stamp is read on the caller's thread when freshness is checked, so it has to stay a cheap file
 * check: asking for the installed runtime there could block for minutes behind an install.
 *
 * Scheduling is deliberately small: at most one fetch runs, a forced request that arrives during
 * one coalesces into exactly one follow-up, and a non-forced request during one is dropped. The
 * running/finished transition happens under the same monitor as [refresh], so a forced request
 * cannot fall into the gap between a fetch completing and its job clearing.
 */
internal class ClaudeModelCatalog(
    private val file: File,
    private val json: Json,
    private val scope: CoroutineScope,
    private val fetch: suspend () -> List<ClaudeModelInfo>?,
    private val credentialsStamp: () -> Long?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {
    @Volatile
    private var snapshot: ClaudeModelCatalogSnapshot? = loadFromDisk()

    private val mutableModels = MutableStateFlow(snapshot?.models.orEmpty())

    /** The cached list, or an empty list before the first successful fetch. */
    val models: StateFlow<List<ClaudeModelInfo>> = mutableModels.asStateFlow()

    /** Guards [snapshot], [running], [pendingForce], [lastFailureAtMillis] and [generation]. */
    private val lock = Any()

    private var running = false
    private var pendingForce = false
    private var lastFailureAtMillis = 0L

    /**
     * Bumped when the cache is dropped (sign-out). A fetch that started under an older generation
     * may still be blocked in the CLI, so its result is discarded rather than resurrecting the list.
     */
    private var generation = 0L

    /** Refreshes the cache in the background when it is missing, stale or [force] is set. */
    fun refresh(force: Boolean = false) {
        synchronized(lock) {
            if (!force) {
                if (isFreshLocked()) return
                if (lastFailureAtMillis != 0L && clock() - lastFailureAtMillis < FAILURE_COOLDOWN_MILLIS) return
            }
            if (running) {
                // A forced request is the only one worth replaying; several coalesce into one.
                if (force) pendingForce = true
                return
            }
            startLocked()
        }
    }

    /**
     * Drops the cached list both in memory and on disk, and invalidates any fetch already running.
     *
     * Used on sign-out so the picker falls back to the stable aliases immediately. A fetch that was
     * already running when this was called finishes normally but cannot save its old account's list.
     */
    fun clear() {
        synchronized(lock) {
            generation += 1
            pendingForce = false
            lastFailureAtMillis = 0L
            snapshot = null
            mutableModels.value = emptyList()
            runCatching { file.delete() }
        }
    }

    internal fun isFresh(): Boolean = synchronized(lock) { isFreshLocked() }

    private fun isFreshLocked(): Boolean {
        val current = snapshot ?: return false
        if (current.models.isEmpty()) return false
        val age = clock() - current.fetchedAtMillis
        if (age !in 0 until ttlMillis) return false
        return current.credentialsModifiedAtMillis == credentialsStamp()
    }

    private fun startLocked() {
        running = true
        val token = generation
        // LAZY so [running] and the job are in place before the body can run to completion.
        scope
            .launch(start = CoroutineStart.LAZY) { runFetch(token) }
            .start()
    }

    private suspend fun runFetch(token: Long) {
        try {
            // Captured before the CLI starts: a sign-in that lands mid-fetch leaves the saved list
            // stamped with the old credentials, so the next freshness check throws it away.
            val stamp = credentialsStamp()
            val fetched =
                try {
                    fetch()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
            synchronized(lock) {
                if (token == generation) {
                    if (fetched.isNullOrEmpty()) {
                        lastFailureAtMillis = clock()
                    } else {
                        saveLocked(fetched, stamp)
                    }
                }
            }
        } finally {
            synchronized(lock) {
                running = false
                if (pendingForce) {
                    pendingForce = false
                    startLocked()
                }
            }
        }
    }

    private fun saveLocked(
        models: List<ClaudeModelInfo>,
        stamp: Long?,
    ) {
        val updated =
            ClaudeModelCatalogSnapshot(
                fetchedAtMillis = clock(),
                models = models,
                credentialsModifiedAtMillis = stamp,
            )
        snapshot = updated
        mutableModels.value = models
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(ClaudeModelCatalogSnapshot.serializer(), updated))
        }
    }

    private fun loadFromDisk(): ClaudeModelCatalogSnapshot? =
        runCatching {
            if (!file.isFile) return null
            json.decodeFromString(ClaudeModelCatalogSnapshot.serializer(), file.readText())
                .takeIf { it.models.isNotEmpty() }
        }.getOrNull()

    companion object {
        /** Fresh enough to pick up new releases without spawning PRoot on every picker tap. */
        const val DEFAULT_TTL_MILLIS = 6L * 60L * 60L * 1000L

        /** How long a failed non-forced fetch waits before it is tried again. */
        const val FAILURE_COOLDOWN_MILLIS = 60_000L

        /** The cache predates credential tracking, so it cannot be proven fresh. */
        const val UNKNOWN_CREDENTIALS = Long.MIN_VALUE
    }
}
