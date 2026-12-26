package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EmbeddedCommandSuiteTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun environmentIncludesLoader32WhenPresent() {
        val env = samplePaths(loader32 = File(LOADER32_PATH)).environment()

        assertEquals(LOADER_PATH, env[ENV_PROOT_LOADER])
        assertEquals(LOADER32_PATH, env[ENV_PROOT_LOADER_32])
    }

    @Test
    fun environmentOmitsLoader32WhenAbsent() {
        val env = samplePaths(loader32 = null).environment()

        assertEquals(LOADER_PATH, env[ENV_PROOT_LOADER])
        assertFalse(env.containsKey(ENV_PROOT_LOADER_32))
    }

    @Test
    fun resolveInstalledPathsSucceedsWhenLoader32IsMissingAndOptional() {
        val nativeDir = createNativeDir(includeLoader32 = false)
        val runtimeDir = tempFolder.newFolder("runtime-no-loader32")

        val paths =
            EmbeddedCommandSuite.resolveInstalledPaths(
                nativeLibraryDirectory = nativeDir,
                runtimeDirectory = runtimeDir,
                abi = ABI_ARM64,
                requireLoader32 = false,
            )

        assertNull(paths.loader32)
        assertFalse(paths.environment().containsKey(ENV_PROOT_LOADER_32))
    }

    @Test
    fun resolveInstalledPathsFailsWhenLoader32IsMissingAndRequired() {
        val nativeDir = createNativeDir(includeLoader32 = false)
        val runtimeDir = tempFolder.newFolder("runtime-required-loader32")

        assertThrows(IllegalArgumentException::class.java) {
            EmbeddedCommandSuite.resolveInstalledPaths(
                nativeLibraryDirectory = nativeDir,
                runtimeDirectory = runtimeDir,
                abi = ABI_ARM64,
                requireLoader32 = true,
            )
        }
    }

    @Test
    fun resolveInstalledPathsIgnoresNonExecutableLoader32WhenOptional() {
        val nativeDir = createNativeDir(includeLoader32 = true, loader32Executable = false)
        val runtimeDir = tempFolder.newFolder("runtime-non-exec-loader32")

        val paths =
            EmbeddedCommandSuite.resolveInstalledPaths(
                nativeLibraryDirectory = nativeDir,
                runtimeDirectory = runtimeDir,
                abi = ABI_ARM64,
                requireLoader32 = false,
            )

        assertNull(paths.loader32)
    }

    @Test
    fun resolveInstalledPathsIncludesExecutableLoader32() {
        val nativeDir = createNativeDir(includeLoader32 = true, loader32Executable = true)
        val runtimeDir = tempFolder.newFolder("runtime-with-loader32")

        val paths =
            EmbeddedCommandSuite.resolveInstalledPaths(
                nativeLibraryDirectory = nativeDir,
                runtimeDirectory = runtimeDir,
                abi = ABI_ARM64,
                requireLoader32 = true,
            )

        val expected = File(nativeDir, EmbeddedCommandSuite.LOADER32_LIBRARY_NAME)
        assertEquals(expected, paths.loader32)
        assertEquals(expected.absolutePath, paths.environment()[ENV_PROOT_LOADER_32])
    }

    @Test
    fun resolveInstalledPathsFailsWhenRequiredLoaderIsMissing() {
        val nativeDir = tempFolder.newFolder("native-missing-loader")
        File(nativeDir, EmbeddedCommandSuite.PROOT_LIBRARY_NAME).apply {
            writeText("stub")
            setExecutable(true)
        }
        val runtimeDir = tempFolder.newFolder("runtime-missing-loader")

        assertThrows(IllegalArgumentException::class.java) {
            EmbeddedCommandSuite.resolveInstalledPaths(nativeDir, runtimeDir, ABI_ARM64)
        }
    }

    private fun createNativeDir(
        includeLoader32: Boolean,
        loader32Executable: Boolean = true,
    ): File {
        val nativeDir = tempFolder.newFolder()
        File(nativeDir, EmbeddedCommandSuite.PROOT_LIBRARY_NAME).apply {
            writeText("proot")
            setExecutable(true)
        }
        File(nativeDir, EmbeddedCommandSuite.LOADER_LIBRARY_NAME).apply {
            writeText("loader")
            setExecutable(true)
        }
        if (includeLoader32) {
            File(nativeDir, EmbeddedCommandSuite.LOADER32_LIBRARY_NAME).apply {
                writeText("loader32")
                setExecutable(loader32Executable)
            }
        }
        return nativeDir
    }

    @Test
    fun seccompIsTurnedOffOnlyWhereProotTripsOverIt() {
        assertTrue(EmbeddedCommandSuite.prootNeedsNoSeccomp(26, "5.10.0"))
        assertTrue(EmbeddedCommandSuite.prootNeedsNoSeccomp(27, "4.19.0"))
        assertTrue(EmbeddedCommandSuite.prootNeedsNoSeccomp(29, "4.4.78-perf+"))
        assertTrue(EmbeddedCommandSuite.prootNeedsNoSeccomp(29, "3.18.120"))
        assertFalse(EmbeddedCommandSuite.prootNeedsNoSeccomp(29, "4.9.186"))
        assertFalse(EmbeddedCommandSuite.prootNeedsNoSeccomp(33, "5.15.104-android13"))
        assertFalse(EmbeddedCommandSuite.prootNeedsNoSeccomp(33, null))
    }

    @Test
    fun environmentTurnsSeccompOffOnlyWhenAsked() {
        assertNull(samplePaths(loader32 = null).environment()["PROOT_NO_SECCOMP"])
        assertEquals("1", samplePaths(loader32 = null).copy(withoutSeccomp = true).environment()["PROOT_NO_SECCOMP"])
    }

    private fun samplePaths(loader32: File?) =
        EmbeddedCommandSuite.Paths(
            home = File(HOME_PATH),
            tmp = File(TMP_PATH),
            nativeLibraryDirectory = File(NATIVE_PATH),
            proot = File(PROOT_PATH),
            loader = File(LOADER_PATH),
            loader32 = loader32,
        )

    private companion object {
        private const val ABI_ARM64 = "arm64-v8a"
        private const val HOME_PATH = "/home"
        private const val TMP_PATH = "/tmp"
        private const val NATIVE_PATH = "/native"
        private const val PROOT_PATH = "/native/libopencode_android_proot.so"
        private const val LOADER_PATH = "/native/libopencode_android_proot_loader.so"
        private const val LOADER32_PATH = "/native/libopencode_android_proot_loader32.so"
        private const val ENV_PROOT_LOADER = "PROOT_LOADER"
        private const val ENV_PROOT_LOADER_32 = "PROOT_LOADER_32"
    }
}
