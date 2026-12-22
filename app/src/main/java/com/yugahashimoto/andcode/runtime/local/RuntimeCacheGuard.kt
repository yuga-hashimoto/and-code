package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Keeps "Clear download cache" (issue #800) away from an install that is using `runtime/cache`.
 *
 * Every install that downloads into or reads from the cache runs inside [whileInstalling]. [clear]
 * refuses while one is running, and an install that starts during a clear waits until it is done,
 * so neither side ever sees a half-deleted archive.
 */
internal object RuntimeCacheGuard {
    enum class ClearResult {
        CLEARED,

        /** An install was using the cache, so nothing was removed. */
        BUSY,

        /** Some entries could not be removed. */
        INCOMPLETE,
    }

    private val lock = Any()
    private var installs = 0

    suspend fun <T> whileInstalling(block: suspend () -> T): T {
        synchronized(lock) { installs++ }
        try {
            return block()
        } finally {
            synchronized(lock) { installs-- }
        }
    }

    /**
     * Runs [block] only while no install is running, and returns null without running it
     * otherwise. An install that starts meanwhile waits for [block] to finish.
     */
    fun <T> whenIdle(block: () -> T): T? = synchronized(lock) { if (installs > 0) null else block() }

    /**
     * Empties `cache` under [runtimeDirectory], keeping the folder itself, and removes nothing
     * while an install is running. Links inside are removed, never followed.
     */
    fun clear(runtimeDirectory: File): ClearResult =
        synchronized(lock) {
            if (installs > 0) return ClearResult.BUSY
            val entries = File(runtimeDirectory, "cache").listFiles().orEmpty()
            // Every entry is tried, so one that can't be removed doesn't keep the rest.
            val removedAll = entries.map { deleteTreeWithoutFollowingLinks(it) }.all { it }
            if (removedAll) ClearResult.CLEARED else ClearResult.INCOMPLETE
        }
}

/**
 * Runs [block] on the IO dispatcher as an install that uses the download cache; see
 * [RuntimeCacheGuard]. The guard is entered on the IO dispatcher too, so waiting for a clear to
 * finish never blocks the caller's thread, which may be the main one.
 */
internal suspend fun <T> whileUsingRuntimeCache(block: suspend CoroutineScope.() -> T): T =
    withContext(Dispatchers.IO) {
        val scope = this
        RuntimeCacheGuard.whileInstalling { scope.block() }
    }
