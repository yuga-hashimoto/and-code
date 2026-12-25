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
        val file = File(workspace, "app/README.md").apply { parentFile!!.mkdirs(); writeText("hi") }
        assertEquals("app/README.md", tree.documentIdFor(file))
        assertEquals(file.canonicalPath, tree.fileFor("app/README.md").canonicalPath)
        assertEquals(WorkspaceDocumentTree.ROOT_ID, tree.documentIdFor(workspace))
    }

    @Test(expected = FileNotFoundException::class)
    fun `an id cannot climb out of the workspace`() {
        tree.fileFor("../root/.credentials.json")
    }

    @Test
    fun `a link that leaves the workspace is neither listed nor opened`() {
        File(secrets, ".credentials.json").writeText("secret")
        Files.createSymbolicLink(File(workspace, "escape").toPath(), secrets.toPath())
        File(workspace, "notes.txt").writeText("x")

        assertEquals(listOf("notes.txt"), tree.children(workspace).map { it.name })
        assertTrue(runCatching { tree.fileFor("escape/.credentials.json") }.isFailure)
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
        assertTrue(tree.isChild(WorkspaceDocumentTree.ROOT_ID, "app/src"))
        assertTrue(tree.isChild("app", "app/src"))
        assertFalse(tree.isChild("app/src", "app"))
    }
}
