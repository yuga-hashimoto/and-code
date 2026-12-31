package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceGitCommandsTest {
    @Test
    fun `lists local branches and leaves out a detached head`() {
        val branches = WorkspaceGitCommands.parseBranches("main\n(HEAD detached at 1a2b3c4)\nfeature/login\n\n(topic)\nmain\n")

        assertEquals(listOf("main", "feature/login", "(topic)"), branches)
    }

    @Test
    fun `a branch name is passed to git as one quoted argument`() {
        assertEquals("git switch 'it'\\''s-fine'", WorkspaceGitCommands.switchScript("it's-fine"))
        assertEquals("git switch -c 'feature/new'", WorkspaceGitCommands.createScript("feature/new"))
    }

    @Test
    fun `names that git would read as an option or split are refused`() {
        assertTrue(WorkspaceGitCommands.isPlausibleBranchName("feature/login"))
        assertFalse(WorkspaceGitCommands.isPlausibleBranchName("--orphan"))
        assertFalse(WorkspaceGitCommands.isPlausibleBranchName("two words"))
        assertFalse(WorkspaceGitCommands.isPlausibleBranchName(""))
    }

    @Test
    fun `pull and push never wait for a password prompt`() {
        assertTrue(WorkspaceGitCommands.PULL_SCRIPT.startsWith("GIT_TERMINAL_PROMPT=0 git pull --ff-only"))
        assertEquals(2, Regex("GIT_TERMINAL_PROMPT=0 git push").findAll(WorkspaceGitCommands.PUSH_SCRIPT).count())
        assertTrue(WorkspaceGitCommands.PUSH_SCRIPT.contains("--set-upstream origin HEAD"))
    }
}
