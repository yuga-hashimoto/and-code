package com.yugahashimoto.andcode.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RelativeTimePartsTest {
    @Test
    fun `computeRelativeTimeParts advances as nowMillis advances`() {
        val base = 1_700_000_000_000L

        assertEquals(RelativeTimeParts(0L, 0L, 0L), computeRelativeTimeParts(base, base + 30_000L))
        assertEquals(RelativeTimeParts(1L, 0L, 0L), computeRelativeTimeParts(base, base + 60_000L))
        assertEquals(RelativeTimeParts(8L, 0L, 0L), computeRelativeTimeParts(base, base + 8 * 60_000L))
        assertEquals(RelativeTimeParts(120L, 2L, 0L), computeRelativeTimeParts(base, base + 2 * 3_600_000L))
        assertEquals(RelativeTimeParts(2_880L, 48L, 2L), computeRelativeTimeParts(base, base + 2 * 86_400_000L))
    }

    @Test
    fun `computeRelativeTimeParts clamps future timestamps to zero`() {
        val base = 1_700_000_000_000L
        assertEquals(RelativeTimeParts(0L, 0L, 0L), computeRelativeTimeParts(base + 120_000L, base))
    }
}
