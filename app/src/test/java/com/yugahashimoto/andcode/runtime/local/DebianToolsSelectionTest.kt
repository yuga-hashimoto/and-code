package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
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

    @Test
    fun `reinstall preserves Alpine full without forcing full Debian tools`() {
        val options = reinstallInstallOptions(metadata(alpineFull = true, debianFull = false))
        assertTrue(options.installFullDevelopmentTools)
        assertFalse(options.installFullDebianDevelopmentTools)
        assertFalse(includeFullDebianDevelopmentTools(options.installFullDebianDevelopmentTools, null))
    }

    @Test
    fun `reinstall preserves both Alpine and Debian full flags when both are installed`() {
        val options = reinstallInstallOptions(metadata(alpineFull = true, debianFull = true))
        assertTrue(options.installFullDevelopmentTools)
        assertTrue(options.installFullDebianDevelopmentTools)
        assertTrue(includeFullDebianDevelopmentTools(options.installFullDebianDevelopmentTools, null))
    }

    @Test
    fun `reinstall defaults to minimal OpenCode when previous metadata is missing`() {
        val options = reinstallInstallOptions(null)
        assertEquals(setOf(LocalAgent.OPEN_CODE), options.agents)
        assertFalse(options.installFullDevelopmentTools)
        assertFalse(options.installFullDebianDevelopmentTools)
    }
}
