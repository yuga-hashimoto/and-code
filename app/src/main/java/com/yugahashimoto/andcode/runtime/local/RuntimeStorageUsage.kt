package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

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
    /** proot's scratch folder. */
    val temp: Long,
) {
    companion object {
        /** Walks every runtime folder, so call it off the main thread. */
        fun measure(runtimeDirectory: File): RuntimeStorageUsage =
            RuntimeStorageUsage(
                environment =
                    listOf("environment", "environment.rollback", "environment.staging")
                        .sumOf { directorySize(File(runtimeDirectory, it)) },
                workspace = directorySize(File(runtimeDirectory, "workspace")),
                cache = directorySize(File(runtimeDirectory, "cache")),
                logs = directorySize(File(runtimeDirectory, "logs")),
                temp = directorySize(File(runtimeDirectory, "proot-tmp")),
            )
    }
}

/**
 * Total size of the regular files under [root], or 0 when it doesn't exist. Symbolic links are
 * counted as themselves and never followed, so a guest link to `/` can't inflate the total.
 */
internal fun directorySize(root: File): Long {
    if (!root.exists()) return 0L
    var total = 0L
    Files.walkFileTree(
        root.toPath(),
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                if (attrs.isRegularFile) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(
                file: Path,
                exc: IOException,
            ): FileVisitResult = FileVisitResult.CONTINUE
        },
    )
    return total
}
