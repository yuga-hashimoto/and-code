package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import com.yugahashimoto.andcode.BuildConfig
import java.io.File

/** Resolves the Android-native PRoot launcher and its guest loader binaries packaged as jniLibs. */
class EmbeddedCommandSuite(
    private val context: Context,
    private val runtimeDirectory: File,
    private val abi: String,
) {
    data class Paths(
        val home: File,
        val tmp: File,
        val nativeLibraryDirectory: File,
        val proot: File,
        val loader: File,
        val loader32: File? = null,
    ) {
        fun environment(): Map<String, String> =
            buildMap {
                put("HOME", home.absolutePath)
                put("TMPDIR", tmp.absolutePath)
                put("PATH", "/system/bin:/system/xbin")
                put("LD_LIBRARY_PATH", nativeLibraryDirectory.absolutePath)
                put("PROOT_LOADER", loader.absolutePath)
                loader32?.let { put("PROOT_LOADER_32", it.absolutePath) }
            }
    }

    fun ensureInstalled(): Paths =
        resolveInstalledPaths(
            nativeLibraryDirectory = File(context.applicationInfo.nativeLibraryDir),
            runtimeDirectory = runtimeDirectory,
            abi = abi,
            requireLoader32 = !BuildConfig.IS_PLAY_DISTRIBUTION,
        )

    companion object {
        const val PROOT_LIBRARY_NAME = "libopencode_android_proot.so"
        internal const val LOADER_LIBRARY_NAME = "libopencode_android_proot_loader.so"
        internal const val LOADER32_LIBRARY_NAME = "libopencode_android_proot_loader32.so"
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")

        internal fun resolveInstalledPaths(
            nativeLibraryDirectory: File,
            runtimeDirectory: File,
            abi: String,
            requireLoader32: Boolean = false,
        ): Paths {
            require(abi in SUPPORTED_ABIS) { "Unsupported Android ABI: $abi" }
            val stateRoot = File(runtimeDirectory, "command-suite").apply { mkdirs() }
            val home = File(stateRoot, "home").apply { mkdirs() }
            val tmp = File(stateRoot, "tmp").apply { mkdirs() }
            val proot = File(nativeLibraryDirectory, PROOT_LIBRARY_NAME)
            val loader = File(nativeLibraryDirectory, LOADER_LIBRARY_NAME)
            val loader32 =
                File(nativeLibraryDirectory, LOADER32_LIBRARY_NAME)
                    .takeIf { it.isFile && it.canExecute() }
            require(proot.isFile && proot.canExecute()) { "Embedded PRoot is unavailable for $abi" }
            require(loader.isFile && loader.canExecute()) { "Embedded PRoot loader is unavailable for $abi" }
            if (requireLoader32) {
                require(loader32 != null) { "Embedded PRoot 32-bit loader is unavailable for $abi" }
            }
            return Paths(home, tmp, nativeLibraryDirectory, proot, loader, loader32)
        }
    }
}
