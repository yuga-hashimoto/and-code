package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class OrphanedRootfsPrunerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun file(path: String): File =
        File(temporaryFolder.root, path).apply {
            parentFile?.mkdirs()
            writeText(path)
        }

    @Test
    fun `half-built environments go and the usable ones stay`() {
        val active = file("environment/rootfs/bin/a")
        val debian = file("environment/antigravity-rootfs/bin/b")
        file("environment/metadata.json")
        file("environment.staging/rootfs/d")
        file("environment.failed/rootfs/e")
        file("environment/antigravity-rootfs.new-123/bin/f")

        assertEquals(3, OrphanedRootfsPruner.prune(temporaryFolder.root))

        assertTrue(active.isFile && debian.isFile)
        assertFalse(File(temporaryFolder.root, "environment.staging").exists())
        assertFalse(File(temporaryFolder.root, "environment.failed").exists())
        assertFalse(File(temporaryFolder.root, "environment/antigravity-rootfs.new-123").exists())
    }

    @Test
    fun `the set-aside environment stays when no environment is in place`() {
        val failed = file("environment.failed/rootfs/e")

        assertEquals(0, OrphanedRootfsPruner.prune(temporaryFolder.root))

        assertTrue(failed.isFile)
    }

    @Test
    fun `a pending restore keeps its rollback and the set-aside environment`() {
        file("environment/metadata.json")
        val rollback = file("environment.rollback/rootfs/c")
        val failed = file("environment.failed/rootfs/e")

        assertEquals(0, OrphanedRootfsPruner.prune(temporaryFolder.root))

        assertTrue(rollback.isFile && failed.isFile)
    }

    @Test
    fun `nothing is removed while an install is running`() {
        val staged = file("environment.staging/rootfs/d")

        runBlocking {
            RuntimeCacheGuard.whileInstalling {
                assertEquals(0, OrphanedRootfsPruner.prune(temporaryFolder.root))
            }
        }

        assertTrue(staged.isFile)
    }

    @Test
    fun `a link in the staging folder is removed without following it`() {
        val outside = file("workspace/keep.txt")
        val staging = File(temporaryFolder.root, "environment.staging").apply { mkdirs() }
        Files.createSymbolicLink(File(staging, "link").toPath(), outside.parentFile!!.toPath())

        assertEquals(1, OrphanedRootfsPruner.prune(temporaryFolder.root))

        assertTrue(outside.isFile)
    }
}
