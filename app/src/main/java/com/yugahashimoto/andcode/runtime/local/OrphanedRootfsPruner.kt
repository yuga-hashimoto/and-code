package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Removes half-built Linux environments that a killed install left behind (issue #845).
 *
 * An install cleans these up itself when it fails, but not when Android kills the app partway, and
 * each can hold several gigabytes. `environment.rollback` is never touched: it is what
 * [recoverInterruptedRuntimeEnvironment] restores from.
 */
internal object OrphanedRootfsPruner {
    /**
     * Deletes the leftovers under [runtimeDirectory] and returns how many went. Does nothing while
     * an install is running, because these are then its working folders. Links are never followed.
     */
    fun prune(runtimeDirectory: File): Int =
        RuntimeCacheGuard.whenIdle {
            leftovers(runtimeDirectory).count { deleteTreeWithoutFollowingLinks(it) }
        } ?: 0

    private fun leftovers(runtimeDirectory: File): List<File> {
        val active = File(runtimeDirectory, "environment")
        val staging = File(runtimeDirectory, "environment.staging")
        // Set aside while restoring a rollback. It may be the only complete environment until the
        // restore has finished, and while a rollback remains the restore still owns this folder.
        val restoreFinished =
            File(active, "metadata.json").isFile && !File(runtimeDirectory, "environment.rollback").exists()
        val failed = File(runtimeDirectory, "environment.failed").takeIf { restoreFinished }
        val halfExtracted = active.listFiles().orEmpty().filter { ".new-" in it.name }
        return listOfNotNull(staging, failed).filter { it.exists() } + halfExtracted
    }
}
