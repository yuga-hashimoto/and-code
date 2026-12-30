package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AndCodeAgentContextToolGroupsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val baseContext = "You are running inside and-code.\n"

    @Test
    fun `all groups installed produces no extra line and keeps today's exact bytes`() {
        val raw = baseContext.toByteArray(Charsets.UTF_8)

        assertNull(missingToolGroupsLine(DevelopmentToolGroup.ALL, AgentContextEnvironment.ALPINE))
        assertNull(missingToolGroupsLine(DevelopmentToolGroup.ALL, AgentContextEnvironment.DEBIAN))
        assertArrayEquals(raw, composeAgentContext(raw, "", DevelopmentToolGroup.ALL, AgentContextEnvironment.ALPINE))
        assertArrayEquals(raw, composeAgentContext(raw, "", DevelopmentToolGroup.ALL, AgentContextEnvironment.DEBIAN))

        val withUser = composeAgentContext(raw, "Keep replies short.", DevelopmentToolGroup.ALL, AgentContextEnvironment.ALPINE)
        assertEquals(
            "$baseContext\n\n## User instructions\n\nKeep replies short.\n",
            withUser.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `some groups missing on Alpine names only missing groups with apk add before user instructions`() {
        val installed = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.PYTHON)
        val composed =
            composeAgentContext(
                agentContext = baseContext.toByteArray(Charsets.UTF_8),
                userInstructions = "Always write tests.",
                installedToolGroups = installed,
                environment = AgentContextEnvironment.ALPINE,
            ).toString(Charsets.UTF_8)

        val noteLine = missingToolGroupsLine(installed, AgentContextEnvironment.ALPINE)!!
        assertFalse('\n' in noteLine)
        assertTrue(noteLine.contains("Android and Java"))
        assertTrue(noteLine.contains("C/C++"))
        assertTrue(noteLine.contains("Go"))
        assertFalse(noteLine.contains("Basics"))
        assertFalse(noteLine.contains("Node.js"))
        assertFalse(noteLine.contains("Python"))
        assertTrue(noteLine.contains("apk add --no-cache"))
        assertFalse(noteLine.contains("apt-get"))

        assertTrue(composed.contains(noteLine))
        assertTrue(composed.indexOf(noteLine) < composed.indexOf("## User instructions"))
        assertTrue(composed.endsWith("## User instructions\n\nAlways write tests.\n"))
    }

    @Test
    fun `all groups missing on Alpine and Debian names every group and the right package manager`() {
        val alpine =
            composeAgentContext(
                agentContext = baseContext.toByteArray(Charsets.UTF_8),
                userInstructions = "",
                installedToolGroups = emptySet(),
                environment = AgentContextEnvironment.ALPINE,
            ).toString(Charsets.UTF_8)
        val debian =
            composeAgentContext(
                agentContext = baseContext.toByteArray(Charsets.UTF_8),
                userInstructions = "",
                installedToolGroups = emptySet(),
                environment = AgentContextEnvironment.DEBIAN,
            ).toString(Charsets.UTF_8)

        DevelopmentToolGroup.entries.forEach { group ->
            assertTrue("Alpine missing ${group.contextName}", alpine.contains(group.contextName))
            assertTrue("Debian missing ${group.contextName}", debian.contains(group.contextName))
        }
        assertTrue(alpine.contains("apk add --no-cache"))
        assertFalse(alpine.contains("apt-get"))
        assertTrue(debian.contains("apt-get update && apt-get install"))
        assertFalse(debian.contains("apk add"))
    }

    @Test
    fun `refreshing context after installing groups updates untouched files and preserves user edits`() {
        val rootfs = temporaryFolder.newFolder("rootfs-refresh")
        val raw = baseContext.toByteArray(Charsets.UTF_8)

        installAndCodeAgentContext(
            rootfs = rootfs,
            agentContext = raw,
            installedToolGroups = setOf(DevelopmentToolGroup.BASICS),
            environment = AgentContextEnvironment.ALPINE,
        )
        val claudeMd = File(rootfs, "root/.claude/CLAUDE.md")
        val codexMd = File(rootfs, "root/.codex/AGENTS.md")
        assertTrue(claudeMd.readText().contains("Node.js"))
        assertTrue(codexMd.readText().contains("Node.js"))

        // User edits CLAUDE.md, leaves AGENTS.md untouched.
        claudeMd.writeText("My custom Claude instructions.")

        installAndCodeAgentContext(
            rootfs = rootfs,
            agentContext = raw,
            installedToolGroups = DevelopmentToolGroup.ALL,
            environment = AgentContextEnvironment.ALPINE,
        )

        assertEquals("My custom Claude instructions.", claudeMd.readText())
        assertEquals(baseContext, codexMd.readText())
    }
}
