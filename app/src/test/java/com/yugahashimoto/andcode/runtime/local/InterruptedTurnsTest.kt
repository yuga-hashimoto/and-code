package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InterruptedTurnsTest {
    private fun message(
        id: String,
        role: String,
        completed: Long? = null,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id, "s", role, time = OpenCodeTime(created = 1L, completed = completed)),
            parts = listOf(OpenCodePart(id = "$id:text", sessionId = "s", messageId = id, type = "text", text = "partial")),
        )

    @Test
    fun `only an unfinished reply is left behind, and settling keeps its parts`() {
        val leftBehind = message("a", "assistant")
        assertTrue(leftBehind.isLeftBehindReply())
        assertFalse(message("a", "assistant", completed = 2L).isLeftBehindReply())
        assertFalse(message("u", "user").isLeftBehindReply())

        val settled = leftBehind.settledAsInterrupted(at = 5L)
        assertEquals(5L, settled.info.time.completed)
        assertEquals(INTERRUPTED_TURN_ERROR_NAME, settled.info.error?.name)
        assertEquals(INTERRUPTED_TURN_MESSAGE, settled.info.error?.message)
        assertEquals(leftBehind.parts, settled.parts)
        assertFalse(settled.isLeftBehindReply())
    }

    @Test
    fun `a replay ending at the prompt keeps the interrupted reply, one with its own reply does not`() {
        val prompt = message("u", "user", completed = 1L)
        val interrupted = message("a", "assistant").settledAsInterrupted(at = 5L)
        val cached = listOf(prompt, interrupted)

        val replayedPrompt = message("remote-u", "user", completed = 1L)
        assertEquals(listOf(replayedPrompt, interrupted), keepInterruptedReplies(listOf(replayedPrompt), cached))

        val replayedReply = message("remote-a", "assistant", completed = 3L)
        val withReply = listOf(replayedPrompt, replayedReply)
        assertEquals(withReply, keepInterruptedReplies(withReply, cached))

        // Nothing interrupted at the end of the saved chat: the replay stands as it is.
        assertEquals(listOf(replayedPrompt), keepInterruptedReplies(listOf(replayedPrompt), listOf(prompt)))
    }

    @Test
    fun `a save made while streaming never replaces the finished reply`() {
        val file = File.createTempFile("interrupted-turns", ".json").also(File::delete)
        val store = ClaudeMessageStore(file, Json { encodeDefaults = true })
        val streaming = message("a", "assistant")
        store.upsertUnlessFinished("s", streaming)
        assertEquals(listOf(streaming), store.list("s"))

        val finished = message("a", "assistant", completed = 9L)
        store.upsert("s", finished)
        store.upsertUnlessFinished("s", streaming)
        assertEquals(listOf(finished), store.list("s"))
        file.delete()
    }
}
