package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StopCoordinatorTest {
    @Test
    public void onlyTheFirstRequestDoesTheStopping() {
        StopCoordinator stop = new StopCoordinator(3_000L);
        assertFalse(stop.isStopping());
        assertTrue(stop.request("no ping for 30 seconds", 1_000L));
        assertFalse(stop.request("stop command", 1_500L));
        assertTrue(stop.isStopping());
        assertEquals("no ping for 30 seconds", stop.reason());
    }

    @Test
    public void forceExitIsNeverDueBeforeAStopWasRequested() {
        assertFalse(new StopCoordinator(3_000L).forceExitDue(1_000_000L));
    }

    @Test
    public void forceExitIsDueExactlyAfterTheGraceTime() {
        StopCoordinator stop = new StopCoordinator(3_000L);
        stop.request("watchdog", 10_000L);
        assertFalse(stop.forceExitDue(10_000L));
        assertFalse(stop.forceExitDue(12_999L));
        assertTrue(stop.forceExitDue(13_000L));
    }

    @Test
    public void aLaterRequestDoesNotMoveTheDeadline() {
        StopCoordinator stop = new StopCoordinator(3_000L);
        stop.request("first", 10_000L);
        stop.request("second", 12_000L);
        assertTrue(stop.forceExitDue(13_000L));
    }

    @Test
    public void rejectsANegativeGrace() {
        assertThrows(IllegalArgumentException.class, () -> new StopCoordinator(-1L));
    }
}
