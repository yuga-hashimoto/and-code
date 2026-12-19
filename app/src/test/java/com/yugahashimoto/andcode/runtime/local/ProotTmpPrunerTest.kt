package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

class ProotTmpPrunerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val procRoot by lazy { temporaryFolder.newFolder("proc") }
    private val prootTmp by lazy { temporaryFolder.newFolder("proot-tmp") }

    private fun liveProcess(pid: Int) {
        File(procRoot, pid.toString()).mkdirs()
    }

    private fun entry(name: String): File =
        File(prootTmp, name).apply {
            mkdirs()
            File(this, "glue").writeText("x")
        }

    @Test
    fun `entries of dead proot processes go and those of live ones stay`() {
        liveProcess(4242)
        val live = entry("proot-4242-AbC123")
        val dead = entry("proot-1717-XyZ789")

        val deleted = ProotTmpPruner.prune(prootTmp, procRoot)

        assertEquals(1, deleted)
        assertTrue(live.exists())
        assertFalse(dead.exists())
    }

    @Test
    fun `entries not named by proot are left alone`() {
        val other = entry("something-else")
        val noPid = entry("proot-abc-123")

        assertEquals(0, ProotTmpPruner.prune(prootTmp, procRoot))
        assertTrue(other.exists())
        assertTrue(noPid.exists())
    }

    @Test
    fun `a dead entry that links elsewhere is removed without following the link`() {
        val outside =
            File(temporaryFolder.root, "keep/important.txt").apply {
                parentFile?.mkdirs()
                writeText("keep")
            }
        val link = File(prootTmp, "proot-999-link")
        Files.createSymbolicLink(link.toPath(), File(temporaryFolder.root, "keep").toPath())

        ProotTmpPruner.prune(prootTmp, procRoot)

        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(outside.exists())
    }

    @Test
    fun `a missing directory prunes nothing`() {
        assertEquals(0, ProotTmpPruner.prune(File(temporaryFolder.root, "absent"), procRoot))
    }
}
