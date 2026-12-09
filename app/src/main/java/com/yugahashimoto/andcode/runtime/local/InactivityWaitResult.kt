package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

internal enum class InactivityWaitResult {
    /** The awaited work finished. */
    FINISHED,

    /** The progress probe did not change for the whole inactivity limit. */
    STALLED,

    /** The work was still making progress, but the overall cap ran out. */
    CAP_REACHED,
}

/**
 * Waits for long-running work without a fixed deadline.
 *
 * A fixed `waitFor(10, MINUTES)` failed the Debian install on slow phones even though dpkg was
 * still unpacking packages: under PRoot a package takes seconds, so a few hundred of them take
 * longer than any timeout that is also short enough to catch a genuine hang. Progress is what
 * distinguishes the two, so the wait only gives up when [progress] (the install log's length)
 * has not changed for [inactivityLimitMs], and, as a backstop against output that never stops,
 * after [overallCapMs].
 *
 * @param awaitFinished blocks for at most the given milliseconds and returns true once the work is done.
 * @param isActive checked before and after each poll so cancelling the caller aborts promptly.
 */
internal fun waitWhileProgressing(
    awaitFinished: (pollMs: Long) -> Boolean,
    progress: () -> Long,
    nowMs: () -> Long,
    inactivityLimitMs: Long,
    overallCapMs: Long,
    pollMs: Long = DEFAULT_POLL_MS,
    isActive: () -> Boolean = { true },
): InactivityWaitResult {
    val start = nowMs()
    var lastProgress = progress()
    var lastProgressAt = start
    while (true) {
        if (!isActive()) throw CancellationException(WAIT_CANCELLED_MESSAGE)
        if (awaitFinished(pollMs)) return InactivityWaitResult.FINISHED
        if (!isActive()) throw CancellationException(WAIT_CANCELLED_MESSAGE)
        val now = nowMs()
        val current = progress()
        if (current != lastProgress) {
            lastProgress = current
            lastProgressAt = now
        }
        if (now - start >= overallCapMs) return InactivityWaitResult.CAP_REACHED
        if (now - lastProgressAt >= inactivityLimitMs) return InactivityWaitResult.STALLED
    }
}

/** Process flavour of [waitWhileProgressing]: [progress] is typically the length of the file the process logs to. */
internal fun Process.waitWhileProgressing(
    progress: () -> Long,
    inactivityLimitMs: Long = INSTALL_INACTIVITY_LIMIT_MS,
    overallCapMs: Long = INSTALL_OVERALL_CAP_MS,
    isActive: () -> Boolean = { true },
): InactivityWaitResult =
    waitWhileProgressing(
        awaitFinished = { pollMs -> waitFor(pollMs, TimeUnit.MILLISECONDS) },
        progress = progress,
        nowMs = { System.nanoTime() / 1_000_000L },
        inactivityLimitMs = inactivityLimitMs,
        overallCapMs = overallCapMs,
        isActive = isActive,
    )

private const val DEFAULT_POLL_MS = 1_000L
private const val WAIT_CANCELLED_MESSAGE = "Wait cancelled"
internal const val INSTALL_INACTIVITY_LIMIT_MS = 10L * 60_000L
internal const val INSTALL_OVERALL_CAP_MS = 90L * 60_000L
