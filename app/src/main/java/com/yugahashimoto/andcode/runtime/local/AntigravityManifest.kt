package com.yugahashimoto.andcode.runtime.local

import java.io.File

data class AntigravityAsset(
    val name: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
)

/** Pinned official Google release metadata. The Termux fork is intentionally not an asset source. */
object AntigravityManifest {
    const val VERSION = "1.5.25"
    const val BINARY_NAME = "agy"

    // Extra disk use at the peak of an install or update is the ~100-110 MB archive + the ~300-320 MB
    // extracted binary + the same again for the `agy.new` copy, about 750 MB as of 1.5.25. Backing up
    // the previous binary is a rename inside the same directory and needs no new space. Install and
    // update fetch the newest release, which keeps growing, so 1 GB leaves room for a few more.
    const val MIN_FREE_BYTES = 1024L * 1024L * 1024L
    private const val BASE = "https://github.com/google-antigravity/antigravity-cli/releases/download/1.5.25/"

    val arm64 =
        AntigravityAsset(
            name = "agy_cli_linux_arm64.tar.gz",
            url = BASE + "agy_cli_linux_arm64.tar.gz",
            sha256 = "b0b2245872d8d1663d62567ecb8c58138c92597aca8ebaabcdfa30b03bfb9115",
            sizeBytes = 99_467_579L,
        )
    val x64 =
        AntigravityAsset(
            name = "agy_cli_linux_x64.tar.gz",
            url = BASE + "agy_cli_linux_x64.tar.gz",
            sha256 = "1b46028b579c9e14ddff352caa5d921a4e9c6bd81cdfa936ab4c48ec5c217210",
            sizeBytes = 108_905_425L,
        )

    fun assetFor(abi: String): AntigravityAsset =
        when (abi) {
            "arm64-v8a", "aarch64" -> arm64
            "x86_64", "amd64" -> x64
            else -> error("Antigravity official Linux release does not support ABI $abi")
        }

    fun verifyArchive(
        file: File,
        abi: String,
    ) {
        RuntimeArchive.verifySha256(file, assetFor(abi).sha256)
    }
}
