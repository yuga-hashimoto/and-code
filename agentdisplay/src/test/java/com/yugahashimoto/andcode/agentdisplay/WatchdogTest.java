package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WatchdogTest {
    private static final long TIMEOUT = 30_000L;

    @Test
    public void defaultsToThirtySeconds() {
        assertEquals(30_000L, Watchdog.DEFAULT_TIMEOUT_MILLIS);
    }

    @Test
    public void expiresExactlyAtTheDeadlineWithoutAnyPing() {
        Watchdog watchdog = new Watchdog(TIMEOUT, 1_000L);
        assertFalse(watchdog.isExpired(1_000L));
        assertFalse(watchdog.isExpired(30_999L));
        assertTrue(watchdog.isExpired(31_000L));
    }

    @Test
    public void aPingPushesTheDeadlineOut() {
        Watchdog watchdog = new Watchdog(TIMEOUT, 0L);
        watchdog.ping(10_000L);
        watchdog.ping(20_000L);
        assertFalse(watchdog.isExpired(49_999L));
        assertTrue(watchdog.isExpired(50_000L));
    }

    @Test
    public void aClockThatMovesBackwardsDoesNotExtendTheDeadline() {
        Watchdog watchdog = new Watchdog(TIMEOUT, 10_000L);
        watchdog.ping(5_000L);
        assertTrue(watchdog.isExpired(40_000L));
    }

    @Test
    public void reportsTheTimeLeftAndNeverGoesNegative() {
        Watchdog watchdog = new Watchdog(TIMEOUT, 0L);
        assertEquals(30_000L, watchdog.remainingMillis(0L));
        assertEquals(5_000L, watchdog.remainingMillis(25_000L));
        assertEquals(0L, watchdog.remainingMillis(90_000L));
    }

    @Test
    public void rejectsANonPositiveTimeout() {
        assertThrows(IllegalArgumentException.class, () -> new Watchdog(0L, 0L));
    }
}
