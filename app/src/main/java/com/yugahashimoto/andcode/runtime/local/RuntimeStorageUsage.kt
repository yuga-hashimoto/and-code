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
            val alpine = size("environment/rootfs")
            val debian = size("environment/antigravity-rootfs")
            val halfExtracted =
                File(runtimeDirectory, "environment")
                    .list()
                    .orEmpty()
                    .filter { ".new-" in it }
                    .map { "environment/$it" }
            val leftover =
                size(
                    "environment.rollback",
                    "environment.staging",
                    "environment.failed",
                    *halfExtracted.toTypedArray(),
                )
            return RuntimeStorageUsage(
                environment = size("environment", "environment.rollback", "environment.staging", "environment.failed"),
                alpine = alpine,
                debian = debian,
                leftover = leftover,
                workspace = size("workspace"),
                cache = size("cache"),
                logs = size("logs"),
                temp = size("proot-tmp", "tmp"),
            )
        }
    }
}
