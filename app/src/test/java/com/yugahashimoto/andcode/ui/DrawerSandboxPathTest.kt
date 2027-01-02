package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Test

/** How the drawer treats the app's sandbox folders: hidden for on-device chats, ordinary for remote ones. */
class DrawerSandboxPathTest {
    @Test
    fun `system directories do not create drawer project groups`() {
        assertEquals("", projectKeyOf("/workspace/.andcode"))
        assertEquals("", projectKeyOf(TERMINAL_DIR))
        assertEquals("", projectKeyOf(OPENCODE_CONFIG_DIR))
        assertEquals("/workspace/opencode", projectKeyOf("/workspace/opencode"))
        assertEquals(
            DEFAULT_LABEL,
            session(id = "s1", title = "T", directory = TERMINAL_DIR).projectLabel(DEFAULT_LABEL),
        )
    }

    @Test
    fun `system directory sessions with a project id stay ungrouped without leaking project names`() {
        val sysDirOnly =
            session(
                id = "sys-dir",
                title = "Terminal",
                directory = TERMINAL_DIR,
                projectId = "p-terminal",
            )
        val sysWithProjectPath =
            session(
                id = "sys-project",
                title = "OpenCode config",
                directory = OPENCODE_CONFIG_DIR,
                projectId = "p-opencode",
                projectPath = OPENCODE_CONFIG_DIR,
                projectName = "opencode",
            )
        val ungrouped = session(id = "plain", title = "Plain", directory = null)

        assertEquals("", sysDirOnly.projectKey())
        assertEquals(DEFAULT_LABEL, sysDirOnly.projectLabel(DEFAULT_LABEL))
        assertEquals("", sysWithProjectPath.projectKey())
        assertEquals(DEFAULT_LABEL, sysWithProjectPath.projectLabel(DEFAULT_LABEL))

        val groups = groupedByProject(listOf(sysWithProjectPath, sysDirOnly, ungrouped))
        assertEquals(1, groups.size)
        assertEquals("", groups.single().first)
        assertEquals(listOf("sys-project", "sys-dir", "plain"), groups.single().second.map { it.id })
        assertEquals(DEFAULT_LABEL, projectGroupLabel(groups.single().second, DEFAULT_LABEL))
    }

    @Test
    fun `a system directory chat whose project is a broad root stays ungrouped`() {
        val chat =
            session(
                id = "sys-root",
                title = "Terminal",
                directory = TERMINAL_DIR,
                projectId = "p-workspace",
                projectPath = "/workspace",
            )

        assertEquals("", chat.projectKey())
        assertEquals(DEFAULT_LABEL, chat.projectLabel(DEFAULT_LABEL))
    }

    /** The app's sandbox folders exist only on the device; a remote machine's project there is a real one. */
    @Test
    fun `a remote chat in a folder that is sandbox state on the device keeps its project group`() {
        val remote =
            session(
                id = "remote-dotfiles",
                title = "Dotfiles",
                directory = "/tmp/dotfiles-fix",
                projectId = "p-dotfiles",
                projectPath = "/root/.config/dotfiles",
                projectName = "dotfiles",
                agent = null,
            )
        val remoteNoProject = session(id = "remote-dir", title = "Local", directory = "/root/.local/tool", agent = null)

        assertEquals("/root/.config/dotfiles", remote.projectKey())
        assertEquals("dotfiles", remote.projectLabel(DEFAULT_LABEL))
        assertEquals("/root/.local/tool", remoteNoProject.projectKey())
        assertEquals("tool", remoteNoProject.projectLabel(DEFAULT_LABEL))
    }

    private fun session(
        id: String,
        title: String,
        directory: String?,
        projectId: String? = null,
        projectPath: String? = null,
        projectName: String? = null,
        agent: LocalAgent? = LocalAgent.OPEN_CODE,
    ) = DrawerRecentSession(
        id = id,
        title = title,
        relativeTime = "now",
        directory = directory,
        agent = agent,
        projectId = projectId,
        projectPath = projectPath,
        projectName = projectName,
    )

    private companion object {
        const val DEFAULT_LABEL = "project"
        const val TERMINAL_DIR = "/workspace/.andcode/terminal"
        const val OPENCODE_CONFIG_DIR = "/root/.config/opencode"
    }
}
