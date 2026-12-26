package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnsInFlightTest {
    @Test
    fun `inactive until a turn starts`() {
        assertFalse(TurnsInFlight().active.value)
    }

    @Test
    fun `stays active until every running chat has ended`() {
        val turns = TurnsInFlight()
        turns.started("a")
        turns.started("b")
        assertTrue(turns.active.value)
        turns.ended("a")
        assertTrue(turns.active.value)
        turns.ended("b")
        assertFalse(turns.active.value)
    }

    @Test
    fun `ending a chat twice or one that never started is harmless`() {
        val turns = TurnsInFlight()
        turns.ended("never")
        assertFalse(turns.active.value)
        turns.started("a")
        turns.ended("a")
        turns.ended("a")
        assertFalse(turns.active.value)
    }
}
