package com.yugahashimoto.andcode.feature.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleExecutionCoordinatorTest {
    @Test
    fun `different schedules can run at the same time`() {
        val coordinator = ScheduleExecutionCoordinator()

        assertTrue(coordinator.tryStart("first", 1))
        assertTrue(coordinator.tryStart("second", 2))
        assertEquals(null, coordinator.finish("first"))
        assertEquals(2, coordinator.finish("second"))
    }

    @Test
    fun `same schedule cannot be started twice`() {
        val coordinator = ScheduleExecutionCoordinator()

        assertTrue(coordinator.tryStart("same", 1))
        assertFalse(coordinator.tryStart("same", 2))
        assertEquals(2, coordinator.finish("same"))
        assertTrue(coordinator.tryStart("same", 3))
    }

    @Test
    fun `execution state is not shared between sessions`() {
        val first = ScheduleExecutionState()
        val second = ScheduleExecutionState()

        first.streamFailure = "first failure"
        first.lastProgressAt = 1L

        assertNotSame(first, second)
        assertNotEquals(first.streamFailure, second.streamFailure)
        assertNotEquals(first.lastProgressAt, second.lastProgressAt)
    }
}

// The foreground service answers every start, but a start that names no schedule must not stop a
// service other schedules are still using. These are the decisions that used to live inline in the
// Service and could only be exercised on a device.
class ScheduleForegroundDecisionTest {
    @Test
    fun `a start without a schedule stops only when no run is active`() {
        val coordinator = ScheduleExecutionCoordinator()

        coordinator.noteStart(4)
        assertEquals(4, coordinator.startIdToStopWhenIdle())

        assertTrue(coordinator.tryStart("first", 5))
        assertEquals(null, coordinator.startIdToStopWhenIdle())

        assertEquals(5, coordinator.finish("first"))
        coordinator.noteStart(6)
        assertEquals(6, coordinator.startIdToStopWhenIdle())
    }

    /**
     * A start is handled on main while the last run finishes on a worker. The worker sees no active
     * run and the new start's id, so the stop has to be decided again on main, after the new run
     * has registered.
     */
    @Test
    fun `a run registered after the previous one finished keeps the service`() {
        val coordinator = ScheduleExecutionCoordinator()
        assertTrue(coordinator.tryStart("first", 1))

        coordinator.noteStart(2)
        assertEquals(2, coordinator.finish("first"))
        assertTrue(coordinator.tryStart("second", 2))

        assertEquals(null, coordinator.startIdToStopWhenIdle())
    }

    @Test
    fun `only the newest start id is returned once the last run finishes`() {
        val coordinator = ScheduleExecutionCoordinator()

        assertTrue(coordinator.tryStart("first", 1))
        assertTrue(coordinator.tryStart("second", 2))
        assertEquals(null, coordinator.finish("first"))

        // A newer start of the same schedule was rejected as overlapping but still carries the
        // newest service start id: finishing the older run must not stop that newer start.
        assertFalse(coordinator.tryStart("second", 3))
        assertEquals(3, coordinator.finish("second"))
    }
}
