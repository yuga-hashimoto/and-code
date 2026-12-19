package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class StaleAttachmentPrunerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val now = 1_800_000_000_000L
    private val old = now - StaleAttachmentPruner.MAX_AGE_MS - 1
    private val recent = now - 60_000L

    private fun file(
        path: String,
        modified: Long,
        root: File = temporaryFolder.root,
    ): File =
        File(root, path).apply {
            parentFile?.mkdirs()
            writeText(path)
            setLastModified(modified)
        }

    @Test
    fun `old attachment copies go and recent ones stay, at the root and inside projects`() {
        val rootOld = file("$ATTACHMENT_DIRECTORY/old.pdf", old)
        val rootRecent = file("$ATTACHMENT_DIRECTORY/new.pdf", recent)
        val projectOld = file("projects/app/$ATTACHMENT_DIRECTORY/old.zip", old)
        val projectRecent = file("projects/app/$ATTACHMENT_DIRECTORY/new.zip", recent)

        val deleted = StaleAttachmentPruner.prune(temporaryFolder.root, nowMs = now)

        assertEquals(2, deleted)
        assertFalse(rootOld.exists())
        assertFalse(projectOld.exists())
        assertTrue(rootRecent.exists())
        assertTrue(projectRecent.exists())
    }

    @Test
    fun `files outside attachment folders are never touched`() {
        val source = file("projects/app/src/Main.kt", old)
        val nodeModules = file("projects/app/node_modules/pkg/$ATTACHMENT_DIRECTORY/kept.bin", old)

        StaleAttachmentPruner.prune(temporaryFolder.root, nowMs = now)

        assertTrue(source.exists())
        assertTrue(nodeModules.exists())
    }

    @Test
    fun `emptied per-session folders are removed but the attachment folder itself stays`() {
        file("$ATTACHMENT_DIRECTORY/session-a/1/0-photo.jpg", old)

        StaleAttachmentPruner.prune(temporaryFolder.root, nowMs = now)

        val attachments = File(temporaryFolder.root, ATTACHMENT_DIRECTORY)
        assertTrue(attachments.isDirectory)
        assertFalse(File(attachments, "session-a").exists())
    }

    @Test
    fun `a link inside an attachment folder is removed without following it`() {
        val outside = file("projects/keep/important.txt", old)
        val attachments = File(temporaryFolder.root, ATTACHMENT_DIRECTORY).apply { mkdirs() }
        val link = File(attachments, "linked")
        Files.createSymbolicLink(link.toPath(), File(temporaryFolder.root, "projects/keep").toPath())

        StaleAttachmentPruner.prune(temporaryFolder.root, nowMs = now, maxAgeMs = 0L)

        assertTrue(outside.exists())
    }

    @Test
    fun `a missing workspace prunes nothing`() {
        assertEquals(0, StaleAttachmentPruner.prune(File(temporaryFolder.root, "absent"), nowMs = now))
    }
}
