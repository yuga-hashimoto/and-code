package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionTimesTest {
    @Test
    fun `reads the session time shapes an agent may send`() {
        val instant = 1_766_802_000_000L
        assertEquals(instant, parseSessionTimeMillis("2025-12-27T02:20:00Z"))
        assertEquals(instant, parseSessionTimeMillis("2025-12-27T05:20:00+03:00"))
        assertEquals(instant, parseSessionTimeMillis("1766802000000"))
        assertEquals(instant, parseSessionTimeMillis("1766802000"))
        assertNull(parseSessionTimeMillis(null))
        assertNull(parseSessionTimeMillis(" "))
        assertNull(parseSessionTimeMillis("yesterday"))
    }
}
