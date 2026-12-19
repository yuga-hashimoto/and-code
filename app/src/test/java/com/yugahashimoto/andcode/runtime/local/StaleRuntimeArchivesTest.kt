package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StaleRuntimeArchivesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun cacheFile(name: String): File = File(temporaryFolder.root, name).apply { writeText(name) }

    @Test
    fun `archives for an older pin are deleted and the current ones stay`() {
        val currentAlpine = cacheFile("alpine-3.22.1-arm64-v8a.tar.gz")
        val oldAlpine = cacheFile("alpine-3.21.0-arm64-v8a.tar.gz")
        val currentOpenCode = cacheFile(openCodeArchiveName("1.19.6", "arm64-v8a"))
        val oldOpenCode = cacheFile(openCodeArchiveName("1.18.2", "arm64-v8a"))

        val deleted =
            pruneStaleRuntimeArchives(
                temporaryFolder.root,
                keep = setOf(currentAlpine.name, currentOpenCode.name),
            )

        assertEquals(2, deleted)
        assertTrue(currentAlpine.exists())
        assertTrue(currentOpenCode.exists())
        assertFalse(oldAlpine.exists())
        assertFalse(oldOpenCode.exists())
    }

    @Test
    fun `other cache entries are never touched`() {
        val debian = cacheFile("debian-bookworm-slim-arm64-v8a.tar.gz")
        val bsdutils = cacheFile("bsdutils-arm64-v8a.deb")
        val agy = cacheFile("agy-1.5.27-agy-linux-arm64.tar.gz")
        val update = cacheFile("opencode-update-1.20.0-arm64-v8a.tar.gz")
        val apk = File(temporaryFolder.root, "apk").apply { mkdirs() }

        val deleted = pruneStaleRuntimeArchives(temporaryFolder.root, keep = emptySet())

        assertEquals(0, deleted)
        listOf(debian, bsdutils, agy, update, apk).forEach { assertTrue("${it.name} must stay", it.exists()) }
    }

    @Test
    fun `a missing cache prunes nothing`() {
        assertEquals(0, pruneStaleRuntimeArchives(File(temporaryFolder.root, "absent"), keep = emptySet()))
    }
}
