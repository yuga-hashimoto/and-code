package com.yugahashimoto.andcode.agentdisplay;

/**
 * Remembers that the helper was asked to stop, why, and when, and says when waiting politely has
 * gone on too long.
 *
 * <p>Seen on Android 12: {@code LocalServerSocket.close()} does not wake a thread blocked in
 * {@code accept()}. The watchdog fired, closed the socket, and the main thread stayed in
 * {@code accept()} for good, so the display outlived a dropped Wireless Debugging link. Stopping
 * therefore never relies on the accept loop noticing: whoever requests the stop also wakes it, and
 * after {@code graceMillis} a backstop thread cleans up and halts the process regardless.
 *
 * <p>Pure, with the time passed in, so it is unit tested without sockets or sleeping.
 */
final class StopCoordinator {
    static final long DEFAULT_GRACE_MILLIS = 3_000L;

    private final long graceMillis;
    private boolean stopping;
    private String reason = "";
    private long requestedAtMillis;

    StopCoordinator(long graceMillis) {
        if (graceMillis < 0) {
            throw new IllegalArgumentException("graceMillis must not be negative");
        }
        this.graceMillis = graceMillis;
    }

    /** Returns true only for the first request, which is the one that must do the stopping. */
    synchronized boolean request(String why, long nowMillis) {
        if (stopping) {
            return false;
        }
        stopping = true;
        reason = why;
        requestedAtMillis = nowMillis;
        return true;
    }

    synchronized boolean isStopping() {
        return stopping;
    }

    synchronized String reason() {
        return reason;
    }

    /** True once a stop was requested and the process has still not exited {@code graceMillis} later. */
    synchronized boolean forceExitDue(long nowMillis) {
        return stopping && nowMillis - requestedAtMillis >= graceMillis;
    }

    long graceMillis() {
        return graceMillis;
    }
}
