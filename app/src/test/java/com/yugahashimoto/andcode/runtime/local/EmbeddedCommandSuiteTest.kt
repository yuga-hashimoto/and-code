package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class EmbeddedCommandSuiteTest {
    @Test
    fun environmentIncludesLoader32WhenPresent() {
        val paths =
            EmbeddedCommandSuite.Paths(
                home = File("/home"),
                tmp = File("/tmp"),
                nativeLibraryDirectory = File("/native"),
                proot = File("/native/libopencode_android_proot.so"),
                loader = File("/native/libopencode_android_proot_loader.so"),
                loader32 = File("/native/libopencode_android_proot_loader32.so"),
            )

        val env = paths.environment()

        assertEquals("/native/libopencode_android_proot_loader.so", env["PROOT_LOADER"])
        assertEquals("/native/libopencode_android_proot_loader32.so", env["PROOT_LOADER_32"])
    }

    @Test
    fun environmentOmitsLoader32WhenAbsent() {
        val paths =
            EmbeddedCommandSuite.Paths(
                home = File("/home"),
                tmp = File("/tmp"),
                nativeLibraryDirectory = File("/native"),
                proot = File("/native/libopencode_android_proot.so"),
                loader = File("/native/libopencode_android_proot_loader.so"),
                loader32 = null,
            )

        val env = paths.environment()

        assertEquals("/native/libopencode_android_proot_loader.so", env["PROOT_LOADER"])
        assertFalse(env.containsKey("PROOT_LOADER_32"))
    }
}
