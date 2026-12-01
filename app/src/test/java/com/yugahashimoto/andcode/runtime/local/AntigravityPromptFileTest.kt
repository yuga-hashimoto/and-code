package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PromptAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AntigravityPromptFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a short prompt is passed through unchanged`() {
        val prompt = "Explain this function"

        assertEquals(prompt, materializeAntigravityPrompt(folder.root, "session", prompt))
    }

    @Test
    fun `a prompt over the argv limit is written to the workspace and replaced by a pointer`() {
        val prompt = "x".repeat(MAX_ANTIGRAVITY_PROMPT_BYTES + 1)

        val argument = materializeAntigravityPrompt(folder.root, "session-1", prompt)

        assertFalse(argument.contains(prompt))
        assertTrue(argument.contains("read the entire file", ignoreCase = true))
        assertTrue(argument.contains("/workspace/.andcode-prompts/session-1/"))
        val file = promptFileIn(argument)
        assertTrue(file.isFile)
        assertEquals(prompt, file.readText())
    }

    @Test
    fun `the argv limit is measured in UTF-8 bytes, not characters`() {
        val prompt = "é".repeat((MAX_ANTIGRAVITY_PROMPT_BYTES / 2) + 1)

        assertTrue(prompt.length < MAX_ANTIGRAVITY_PROMPT_BYTES)
        val argument = materializeAntigravityPrompt(folder.root, "session-1", prompt)

        assertFalse(argument.contains(prompt))
        assertEquals(prompt, promptFileIn(argument).readText())
    }

    @Test
    fun `the session directory cannot escape the prompt directory`() {
        val prompt = "x".repeat(MAX_ANTIGRAVITY_PROMPT_BYTES + 1)

        val argument = materializeAntigravityPrompt(folder.root, "../../outside", prompt)

        assertFalse(argument.contains("../"))
        val file = promptFileIn(argument)
        assertTrue(file.isFile)
        val promptRoot = folder.root.resolve("workspace/.andcode-prompts").canonicalFile
        assertTrue(file.canonicalFile.startsWith(promptRoot))
    }

    /** agy expands `@path` from the command line, so only the user's own text moves to the file. */
    @Test
    fun `attachment references stay on the command line when the prompt is moved to a file`() {
        val prompt = "x".repeat(MAX_ANTIGRAVITY_PROMPT_BYTES + 1)
        val image = PromptAttachment("shot.png", "image/png", "data:image/png;base64,AQ==")

        val argument = antigravityPromptArgument(folder.root, "session-1", 2, prompt, listOf(image))

        val lines = argument.lines()
        assertEquals("@/workspace/.andcode-attachments/session-1/2/0-shot.png", lines.first())
        assertEquals(prompt, promptFileIn(lines.last()).readText())
    }

    private fun promptFileIn(argument: String): java.io.File {
        val guestPath = argument.substringAfter("file at ").substringBefore(' ').trim()
        assertTrue(guestPath.startsWith("/workspace/"))
        return folder.root.resolve("workspace").resolve(guestPath.removePrefix("/workspace/"))
    }
}
