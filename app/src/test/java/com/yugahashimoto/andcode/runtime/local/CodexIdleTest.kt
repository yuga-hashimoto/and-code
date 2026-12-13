package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexIdleTest {
    private fun thread(status: String) = Json.parseToJsonElement("""{"status":{"type":"$status"}}""").jsonObject

    @Test
    fun `only known inactive statuses confirm an idle thread`() =
        runBlocking {
            for (status in listOf("idle", "notLoaded", "systemError")) {
                assertTrue(confirmCodexIdle(null, { null }, { thread(status) }))
            }
            for (status in listOf("active", "unknown")) {
                assertFalse(confirmCodexIdle(null, { null }, { thread(status) }))
            }
            assertFalse(confirmCodexIdle(null, { null }, { Json.parseToJsonElement("{}").jsonObject }))
        }

    @Test
    fun `normal completion before the check skips the read`() =
        runBlocking {
            var reads = 0
            val result =
                confirmCodexIdle("old", { null }, {
                    reads++
                    thread("idle")
                })
            assertFalse(result)
            assertTrue(reads == 0)
        }

    @Test
    fun `a delayed idle result cannot retire a replacement turn`() =
        runBlocking {
            var current = "old"
            val result =
                confirmCodexIdle(current, { current }, {
                    current = "new"
                    thread("idle")
                })
            assertFalse(result)
            assertTrue(confirmCodexIdle(current, { current }, { thread("idle") }))
        }

    @Test
    fun `failed or unanswered reads leave the turn alone`() =
        runBlocking {
            assertFalse(confirmCodexIdle(null, { null }, { error("offline") }))
            assertFalse(confirmCodexIdle(null, { null }, { awaitCancellation() }, timeoutMillis = 30))
        }

    @Test(expected = CancellationException::class)
    fun `cancelling a probe still cancels its caller`() {
        runBlocking { confirmCodexIdle(null, { null }, { throw CancellationException() }) }
    }

    @Test
    fun `cached running tools are detected without treating text as activity`() {
        fun history(status: String) =
            codexHistoryMessages(
                "s",
                listOf(
                    Json.parseToJsonElement(
                        """{"turnId":"t","item":{"type":"commandExecution","id":"cmd","status":"$status","command":"pwd"}}""",
                    ).jsonObject,
                ),
            )
        val completed = history("completed")
        assertFalse(completed.hasUnsettledCodexTools())
        val message = completed.single()
        val tool = message.parts.single()
        for (state in listOf("running", "pending")) {
            val part = tool.copy(state = mapOf("status" to kotlinx.serialization.json.JsonPrimitive(state)))
            assertTrue(listOf(message.copy(parts = listOf(part))).hasUnsettledCodexTools())
            assertFalse(listOf(message.copy(parts = listOf(part.copy(type = "text")))).hasUnsettledCodexTools())
        }
    }
}
