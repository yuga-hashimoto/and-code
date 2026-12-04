package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the `turn/interrupt` params [codexTurnInterruptParams] builds. Codex's app-server rejects an
 * interrupt that carries the thread id alone, so the turn id must always be sent with it (#494).
 */
class CodexTurnInterruptParamsTest {
    @Test
    fun `interrupt carries both the thread id and the turn id`() {
        val result = codexTurnInterruptParams("thr_1", "turn_7")

        assertEquals(setOf("threadId", "turnId"), result.keys)
        assertEquals("thr_1", result.getValue("threadId").jsonPrimitive.content)
        assertEquals("turn_7", result.getValue("turnId").jsonPrimitive.content)
    }

    @Test
    fun `each thread interrupts its own turn`() {
        val first = codexTurnInterruptParams("thr_a", "turn_a")
        val second = codexTurnInterruptParams("thr_b", "turn_b")

        assertEquals("turn_a", first.getValue("turnId").jsonPrimitive.content)
        assertEquals("turn_b", second.getValue("turnId").jsonPrimitive.content)
    }
}
