package com.yugahashimoto.andcode.feature.wakeword

/**
 * Guards the gap between `startForegroundService()` and the service's `startForeground()`.
 *
 * Calling `stopService()` in that gap makes Android kill the app with
 * `ForegroundServiceDidNotStartInTimeException`, so a stop waits until the service has been
 * promoted and the service stops itself instead.
 *
 * Nothing clears this when a service is destroyed: a restart destroys the old instance after the
 * next start was requested, and forgetting that start would bring the crash back.
 */
class PendingServiceStart {
    private var pending = false
    private var stopRequested = false
    private var stopAfterPromotion = false

    @Synchronized
    fun requestStart() {
        pending = true
        stopRequested = false
        stopAfterPromotion = false
    }

    @Synchronized
    fun startFailed() {
        pending = false
        stopRequested = false
        stopAfterPromotion = false
    }

    /** True when `stopService()` may run now; while a start is pending it remembers the stop. */
    @Synchronized
    fun requestStop(): Boolean {
        if (!pending) return true
        stopRequested = true
        return false
    }

    /**
     * Marks the pending start promoted and returns whether a stop arrived while it was pending.
     * The answer is kept, not consumed, because `onCreate` and `onStartCommand` both ask; only a
     * later start cancels it, so the service then stays running.
     */
    @Synchronized
    fun promoted(): Boolean {
        if (pending) {
            pending = false
            if (stopRequested) {
                stopAfterPromotion = true
                stopRequested = false
            }
        }
        return stopAfterPromotion
    }
}
