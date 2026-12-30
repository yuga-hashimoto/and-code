package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Test

class DebianToolsSelectionTest {
    private fun metadata(
        alpineGroups: Set<DevelopmentToolGroup>,
        debianGroups: Set<DevelopmentToolGroup>,
        excludedOnRebuild: Set<DevelopmentToolGroup> = emptySet(),
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE, LocalAgent.ANTIGRAVITY),
    ) = LocalRuntimeMetadata(
        version = "",
        installedAt = 0,
        runtimeVersion = "",
        abi = "arm64-v8a",
        components = agents.map(LocalAgent::id).toSet(),
    ).withToolGroups(
        alpine = alpineGroups,
        debian = debianGroups,
        excludedOnRebuild = excludedOnRebuild,
    )

    @Test
    fun `the Alpine toolchain does not force Debian tool groups`() {
        val existing = metadata(alpineGroups = DevelopmentToolGroup.ALL, debianGroups = emptySet())
        assertEquals(emptySet<DevelopmentToolGroup>(), resolvedDebianToolGroups(emptySet(), existing))
    }

    @Test
    fun `an existing Debian rootfs keeps its installed groups minus excluded ones`() {
        val existing =
            metadata(
                alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
                debianGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                excludedOnRebuild = setOf(DevelopmentToolGroup.GO),
            )
        assertEquals(
            setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
            resolvedAlpineToolGroups(emptySet(), existing),
        )
        assertEquals(
            setOf(DevelopmentToolGroup.BASICS),
            resolvedDebianToolGroups(emptySet(), existing),
        )
    }

    @Test
    fun `an explicit request installs the requested groups on top of carried ones`() {
        assertEquals(DevelopmentToolGroup.ALL, resolvedDebianToolGroups(DevelopmentToolGroup.ALL, null))
        assertEquals(
            DevelopmentToolGroup.ALL,
            resolvedDebianToolGroups(
                DevelopmentToolGroup.ALL,
                metadata(alpineGroups = emptySet(), debianGroups = emptySet()),
            ),
        )
    }

    @Test
    fun `a fresh minimal install stays minimal`() {
        assertEquals(emptySet<DevelopmentToolGroup>(), resolvedAlpineToolGroups(emptySet(), null))
        assertEquals(emptySet<DevelopmentToolGroup>(), resolvedDebianToolGroups(emptySet(), null))
    }

    @Test
    fun `reinstall preserves Alpine groups without forcing Debian groups`() {
        val options =
            reinstallInstallOptions(
                metadata(
                    alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.PYTHON),
                    debianGroups = emptySet(),
                ),
            )
        assertEquals(setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.PYTHON), options.alpineToolGroups)
        assertEquals(emptySet<DevelopmentToolGroup>(), options.debianToolGroups)
        assertEquals(emptySet<DevelopmentToolGroup>(), resolvedDebianToolGroups(options.debianToolGroups, null))
    }

    @Test
    fun `reinstall keeps installed groups except unticked ones for Alpine and Debian separately`() {
        val options =
            reinstallInstallOptions(
                metadata(
                    alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
                    debianGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                    excludedOnRebuild = setOf(DevelopmentToolGroup.GO),
                ),
            )
        assertEquals(setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS), options.alpineToolGroups)
        assertEquals(setOf(DevelopmentToolGroup.BASICS), options.debianToolGroups)
    }

    @Test
    fun `reinstall defaults to minimal OpenCode when previous metadata is missing`() {
        val options = reinstallInstallOptions(null)
        assertEquals(setOf(LocalAgent.OPEN_CODE), options.agents)
        assertEquals(emptySet<DevelopmentToolGroup>(), options.alpineToolGroups)
        assertEquals(emptySet<DevelopmentToolGroup>(), options.debianToolGroups)
    }
}
