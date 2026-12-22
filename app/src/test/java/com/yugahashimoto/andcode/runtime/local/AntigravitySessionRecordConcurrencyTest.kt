package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Regression tests ensuring [AntigravityRuntime] preserves session metadata mutations made while a
 * turn is in flight and never resurrects a deleted session on turn completion.
 */
class AntigravitySessionRecordConcurrencyTest {
    @get:Rule val folder = TemporaryFolder()

    private fun runtime(): AntigravityRuntime = AntigravityRuntime(folder.root, { null })

    private fun assistantMessage(
        sessionId: String,
        text: String,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo("assistant-1", sessionId, "assistant", OpenCodeTime(100L, 100L, 100L)),
            parts = listOf(OpenCodePart(id = "part-1", sessionId = sessionId, messageId = "assistant-1", type = "text", text = text)),
        )

    @Test
    fun `completing a turn preserves rename, archive, model, and mode changes made mid-turn`() {
        val rt = runtime()
        rt.create("s1", "/workspace", title = "Initial title", permissionMode = AntigravityPermissionMode.DEFAULT)
        val preTurnSnapshot = requireNotNull(rt.findSession("s1"))

        // Mutate every metadata field while the turn is in flight.
        rt.setSessionTitle("s1", "Renamed mid-turn")
        rt.setSessionModel("s1", "gemini-2.5-pro", "high")
        rt.setSessionMode("s1", AntigravityPermissionMode.PLAN)
        val archived = requireNotNull(rt.archive("s1"))

        val committed =
            rt.commitTurnResult(
                sessionId = "s1",
                fallbackRecord = preTurnSnapshot,
                acpSessionId = "acp-conv-1",
                assistantMessage = assistantMessage("s1", "Done"),
                model = "gemini-2.5-flash",
                now = 5_000L,
            )

        assertTrue(committed)
        val after = requireNotNull(rt.findSession("s1"))
        assertEquals("acp-conv-1", after.conversationId)
        assertEquals(1L, after.lastStep)
        assertEquals(5_000L, after.updatedAt)
        assertEquals("Renamed mid-turn", after.title)
        assertEquals("gemini-2.5-pro", after.model)
        assertEquals("high", after.variant)
        assertEquals(AntigravityPermissionMode.PLAN.cliValue, after.permissionMode)
        assertTrue(after.archived)
        assertEquals(archived.archivedAt, after.archivedAt)
        assertEquals(emptyList<String>(), rt.listSessions(null).map { it.appSessionId })
        assertEquals(listOf("s1"), rt.listArchivedSessions(null).map { it.appSessionId })
        assertEquals(1, rt.listMessages("s1").size)

        // Verify the merged state survives persistence across a new runtime instance.
        val reloaded = requireNotNull(runtime().findSession("s1"))
        assertEquals("Renamed mid-turn", reloaded.title)
        assertEquals("gemini-2.5-pro", reloaded.model)
        assertEquals("high", reloaded.variant)
        assertEquals(AntigravityPermissionMode.PLAN.cliValue, reloaded.permissionMode)
        assertTrue(reloaded.archived)
        assertEquals("acp-conv-1", reloaded.conversationId)
    }

    @Test
    fun `completing a turn does not resurrect a session deleted mid-turn`() {
        val rt = runtime()
        rt.create("s1", "/workspace", title = "Delete me")
        val preTurnSnapshot = requireNotNull(rt.findSession("s1"))

        assertTrue(rt.remove("s1"))

        val committed =
            rt.commitTurnResult(
                sessionId = "s1",
                fallbackRecord = preTurnSnapshot,
                acpSessionId = "acp-conv-1",
                assistantMessage = assistantMessage("s1", "Late reply"),
                model = "gemini-2.5-flash",
                now = 5_000L,
            )

        assertFalse(committed)
        assertNull(rt.findSession("s1"))
        assertEquals(emptyList<OpenCodeMessage>(), rt.listMessages("s1"))
        assertNull(runtime().findSession("s1"))
    }

    @Test
    fun `completing a turn uses fallback record when session had no prior record`() {
        val rt = runtime()
        val fallback = AntigravitySessionRecord("s-new", null, "/workspace")

        val committed =
            rt.commitTurnResult(
                sessionId = "s-new",
                fallbackRecord = fallback,
                acpSessionId = "acp-new",
                assistantMessage = assistantMessage("s-new", "Hello"),
                model = "gemini-2.5-pro",
                now = 9_000L,
            )

        assertTrue(committed)
        val stored = requireNotNull(rt.findSession("s-new"))
        assertEquals("acp-new", stored.conversationId)
        assertEquals(1L, stored.lastStep)
        assertEquals(9_000L, stored.updatedAt)
        assertEquals(1, rt.listMessages("s-new").size)
    }

    @Test
    fun `concurrent metadata updates on the same session do not drop each other`() {
        val rt = runtime()
        rt.create("s1", "/workspace")
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures =
                listOf(
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        rt.setSessionTitle("s1", "Concurrent title")
                    },
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        rt.setSessionModel("s1", "gemini-2.5-pro", "medium")
                    },
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        rt.setSessionMode("s1", AntigravityPermissionMode.FULL_ACCESS)
                    },
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        rt.archive("s1")
                    },
                )
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val record = requireNotNull(rt.findSession("s1"))
        assertEquals("Concurrent title", record.title)
        assertEquals("gemini-2.5-pro", record.model)
        assertEquals("medium", record.variant)
        assertEquals(AntigravityPermissionMode.FULL_ACCESS.cliValue, record.permissionMode)
        assertTrue(record.archived)
        assertNotNull(record.archivedAt)
    }
}
