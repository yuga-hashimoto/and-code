package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InactivityWaitTest {
    private var now = 0L

    private fun wait(
        finishAtMs: Long = Long.MAX_VALUE,
        progress: () -> Long,
        inactivityMs: Long = 10,
        capMs: Long = 100,
        isActive: () -> Boolean = { true },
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
            isActive = isActive,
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

    @Test
    fun `throws CancellationException promptly when cancelled before polling`() {
        assertThrows(CancellationException::class.java) {
            wait(progress = { now }, isActive = { false })
        }
        assertEquals(0L, now)
    }

    @Test
    fun `throws CancellationException promptly when cancelled mid-wait despite ongoing progress`() {
        assertThrows(CancellationException::class.java) {
            wait(progress = { now }, isActive = { now < 5L })
        }
        assertEquals(5L, now)
    }
}
