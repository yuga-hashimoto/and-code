package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupModelsTest {
    private val opencode = "opencode"
    private val codex = "codex"
    private val zen = "zen"

    @Test
    fun `a runtime's backups come back in the order they were added and never another runtime's`() {
        val keys =
            listOf(
                backupModelKey(opencode, "openrouter", "anthropic/claude-sonnet"),
                backupModelKey(codex, "openai", "gpt-5"),
                backupModelKey(opencode, zen, "big-pickle"),
            )

        assertEquals(
            listOf(BackupModel("openrouter", "anthropic/claude-sonnet"), BackupModel(zen, "big-pickle")),
            backupModelsFor(opencode, keys),
        )
        assertEquals(listOf(BackupModel("openai", "gpt-5")), backupModelsFor(codex, keys))
    }

    @Test
    fun `toggling adds a model at the end and takes it out again`() {
        val first = backupModelKey(opencode, zen, "a")
        val second = backupModelKey(opencode, zen, "b")

        val added = toggledBackupModels(toggledBackupModels(emptyList(), first), second)
        assertEquals(listOf(first, second), added)
        assertEquals(listOf(second), toggledBackupModels(added, first))
    }

    @Test
    fun `the next backup skips models already tried and ones the runtime no longer offers`() {
        val keys = listOf("a", "b", "c").map { backupModelKey(opencode, zen, it) }

        val next = nextBackupModel(opencode, keys, tried = setOf("$zen/a")) { it.modelId != "b" }

        assertEquals(BackupModel(zen, "c"), next)
    }

    @Test
    fun `no backup is left once every model was tried`() {
        val keys = listOf("a", "b").map { backupModelKey(opencode, zen, it) }

        assertNull(nextBackupModel(opencode, keys, tried = setOf("$zen/a", "$zen/b")) { true })
        assertNull(nextBackupModel(opencode, emptyList(), tried = emptySet()) { true })
    }

    @Test
    fun `malformed entries are ignored`() {
        assertEquals(emptyList<BackupModel>(), backupModelsFor(opencode, listOf("opencode|", "opencode|zen", "zen/a", "")))
    }
}
