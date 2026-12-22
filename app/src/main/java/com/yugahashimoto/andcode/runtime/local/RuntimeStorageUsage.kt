package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * How much of the app's private storage each part of the on-device runtime takes (issue #800).
 *
 * Those folders live where the user can't browse them, so without this a runtime that grew large
 * gave no hint of where the space went.
 */
internal data class RuntimeStorageUsage(
    /** The Linux environments (Alpine and, with Antigravity, Debian), including a pending swap. */
    val environment: Long,
    val workspace: Long,
    /** Install archives and package caches kept so a rebuild need not download them again. */
    val cache: Long,
    val logs: Long,
    /** proot's scratch folder and the agent installers' download folder. */
    val temp: Long,
    /** The parts of [environment]: the Alpine system, the Debian one, and anything set aside. */
    val alpine: Long = 0L,
    val debian: Long = 0L,
    val leftover: Long = 0L,
) {
    companion object {
        /**
         * Walks every runtime folder, so call it off the main thread. [checkActive] runs for each
         * entry and may throw to stop a walk nobody is waiting for any more.
         */
        fun measure(
            runtimeDirectory: File,
            checkActive: () -> Unit = {},
        ): RuntimeStorageUsage {
            // Symbolic links are neither followed nor counted; see recursiveFileBytes.
            fun size(vararg names: String): Long =
                names.sumOf { name ->
                    File(runtimeDirectory, name).takeIf { it.exists() }?.recursiveFileBytes(checkActive = checkActive) {} ?: 0L
                }
            // Each folder directly inside the active environment is walked once and summed, so the
            // breakdown doesn't double the time a large install takes to measure.
            val active =
                File(runtimeDirectory, "environment")
                    .list()
                    .orEmpty()
                    .associateWith { size("environment/$it") }
            val setAside = size("environment.rollback", "environment.staging", "environment.failed")
            return RuntimeStorageUsage(
                environment = active.values.sum() + setAside,
                alpine = active["rootfs"] ?: 0L,
                debian = active["antigravity-rootfs"] ?: 0L,
                leftover = setAside + active.filterKeys { ".new-" in it }.values.sum(),
                workspace = size("workspace"),
                cache = size("cache"),
                logs = size("logs"),
                temp = size("proot-tmp", "tmp"),
            )
        }
    }
}
