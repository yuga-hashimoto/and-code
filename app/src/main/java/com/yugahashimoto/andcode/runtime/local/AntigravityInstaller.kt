package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class AntigravityInstaller(
    private val runtimeDirectory: File,
    private val downloader: VerifiedRuntimeDownloader = VerifiedRuntimeDownloader(),
) {
    suspend fun install(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        onProgress: (Float) -> Unit = {},
        release: AntigravityRelease,
    ): String = installInto(runtime.rootfs, onProgress, release)

    /**
     * Downloads [release], verifies it and swaps the `agy` binary in place.
     *
     * The caller resolves which release that is — GitHub's latest with this build's pin as the
     * fallback ([resolveAntigravityRelease]) — so provisioning and updating share one code path and
     * can never disagree about what was installed. Returns the release version actually written,
     * which is what the version marker records.
     */
    suspend fun installInto(
        rootfs: File,
        onProgress: (Float) -> Unit = {},
        release: AntigravityRelease,
    ): String = RuntimeCacheGuard.whileInstalling { installIntoGuarded(rootfs, onProgress, release) }

    private suspend fun installIntoGuarded(
        rootfs: File,
        onProgress: (Float) -> Unit,
        release: AntigravityRelease,
    ): String =
        withContext(Dispatchers.IO) {
            require(runtimeDirectory.usableSpace >= AntigravityManifest.MIN_FREE_BYTES) {
                insufficientSpaceMessage(runtimeDirectory.usableSpace)
            }
            val asset = release.asset
            // Versioned cache name: a stale archive of a different release must never be mistaken
            // for this one (the SHA-256 check would catch it, but only after a wasted re-download).
            val cache = File(runtimeDirectory, "cache").apply { mkdirs() }
            val archive = File(cache, "agy-${release.version}-${asset.name}")
            downloader.download(
                asset.url,
                archive,
                asset.sha256,
                asset.sizeBytes,
                onProgress = { progress -> progress?.let { onProgress(it * 0.75f) } },
                onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
            )
            // Extraction writes no log; leaving the finished download's bytes up would read as a stall.
            InstallDetailsTracker.clear()
            val extraction = File(runtimeDirectory, "antigravity-extract-${System.nanoTime()}").apply { mkdirs() }
            try {
                archive.inputStream().use { RuntimeArchive.extractTarGz(it, extraction) }
                val source =
                    extraction.walkTopDown().firstOrNull { it.isFile && (it.name == AntigravityManifest.BINARY_NAME || it.name == "antigravity") }
                        ?: error("Official Antigravity archive did not contain an agy binary")
                val destination = File(rootfs, "usr/local/bin/agy")
                destination.parentFile?.mkdirs()
                val candidate = File(destination.parentFile, "agy.new-${System.nanoTime()}")
                val backup = File(destination.parentFile, "agy.rollback")
                runCatching {
                    source.copyTo(candidate, overwrite = true)
                    require(candidate.setExecutable(true, false) || candidate.canExecute()) { "Unable to mark agy executable" }
                    backup.delete()
                    if (destination.exists()) require(destination.renameTo(backup)) { "Unable to stage the previous agy binary" }
                    require(candidate.renameTo(destination)) { "Unable to activate the verified agy binary" }
                    backup.delete()
                }.onFailure { error ->
                    candidate.delete()
                    if (!destination.exists() && backup.exists()) backup.renameTo(destination)
                    throw error
                }
                // Written only once the swap succeeded, so the marker can never claim a version the
                // guest is not actually running.
                writeInstalledVersion(rootfs, release.version)
                onProgress(1f)
                archive.delete()
                release.version
            } finally {
                extraction.deleteRecursively()
            }
        }

    companion object {
        /** Derives the gate stated in the message from [AntigravityManifest.MIN_FREE_BYTES] so they cannot drift. */
        internal fun insufficientSpaceMessage(availableBytes: Long): String {
            val minimumMegabytes = AntigravityManifest.MIN_FREE_BYTES / (1024L * 1024L)
            return "Antigravity needs at least $minimumMegabytes MB free space (available $availableBytes bytes)"
        }

        /**
         * Records which release is in the guest, because the binary cannot be asked cheaply.
         *
         * `agy --version` boots the whole bundled language server before it prints anything — over a
         * minute on device — so the app reported [AntigravityManifest.VERSION] for any present
         * binary instead. That answer goes stale the moment the app ships a newer pin: the card
         * claimed the new version while the guest still ran the old one, and an update had no
         * before-and-after to report. The marker is what the installer actually wrote.
         */
        private const val VERSION_MARKER = "usr/local/share/and-code/antigravity-version"

        /**
         * Removes an `agy` binary and its version marker from [rootfs]: what an install that predates
         * the separate Antigravity environment put into the shared one.
         */
        internal fun uninstallFrom(rootfs: File) {
            File(rootfs, "usr/local/bin/agy").delete()
            File(rootfs, VERSION_MARKER).delete()
        }

        internal fun writeInstalledVersion(
            rootfs: File,
            version: String,
        ) {
            runCatching {
                File(rootfs, VERSION_MARKER).apply {
                    parentFile?.mkdirs()
                    writeText("$version\n")
                }
            }
        }

        /**
         * The recorded version, or null when this sandbox predates the marker.
         *
         * Callers treat null as "unknown", not as "out of date": a sandbox provisioned by an older
         * build is running whatever that build pinned, and guessing which release that was would be
         * inventing history.
         */
        fun installedVersion(rootfs: File): String? =
            runCatching { File(rootfs, VERSION_MARKER).readText().trim().takeIf(String::isNotEmpty) }.getOrNull()
    }
}
