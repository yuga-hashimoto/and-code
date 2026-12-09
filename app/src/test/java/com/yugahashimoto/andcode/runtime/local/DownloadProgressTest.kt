package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadProgressTest {
    private val withTotal = "%1\$s / %2\$s · %3\$s/s"
    private val withoutTotal = "%1\$s · %2\$s/s"

    @Test
    fun formatsBytesSizeAndSpeedWithTotal() {
        val progress = DownloadProgress(done = 12_300_000L, total = 85_000_000L, bytesPerSecond = 1_400_000L)
        assertEquals("12.3 MB / 85.0 MB · 1.4 MB/s", progress.format(withTotal, withoutTotal))
    }

    @Test
    fun omitsTheTotalWhenUnknown() {
        val progress = DownloadProgress(done = 900L, total = null, bytesPerSecond = 2_500L)
        assertEquals("900 B · 2.5 kB/s", progress.format(withTotal, withoutTotal))
        assertNull(progress.fraction)
    }

    @Test
    fun fractionIsBytesOverTotal() {
        assertEquals(0.25f, requireNotNull(DownloadProgress(25L, 100L, 0L).fraction), 0.0001f)
    }

    @Test
    fun speedIsMeasuredOverWindows() {
        val meter = DownloadSpeedMeter(windowMillis = 2_000L)
        assertEquals(0L, meter.record(1_000_000L, nowMillis = 10_000L))
        // Still inside the first window: no new rate yet.
        assertEquals(0L, meter.record(1_500_000L, nowMillis = 11_000L))
        // 3 MB in 2 s.
        assertEquals(1_500_000L, meter.record(4_000_000L, nowMillis = 12_000L))
    }

    @Test
    fun resumedBytesDoNotCountAsSpeed() {
        val meter = DownloadSpeedMeter(windowMillis = 1_000L)
        meter.record(50_000_000L, nowMillis = 0L)
        assertEquals(1_000_000L, meter.record(51_000_000L, nowMillis = 1_000L))
    }
}
