package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.serialization.encodeToString
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** Upgrade just the executable; preserve user packages, sessions, workspace, and other agents. */
internal fun LocalRuntimeInstaller.migrateBundledOpenCode(
    runtime: LocalRuntimeInstaller.InstalledRuntime,
): LocalRuntimeInstaller.InstalledRuntime =
    accessCoordinator.write {
        val manifest = manifestReader.read()
        check(BuildConfig.FLAVOR == "play" && manifest.openCodeSource == LocalRuntimeManifest.BUNDLED_TLS_SOURCE)
        check(runtime.metadata.has(LocalAgent.OPEN_CODE)) { "OpenCode is not installed" }
        val architecture = manifest.architecture(abi)
        val digest = requireNotNull(architecture.openCodeExecutableSha256)
        val binary = File(runtime.rootfs.canonicalFile, "usr/local/bin/opencode")
        val binaryPath = binary.toPath()
        check(binary.parentFile?.canonicalFile == binary.parentFile) { "Invalid OpenCode executable directory" }
        if (!Files.isRegularFile(binaryPath, LinkOption.NOFOLLOW_LINKS) || RuntimeArchive.sha256(binary) != digest) {
            val staging = Files.createTempDirectory(binary.parentFile!!.toPath(), ".play-opencode-").toFile()
            try {
                val archive = File(staging, "opencode.tgz")
                BundledRuntimeArchive.copyVerified(
                    openAsset = { context.assets.open("play-runtime/$abi/opencode.tgz") },
                    destination = archive,
                    expectedSha256 = architecture.openCodeSha256,
                )
                val staged = extractOpenCode(archive, staging, staging)
                check(Files.isRegularFile(staged.toPath(), LinkOption.NOFOLLOW_LINKS))
                RuntimeArchive.verifySha256(staged, digest)
                Files.move(staged.toPath(), binaryPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                deleteTreeWithoutFollowingLinks(staging)
            }
        }
        check(binary.canExecute()) { "Bundled Play OpenCode executable is not runnable" }

        val metadata = runtime.metadata.copy(version = manifest.openCodeVersion)
        if (metadata != runtime.metadata) {
            val activeMetadata = File(runtime.rootfs.parentFile, METADATA_FILE)
            val activeTemporary = File(activeMetadata.parentFile, ".play-opencode-metadata")
            activeTemporary.writeText(json.encodeToString(metadata))
            try {
                replaceFileAtomically(activeTemporary, activeMetadata)
                replaceFileAtomically(activeMetadata, File(runtimeDirectory, METADATA_FILE))
            } finally {
                activeTemporary.delete()
            }
        }
        runtime.copy(metadata = metadata, openCode = binary)
    }

private const val METADATA_FILE = "metadata.json"
