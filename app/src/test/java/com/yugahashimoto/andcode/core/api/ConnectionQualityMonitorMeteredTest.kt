package com.yugahashimoto.andcode.core.api

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionQualityMonitorMeteredTest {
    @Test
    fun `backs off health check interval on metered network`() =
        runTest {
            var probes = 0
            val monitor =
                ConnectionQualityMonitor(
                    scope = backgroundScope,
                    isMeteredNetwork = { true },
                )

            monitor.startMonitoring { probes++ }
            runCurrent()
            assertEquals(1, probes)

            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(1, probes)

            advanceTimeBy(89_999L)
            runCurrent()
            assertEquals(1, probes)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, probes)
        }

    @Test
    fun `keeps 30 second health check interval on unmetered network`() =
        runTest {
            var probes = 0
            val monitor =
                ConnectionQualityMonitor(
                    scope = backgroundScope,
                    isMeteredNetwork = { false },
                )

            monitor.startMonitoring { probes++ }
            runCurrent()
            assertEquals(1, probes)

            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(2, probes)
        }
}
