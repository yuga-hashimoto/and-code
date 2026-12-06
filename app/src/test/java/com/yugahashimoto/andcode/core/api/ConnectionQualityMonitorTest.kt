package com.yugahashimoto.andcode.core.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Covers the foreground gate added to the 30 s probe loop: a backgrounded chat has nobody to show
 * the result to, so the loop must park on `awaitForeground` rather than keep polling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionQualityMonitorTest {
    @Test
    fun `probe loop parks until the app is back in the foreground`() =
        runTest {
            // The probe loop runs forever by design, so it is launched on its own scope - cancelled
            // by hand at the end - rather than runTest's own, which requires every coroutine it
            // launches to have completed once the test body returns.
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var probes = 0
            val foreground = CompletableDeferred<Unit>()
            val monitor = ConnectionQualityMonitor(scope = scope, awaitForeground = { foreground.await() })
            try {
                monitor.startMonitoring { probes++ }
                // Long past the probe interval: with nobody resolving the gate, no probe may fire.
                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(0, probes)

                foreground.complete(Unit)
                runCurrent()
                assertEquals(1, probes)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `default gate never parks the probe loop`() =
        runTest {
            // The no-op default is what keeps every other test - which never wires a gate - polling
            // on its virtual clock exactly as before this change: the very first probe must not
            // wait on anything.
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var probes = 0
            val monitor = ConnectionQualityMonitor(scope = scope)
            try {
                monitor.startMonitoring { probes++ }
                runCurrent()

                assertEquals(1, probes)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `estimates tokens from the delta's text, not one per delta`() {
        assertEquals(0, ConnectionQualityMonitor.estimateTokens(""))
        assertEquals(1, ConnectionQualityMonitor.estimateTokens("a"))
        assertEquals(1, ConnectionQualityMonitor.estimateTokens("abcd"))
        assertEquals(2, ConnectionQualityMonitor.estimateTokens("abcde"))
        assertEquals(25, ConnectionQualityMonitor.estimateTokens("x".repeat(100)))
        assertEquals(5, ConnectionQualityMonitor.estimateTokens("こんにちは"))
    }

    @Test
    fun `rate counts the tokens a delta holds, so batched deltas read at the real speed`() =
        runTest {
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var now = 0L
            val monitor = ConnectionQualityMonitor(scope = scope, nanoTime = { now })
            try {
                // Three deltas of 200 Latin characters (50 tokens each) across one second: the
                // window closes at 150 tokens per second, not 3 deltas per second.
                monitor.recordStreamText("x".repeat(200))
                now = 500_000_000L
                monitor.recordStreamText("x".repeat(200))
                now = 1_000_000_000L
                monitor.recordStreamText("x".repeat(200))

                assertEquals(150.0, monitor.quality.value.tokensPerSecond, 0.001)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `an empty delta is not counted`() =
        runTest {
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var now = 0L
            val monitor = ConnectionQualityMonitor(scope = scope, nanoTime = { now })
            try {
                monitor.recordStreamText("")
                now = 2_000_000_000L
                monitor.recordStreamText("")

                assertEquals(0.0, monitor.quality.value.tokensPerSecond, 0.0)
            } finally {
                scope.cancel()
            }
        }
}
