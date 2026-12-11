package com.yugahashimoto.andcode.agentdisplay;

/**
 * Decides when the helper has been left alone for too long.
 *
 * <p>AndCode pings every 10 seconds while the mode is on. When AndCode is killed, or Wireless
 * Debugging drops, the pings stop, and nobody is left who could send {@code stop}. After
 * {@code timeoutMillis} of silence the helper therefore releases the display and exits by itself.
 *
 * <p>Time is passed in, from a monotonic clock, so tests need no sleeping. The clock starts when
 * the watchdog is created, not at the first ping: a helper whose launcher died before it ever
 * pinged must also go away.
 */
final class Watchdog {
    static final long DEFAULT_TIMEOUT_MILLIS = 30_000L;

    private final long timeoutMillis;
    private long lastSeenMillis;

    Watchdog(long timeoutMillis, long nowMillis) {
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive");
        }
        this.timeoutMillis = timeoutMillis;
        this.lastSeenMillis = nowMillis;
    }

    /** Records a sign of life. A clock that moved backwards is ignored rather than extending the deadline. */
    synchronized void ping(long nowMillis) {
        if (nowMillis > lastSeenMillis) {
            lastSeenMillis = nowMillis;
        }
    }

    synchronized boolean isExpired(long nowMillis) {
        return nowMillis - lastSeenMillis >= timeoutMillis;
    }

    /** Time left before {@link #isExpired}, never negative. */
    synchronized long remainingMillis(long nowMillis) {
        return Math.max(0L, timeoutMillis - (nowMillis - lastSeenMillis));
    }
}
