package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

data class GradleAsset(
    val version: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
)

/**
 * The official Gradle distribution, pinned. Alpine's `gradle` package is not used because it pulls in `openjdk21`,
 * which does not start in this runtime (#980). The version is the one Alpine shipped.
 */
object GradleManifest {
    val asset =
        GradleAsset(
            version = "8.14.4",
            url = "https://services.gradle.org/distributions/gradle-8.14.4-bin.zip",
            sha256 = "f1771298a70f6db5a29daf62378c4e18a17fc33c9ba6b14362e0cdf40610380d",
            sizeBytes = 137_388_246L,
        )
}

/** Puts the pinned Gradle into the Alpine rootfs as `/opt/gradle-<version>`, with `/usr/local/bin/gradle` pointing at it. */
class GradleInstaller(
    private val runtimeDirectory: File,
    private val downloader: VerifiedRuntimeDownloader,
    private val asset: GradleAsset = GradleManifest.asset,
) {
    suspend fun installInto(rootfs: File) = unpackInto(rootfs, download())

    /** Fetches the verified distribution into the download cache. */
    suspend fun download(): File {
        val archive = File(runtimeDirectory, "cache/gradle-${asset.version}-bin.zip")
        if (archive.length() == asset.sizeBytes && runCatching { RuntimeArchive.verifySha256(archive, asset.sha256) }.isSuccess) {
            return archive
        }
        downloader.download(
            url = asset.url,
            destination = archive,
            expectedSha256 = asset.sha256,
            expectedSizeBytes = asset.sizeBytes,
            onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
        )
        return archive
    }

    /** Unpacks [archive] into [rootfs] and removes it, which is too large to keep. */
    fun unpackInto(
        rootfs: File,
        archive: File,
    ) {
        InstallDetailsTracker.clear()
        val folder = "gradle-${asset.version}"
        val opt = File(rootfs, "opt").apply { mkdirs() }
        val home = File(opt, folder)
        // Renamed into place only when complete, so an interrupted install never looks like a Gradle.
        val partial = File(opt, "$folder.partial")
        require(deleteTreeWithoutFollowingLinks(partial)) { "Unable to remove an unfinished Gradle" }
        try {
            archive.inputStream().use { RuntimeArchive.extractZip(it, partial) }
            val unpacked = File(partial, folder)
            val launcher = File(unpacked, "bin/gradle")
            require(launcher.isFile) { "Gradle archive did not contain $folder/bin/gradle" }
            require(launcher.setExecutable(true, false) || launcher.canExecute()) { "Unable to mark Gradle executable" }
            require(deleteTreeWithoutFollowingLinks(home)) { "Unable to replace the previous Gradle" }
            require(unpacked.renameTo(home)) { "Unable to move Gradle into place" }
        } finally {
            deleteTreeWithoutFollowingLinks(partial)
        }
        val link = File(rootfs, "usr/local/bin/gradle").apply { parentFile?.mkdirs() }.toPath()
        Files.deleteIfExists(link)
        // Relative, so it resolves both on the Android side and inside PRoot, where the rootfs is "/".
        Files.createSymbolicLink(link, Paths.get("../../../opt/$folder/bin/gradle"))
        archive.delete()
    }
}
