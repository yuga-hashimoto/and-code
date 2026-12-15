package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A thread created by an earlier app-server process must be loaded with `thread/resume` before
 * `turn/start`, or Codex answers "thread not found" (seen with codex-cli 0.172.0 after restarting
 * the app). [CodexLoadedThreads] tracks which threads the current process has loaded.
 */
class CodexThreadResumeTest {
    @Test
    fun `a thread the process has not loaded needs a resume`() {
        assertTrue(CodexLoadedThreads().needsResume("thr_1"))
    }

    @Test
    fun `a loaded thread is not resumed again`() {
        val thread = "thr_1"
        val selected = "chosen"
        val loaded = CodexLoadedThreads()
        loaded.markLoaded(thread, JsonObject(emptyMap()))

        assertFalse(loaded.needsResume(thread))
        assertTrue(loaded.needsResume("thr_2"))
        assertNull(loaded.acceptedModel(thread, null))
        assertEquals(selected, loaded.acceptedModel(thread, selected))
        assertEquals(selected, loaded.acceptedModel(thread, null))
    }

    @Test
    fun `a new process starts with no loaded threads`() {
        CodexLoadedThreads().markLoaded("thr_1", JsonObject(emptyMap()))

        assertTrue(CodexLoadedThreads().needsResume("thr_1"))
    }

    @Test
    fun `resume params name the thread and leave out its past turns`() {
        val params = codexThreadResumeParams("thr_1")

        assertEquals("thr_1", params.getValue("threadId").jsonPrimitive.content)
        assertEquals("true", params.getValue("excludeTurns").jsonPrimitive.content)
    }
}
