package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Removes what dead proot processes left in `runtime/proot-tmp` (issue #800).
 *
 * Every sandboxed command runs proot with `PROOT_TMP_DIR` pointing there, and proot keeps its
 * scratch entries under names of the form `proot-<pid>-<random>`. It removes them on a clean exit,
 * but a process that is killed (the app swiped away, a timeout) leaves them behind for good.
 *
 * Only entries whose owning process no longer exists are deleted, so a running guest is never
 * touched; names in any other form are left alone. Symbolic links are never followed.
 */
internal object ProotTmpPruner {
    private val prootEntryName = Regex("""^proot-(\d+)-""")

    /** Deletes the entries of dead proot processes from [prootTmp]; returns how many went. */
    fun prune(
        prootTmp: File,
        procRoot: File = File("/proc"),
    ): Int =
        prootTmp.listFiles().orEmpty().count { entry ->
            val pid = prootEntryName.find(entry.name)?.groupValues?.get(1) ?: return@count false
            !File(procRoot, pid).exists() && deleteTreeWithoutFollowingLinks(entry)
        }
}
