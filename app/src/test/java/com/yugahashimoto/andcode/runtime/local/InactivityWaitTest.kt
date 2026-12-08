package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

class InactivityWaitTest {
    private var now = 0L

    private fun wait(
        finishAtMs: Long = Long.MAX_VALUE,
        progress: () -> Long,
        inactivityMs: Long = 10,
        capMs: Long = 100,
    ): InactivityWaitResult =
        waitWhileProgressing(
            awaitFinished = { poll ->
                now += poll
                now >= finishAtMs
            },
            progress = progress,
            nowMs = { now },
            inactivityLimitMs = inactivityMs,
            overallCapMs = capMs,
            pollMs = 1,
        )

    @Test
    fun `keeps waiting while progress grows past the inactivity limit`() {
        assertEquals(InactivityWaitResult.FINISHED, wait(finishAtMs = 50, progress = { now }))
    }

    @Test
    fun `times out once progress stops for the inactivity limit`() {
        assertEquals(InactivityWaitResult.STALLED, wait(progress = { minOf(now, 20) }))
        assertEquals(30L, now)
    }

    @Test
    fun `stops at the overall cap even while progress continues`() {
        assertEquals(InactivityWaitResult.CAP_REACHED, wait(progress = { now }))
        assertEquals(100L, now)
    }

    @Test
    fun `finishing without any output is not a timeout`() {
        assertEquals(InactivityWaitResult.FINISHED, wait(finishAtMs = 5, progress = { 0 }))
    }
}
