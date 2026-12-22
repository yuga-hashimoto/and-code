package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RuntimeStorageUsageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun write(
        path: String,
        bytes: Int,
    ) {
        File(temporaryFolder.root, path).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(bytes))
        }
    }

    @Test
    fun `each runtime folder is measured on its own`() {
        write("environment/rootfs/usr/bin/tool", 300)
        write("environment.rollback/rootfs/old", 50)
        write("workspace/app/Main.kt", 20)
        write("cache/alpine.tar.gz", 1_000)
        write("logs/claude-stderr.log", 7)
        write("proot-tmp/proot-1-abc/glue", 3)
        write("tmp/codex.tar.gz", 40)

        val usage = RuntimeStorageUsage.measure(temporaryFolder.root)

        assertEquals(
            RuntimeStorageUsage(environment = 350, workspace = 20, cache = 1_000, logs = 7, temp = 43, alpine = 300, leftover = 50),
            usage,
        )
    }

    @Test
    fun `the environment total is broken down by system and leftovers`() {
        write("environment/rootfs/bin/a", 100)
        write("environment/antigravity-rootfs/bin/b", 200)
        write("environment/antigravity-rootfs.new-1/bin/c", 30)
        write("environment.staging/rootfs/d", 4)
        write("environment.failed/rootfs/e", 5)

        val usage = RuntimeStorageUsage.measure(temporaryFolder.root)

        assertEquals(339L, usage.environment)
        assertEquals(100L, usage.alpine)
        assertEquals(200L, usage.debian)
        assertEquals(39L, usage.leftover)
    }

    @Test
    fun `links are not followed and missing folders count as zero`() {
        write("outside/big.bin", 5_000)
        val rootfs = File(temporaryFolder.root, "environment/rootfs").apply { mkdirs() }
        Files.createSymbolicLink(File(rootfs, "host").toPath(), File(temporaryFolder.root, "outside").toPath())

        val usage = RuntimeStorageUsage.measure(temporaryFolder.root)

        assertEquals(0L, usage.environment)
        assertEquals(0L, usage.cache)
        assertEquals(RuntimeStorageUsage(0, 0, 0, 0, 0), RuntimeStorageUsage.measure(File(temporaryFolder.root, "absent")))
    }
}
