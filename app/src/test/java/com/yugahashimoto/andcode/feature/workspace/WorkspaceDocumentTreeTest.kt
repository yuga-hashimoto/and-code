package com.yugahashimoto.andcode.feature.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

class WorkspaceDocumentTreeTest {
    private val environment = Files.createTempDirectory("workspace-documents").toFile()
    private val workspace = File(environment, "workspace").apply { mkdirs() }
    private val secrets = File(environment, "root").apply { mkdirs() }
    private val tree = WorkspaceDocumentTree(workspace)

    @Test
    fun `ids are paths inside the workspace`() {
        val file =
            File(workspace, "app/README.md").apply {
                parentFile!!.mkdirs()
                writeText("hi")
            }
        assertEquals("workspace:app/README.md", tree.documentIdFor(file))
        assertEquals(file.canonicalPath, tree.fileFor("workspace:app/README.md").canonicalPath)
        assertEquals(WorkspaceDocumentTree.ROOT_ID, tree.documentIdFor(workspace))
    }

    @Test(expected = FileNotFoundException::class)
    fun `an id cannot climb out of the workspace`() {
        tree.fileFor("workspace:../root/.credentials.json")
    }

    @Test
    fun `a link that leaves the workspace is neither listed nor opened`() {
        File(secrets, ".credentials.json").writeText("secret")
        Files.createSymbolicLink(File(workspace, "escape").toPath(), secrets.toPath())
        File(workspace, "notes.txt").writeText("x")

        assertEquals(listOf("notes.txt"), tree.children(workspace).map { it.name })
        assertTrue(runCatching { tree.fileFor("workspace:escape/.credentials.json") }.isFailure)
    }

    @Test
    fun `deleting a linked folder removes the link and keeps its target`() {
        val target = File(workspace, "real").apply { mkdirs() }
        File(target, "keep.txt").writeText("x")
        val link = File(workspace, "link")
        Files.createSymbolicLink(link.toPath(), target.toPath())

        tree.delete(tree.fileFor(tree.documentIdFor(link)))

        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(File(target, "keep.txt").exists())
    }

    @Test
    fun `a new name is numbered when taken`() {
        File(workspace, "a.txt").writeText("x")
        assertEquals("a (1).txt", tree.newChild(workspace, "a.txt").name)
        assertEquals("b", tree.newChild(workspace, "b").name)
    }

    @Test
    fun `isChild follows the folder structure`() {
        File(workspace, "app/src").mkdirs()
        assertTrue(tree.isChild(WorkspaceDocumentTree.ROOT_ID, "workspace:app/src"))
        assertTrue(tree.isChild("workspace:app", "workspace:app/src"))
        assertFalse(tree.isChild("workspace:app/src", "workspace:app"))
    }

    @Test
    fun `a folder named like the root keeps its own id`() {
        val folder = File(workspace, "workspace").apply { mkdirs() }
        val id = tree.documentIdFor(folder)
        assertEquals("workspace:workspace", id)
        assertEquals(folder.canonicalPath, tree.fileFor(id).canonicalPath)
    }

    @Test
    fun `dot segments cannot alias the workspace root or bypass validation`() {
        File(workspace, "app").mkdirs()
        for (badId in listOf("workspace:.", "workspace:./", "workspace:app/.", "workspace:app/./file")) {
            assertTrue("Expected $badId to be rejected", runCatching { tree.fileFor(badId) }.isFailure)
        }
    }

    @Test
    fun `documentIdFor resolves symlinked root ancestors while preserving child symlink ids`() {
        val aliasParent = File(environment, "alias-env")
        Files.createSymbolicLink(aliasParent.toPath(), environment.toPath())
        val aliasedWorkspace = File(aliasParent, "workspace")
        val target = File(workspace, "real.txt").apply { writeText("ok") }
        val childLink = File(workspace, "shortcut.txt")
        Files.createSymbolicLink(childLink.toPath(), target.toPath())

        assertEquals(WorkspaceDocumentTree.ROOT_ID, tree.documentIdFor(aliasedWorkspace))
        assertEquals("workspace:real.txt", tree.documentIdFor(File(aliasedWorkspace, "real.txt")))
        assertEquals("workspace:shortcut.txt", tree.documentIdFor(File(aliasedWorkspace, "shortcut.txt")))
    }

    @Test
    fun `files below a linked folder inside the workspace keep the link in their ids`() {
        val real = File(workspace, "real").apply { mkdirs() }
        File(real, "note.txt").writeText("ok")
        Files.createSymbolicLink(File(workspace, "link").toPath(), real.toPath())
        val linked = tree.fileFor("workspace:link")

        assertEquals("workspace:link/note.txt", tree.documentIdFor(File(linked, "note.txt")))
    }
}
