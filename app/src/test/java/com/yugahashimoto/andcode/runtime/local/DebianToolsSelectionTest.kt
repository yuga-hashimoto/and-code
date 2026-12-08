package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebianToolsSelectionTest {
    private fun metadata(
        alpineFull: Boolean,
        debianFull: Boolean,
    ) = LocalRuntimeMetadata(
        version = "",
        port = 0,
        installedAt = 0,
        runtimeVersion = "",
        abi = "arm64-v8a",
        fullDevelopmentToolsInstalled = alpineFull,
        fullDebianDevelopmentToolsInstalled = debianFull,
    )

    @Test
    fun `the Alpine full toolchain does not force the full Debian toolchain`() {
        assertFalse(includeFullDebianDevelopmentTools(false, metadata(alpineFull = true, debianFull = false)))
    }

    @Test
    fun `an existing full Debian rootfs is not shrunk by a reinstall`() {
        assertTrue(includeFullDebianDevelopmentTools(false, metadata(alpineFull = true, debianFull = true)))
    }

    @Test
    fun `an explicit request always installs the full Debian toolchain`() {
        assertTrue(includeFullDebianDevelopmentTools(true, null))
        assertTrue(includeFullDebianDevelopmentTools(true, metadata(alpineFull = false, debianFull = false)))
    }

    @Test
    fun `a fresh minimal install stays minimal`() {
        assertFalse(includeFullDebianDevelopmentTools(false, null))
    }
}
