package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlayQemuFallbackTest {
    @Test
    fun `only Play x86 devices with 16 KB pages select QEMU`() {
        assertTrue(usePlayQemuFallback("play", "x86_64", 16384))
        assertFalse(usePlayQemuFallback("play", "x86_64", 4096))
        assertFalse(usePlayQemuFallback("play", "arm64-v8a", 16384))
        assertFalse(usePlayQemuFallback("github", "x86_64", 16384))
        assertFalse(usePlayQemuFallback("fdroid", "x86_64", 16384))
    }

    @Test
    fun `fallback commands and environment select packaged QEMU`() {
        val dir = File("/data/runtime")
        val qemu = File(dir, "libandqemu.so")
        val suite = EmbeddedCommandSuite.Paths(dir, dir, dir, File(dir, "proot"), dir, dir, qemu)
        val command = prootCommandPrefix(suite, File(dir, "rootfs"))
        assertEquals(listOf(File(dir, "proot").absolutePath, "-q", qemu.absolutePath, "-b", "/apex"), command.take(5))
        assertEquals("1", suite.environment()["PROOT_FORCE_FOREIGN_BINARY"])
        assertEquals("false", suite.environment()["BUN_JSC_useJIT"])
        assertEquals("0", suite.environment()["MIMALLOC_PURGE_HOLES"])
        assertEquals("false", suite.environment()["BUN_JSC_useConcurrentGC"])
    }

    @Test
    fun `normal launches do not set QEMU options`() {
        val dir = File("/data/runtime")
        val suite = EmbeddedCommandSuite.Paths(dir, dir, dir, File(dir, "proot"), dir, dir)
        assertFalse("-q" in prootCommandPrefix(suite, File(dir, "rootfs")))
        assertFalse(suite.environment().containsKey("PROOT_FORCE_FOREIGN_BINARY"))
        assertFalse(suite.environment().containsKey("BUN_JSC_useJIT"))
    }

    @Test
    fun `all agent launchers use the fallback when selected`() {
        val root = Files.createTempDirectory("qemu-launchers").toFile()
        try {
            val suite = EmbeddedCommandSuite.Paths(root, root, root, File(root, "proot"), root, root, File(root, "qemu"))
            val runtime =
                LocalRuntimeInstaller.InstalledRuntime(
                    metadata = LocalRuntimeMetadata(version = "test", port = 0, installedAt = 0),
                    commandSuite = suite,
                    rootfs = root,
                    openCode = null,
                )
            val expected = listOf(suite.proot.absolutePath, "-q", suite.qemu!!.absolutePath, "-b", "/apex")
            val commands =
                listOf(
                    prootCommandPrefix(suite, root),
                    CodexSandboxLauncher.command(runtime, root.absolutePath, emptyList()),
                    AntigravitySandboxLauncher.command(runtime, root.absolutePath, emptyList(), false),
                    ClaudeSandboxLauncher.command(runtime, File(root, "workspace"), "/root", emptyList(), false),
                )
            commands.forEach { assertEquals(expected, it.take(5)) }
        } finally {
            root.deleteRecursively()
        }
    }
}
