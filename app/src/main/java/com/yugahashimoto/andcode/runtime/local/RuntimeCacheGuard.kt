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
     * Empties `cache` under [runtimeDirectory], keeping the folder itself. Returns false, having
     * removed nothing, while an install is running. Links inside are removed, never followed.
     */
    fun clear(runtimeDirectory: File): Boolean =
        synchronized(lock) {
            if (installs > 0) return false
            File(runtimeDirectory, "cache").listFiles()?.forEach { deleteTreeWithoutFollowingLinks(it) }
            true
        }
}

/** Runs [block] on the IO dispatcher as an install that uses the download cache; see [RuntimeCacheGuard]. */
internal suspend fun <T> whileUsingRuntimeCache(block: suspend CoroutineScope.() -> T): T =
    RuntimeCacheGuard.whileInstalling { withContext(Dispatchers.IO, block) }
