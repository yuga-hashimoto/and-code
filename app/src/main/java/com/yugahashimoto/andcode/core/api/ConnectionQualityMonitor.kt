package com.yugahashimoto.andcode.core.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.system.measureTimeMillis

enum class ConnectionStatus {
    EXCELLENT,
    GOOD,
    FAIR,
    POOR,
    DISCONNECTED,
    ;

    companion object {
        fun fromLatency(latencyMs: Long): ConnectionStatus =
            when {
                latencyMs < 100L -> EXCELLENT
                latencyMs < 300L -> GOOD
                latencyMs < 1000L -> FAIR
                else -> POOR
            }
    }
}

data class ConnectionQuality(
    val latencyMs: Long = 0L,
    val tokensPerSecond: Double = 0.0,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
)

class ConnectionQualityMonitor(
    private val scope: CoroutineScope,
    private val smoothingFactor: Double = DEFAULT_SMOOTHING_FACTOR,
    /**
     * Suspends until the app is back in the foreground. The default no-op keeps every existing
     * test running unattended forever, the way a virtual test clock expects; the real app wires in
     * a wait on [com.yugahashimoto.andcode.core.lifecycle.AppForeground], so a backgrounded chat
     * stops spending battery on a health check nobody can see the result of.
     */
    private val awaitForeground: suspend () -> Unit = {},
    /** The monotonic clock the token rate is measured against; replaced in tests. */
    private val nanoTime: () -> Long = System::nanoTime,
    /** Returns true on metered (cellular) networks so probes back off to conserve mobile data. */
    private val isMeteredNetwork: () -> Boolean = { false },
) {
    private val _quality = MutableStateFlow(ConnectionQuality())
    val quality: StateFlow<ConnectionQuality> = _quality.asStateFlow()

    private val lock = Any()
    private var smoothedLatencyMs: Double = 0.0
    private var hasLatencySample = false
    private var smoothedTokensPerSecond: Double = 0.0
    private var hasTokenSample = false
    private var streamTokenCount = 0L
    private var streamWindowStartNanos = 0L

    fun startMonitoring(healthCheck: suspend () -> Unit) {
        scope.launch {
            while (isActive) {
                awaitForeground()
                probe(healthCheck)
                val intervalMs = if (isMeteredNetwork()) METERED_MONITOR_INTERVAL_MS else MONITOR_INTERVAL_MS
                delay(intervalMs)
            }
        }
    }

    /**
     * Records one streamed delta of [text]. A server sends many tokens in one delta (OpenCode
     * batches 20 to 50 into each), so the delta is counted by an estimate of the tokens it holds,
     * not as one: counting deltas showed "chunks per second", a small fraction of the real speed.
     */
    fun recordStreamText(text: String) {
        val tokens = estimateTokens(text)
        if (tokens == 0) return
        val nowNanos = nanoTime()
        synchronized(lock) {
            if (streamTokenCount == 0L) {
                streamWindowStartNanos = nowNanos
            }
            streamTokenCount += tokens
            val elapsedSeconds = (nowNanos - streamWindowStartNanos) / NANOS_PER_SECOND
            if (elapsedSeconds < TOKEN_RATE_WINDOW_SECONDS) return
            val instantaneousRate = streamTokenCount / elapsedSeconds
            smoothedTokensPerSecond =
                if (!hasTokenSample) {
                    hasTokenSample = true
                    instantaneousRate
                } else {
                    smoothingFactor * instantaneousRate + (1.0 - smoothingFactor) * smoothedTokensPerSecond
                }
            streamTokenCount = 0L
            streamWindowStartNanos = nowNanos
            _quality.update { it.copy(tokensPerSecond = smoothedTokensPerSecond) }
        }
    }

    private suspend fun probe(healthCheck: suspend () -> Unit) {
        var succeeded = false
        val elapsedMs =
            measureTimeMillis {
                try {
                    healthCheck()
                    succeeded = true
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Throwable) {
                    succeeded = false
                }
            }
        if (succeeded) {
            recordLatency(elapsedMs)
        } else {
            _quality.update { it.copy(status = ConnectionStatus.DISCONNECTED) }
        }
    }

    private fun recordLatency(latencyMs: Long) {
        synchronized(lock) {
            smoothedLatencyMs =
                if (!hasLatencySample) {
                    hasLatencySample = true
                    latencyMs.toDouble()
                } else {
                    smoothingFactor * latencyMs + (1.0 - smoothingFactor) * smoothedLatencyMs
                }
            val roundedLatency = smoothedLatencyMs.toLong()
            _quality.update {
                it.copy(
                    latencyMs = roundedLatency,
                    status = ConnectionStatus.fromLatency(roundedLatency),
                )
            }
        }
    }

    companion object {
        /**
         * Roughly how many tokens [text] holds, without the model's tokenizer: about four
         * characters of Latin script per token, and one per character of other scripts (CJK text
         * runs close to a token per character). Good enough for a speed readout, not for billing.
         */
        internal fun estimateTokens(text: String): Int {
            if (text.isEmpty()) return 0
            var latin = 0
            var other = 0
            text.forEach { char -> if (char.code < LATIN_LIMIT) latin++ else other++ }
            val estimate = (latin + CHARS_PER_LATIN_TOKEN - 1) / CHARS_PER_LATIN_TOKEN + other
            return estimate.coerceAtLeast(1)
        }

        private const val LATIN_LIMIT = 0x0250
        private const val CHARS_PER_LATIN_TOKEN = 4
        private const val MONITOR_INTERVAL_MS = 30_000L
        private const val METERED_MONITOR_INTERVAL_MS = 120_000L
        private const val DEFAULT_SMOOTHING_FACTOR = 0.3
        private const val TOKEN_RATE_WINDOW_SECONDS = 1.0
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
