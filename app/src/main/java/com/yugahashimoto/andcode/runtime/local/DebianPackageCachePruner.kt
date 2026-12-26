package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Deletes what Debian package installs leave behind without any further use (issue #800).
 *
 * `cache/apt/archives` outlives the environment it was filled for. Rebuilding Debian without the
 * optional developer tools left 375 MB of their packages there on one phone, and `apt-get autoclean`
 * keeps those, because it only drops versions that no source offers any more.
 */
internal object DebianPackageCachePruner {
    private const val QUIET_MILLIS = 7L * 24 * 60 * 60 * 1000

    /**
     * Deletes cached packages the Debian environment under [runtimeDirectory] does not have, and apt's
     * caches of package lists that are gone. Returns how many files went. Does nothing while an
     * install is running.
     */
    fun prune(
        runtimeDirectory: File,
        now: Long = System.currentTimeMillis(),
    ): Int =
        RuntimeCacheGuard.whenIdle {
            val rootfs = File(runtimeDirectory, "environment/antigravity-rootfs")
            pruneArchives(File(runtimeDirectory, "cache/apt/archives"), rootfs, now) + pruneListCaches(rootfs)
        } ?: 0

    private fun pruneArchives(
        archives: File,
        rootfs: File,
        now: Long,
    ): Int {
        // An install that was interrupted continues from what it had downloaded, so a folder that
        // changed lately is left alone. The files' own dates are those of the Debian server.
        if (now - archives.lastModified() < QUIET_MILLIS) return 0
        val wanted = wantedPackages(File(rootfs, "var/lib/dpkg/status"))
        if (wanted.isEmpty()) return 0
        return archives.listFiles().orEmpty().count { file ->
            file.name.endsWith(".deb") && file.name.substringBefore('_') !in wanted && file.delete()
        }
    }

    /** `pkgcache.bin` and `srcpkgcache.bin` only speed up reading the lists they were built from. */
    private fun pruneListCaches(rootfs: File): Int {
        // Debian's slim image has apt keep them compressed, as `…_Packages.lz4`.
        val hasLists = File(rootfs, "var/lib/apt/lists").listFiles().orEmpty().any { "_Packages" in it.name }
        if (hasLists) return 0
        return File(rootfs, "var/cache/apt").listFiles().orEmpty().count { it.name.endsWith(".bin") && it.delete() }
    }

    /** Names of the packages dpkg has installed or is meant to have, on hold or not, from its [status] file. */
    private fun wantedPackages(status: File): Set<String> {
        if (!status.isFile) return emptySet()
        val wanted = mutableSetOf<String>()
        var name = ""
        status.forEachLine { line ->
            when {
                line.startsWith("Package: ") -> name = line.removePrefix("Package: ").trim()
                line.startsWith("Status: install ") || line.startsWith("Status: hold ") -> wanted += name
            }
        }
        return wanted
    }
}
