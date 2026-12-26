package com.yugahashimoto.andcode.feature.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentFoldersTest {
    private val rootfs = Files.createTempDirectory("agent-folders").toFile()
    private val claude = File(rootfs, "root/.claude").apply { mkdirs() }
    private val folders = AgentFolders(rootfs)

    @Test
    fun `lists only folders that exist and creates the skills folders of set-up agents`() {
        File(claude, "plugins").mkdirs()

        val keys = folders.entries().map { it.key }

        assertEquals(listOf("claude-skills", "claude-plugins", "shared-skills"), keys)
        assertTrue(File(claude, "skills").isDirectory)
        assertTrue(File(rootfs, "root/.agents/skills").isDirectory)
    }

    @Test
    fun `ids map into the agent's folder`() {
        val skill =
            File(claude, "skills/review/SKILL.md").apply {
                parentFile!!.mkdirs()
                writeText("x")
            }
        val (entry, tree) = folders.treeFor("agents:claude-skills/review/SKILL.md")!!

        assertEquals("claude-skills", entry.key)
        assertEquals(skill.canonicalPath, tree.fileFor("agents:claude-skills/review/SKILL.md").canonicalPath)
        assertEquals("agents:claude-skills/review/SKILL.md", tree.documentIdFor(skill))
        assertEquals(folders.idOf(entry), tree.rootId)
    }

    @Test
    fun `unknown folders and the listing itself have no tree`() {
        assertNull(folders.treeFor("agents:"))
        assertNull(folders.treeFor("agents:home/.credentials.json"))
        assertNull(folders.treeFor("workspace:notes.txt"))
    }

    @Test
    fun `the sign-in file next to the skills is out of reach`() {
        File(claude, ".credentials.json").writeText("secret")
        val skills = File(claude, "skills").apply { mkdirs() }
        Files.createSymbolicLink(File(skills, "escape").toPath(), claude.toPath())
        val (_, tree) = folders.treeFor("agents:claude-skills/")!!

        assertEquals(emptyList<File>(), tree.children(skills))
        assertTrue(runCatching { tree.fileFor("agents:claude-skills/../.credentials.json") }.isFailure)
        assertTrue(runCatching { tree.fileFor("agents:claude-skills/escape/.credentials.json") }.isFailure)
    }

    @Test
    fun `a skills folder that links back to the agent's home is not offered`() {
        File(claude, ".credentials.json").writeText("secret")
        Files.createSymbolicLink(File(claude, "skills").toPath(), claude.toPath())

        assertTrue(folders.entries().none { it.key == "claude-skills" })
        assertNull(folders.treeFor("agents:claude-skills/.credentials.json"))
    }

    @Test
    fun `a linked agent home is not offered either`() {
        val elsewhere = Files.createTempDirectory("elsewhere").toFile()
        File(elsewhere, "skills").mkdirs()
        Files.createSymbolicLink(File(rootfs, "root/.codex").toPath(), elsewhere.toPath())

        assertNull(folders.treeFor("agents:codex-skills/"))
    }
}
