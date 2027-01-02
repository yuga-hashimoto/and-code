package com.yugahashimoto.andcode.feature.wakeword

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingServiceStartTest {
    @Test
    fun `stopService may run when no start is pending`() {
        val state = PendingServiceStart()

        assertTrue(state.requestStop())
    }

    @Test
    fun `stopService waits for a pending start and reports the stop once promoted`() {
        val state = PendingServiceStart()

        state.requestStart()

        assertFalse(state.requestStop())
        assertTrue(state.promoted())
        assertTrue(state.requestStop())
    }

    @Test
    fun `promotion without a stop keeps the service running`() {
        val state = PendingServiceStart()

        state.requestStart()

        assertFalse(state.promoted())
        assertTrue(state.requestStop())
    }

    @Test
    fun `a later start cancels a remembered stop`() {
        val state = PendingServiceStart()

        state.requestStart()
        assertFalse(state.requestStop())
        state.requestStart()

        assertFalse(state.promoted())
    }

    @Test
    fun `stop then start right after leaves the service running`() {
        val state = PendingServiceStart()

        state.requestStart()
        assertFalse(state.requestStop())
        state.requestStart()

        assertFalse(state.promoted())
        assertTrue(state.requestStop())
    }

    @Test
    fun `a start after promotion still cancels a remembered stop`() {
        val state = PendingServiceStart()

        state.requestStart()
        assertFalse(state.requestStop())
        assertTrue(state.promoted())
        state.requestStart()

        assertFalse(state.promoted())
    }

    @Test
    fun `a failed start leaves nothing pending or remembered`() {
        val state = PendingServiceStart()

        state.requestStart()
        state.startFailed()

        assertTrue(state.requestStop())
        state.requestStart()
        assertFalse(state.promoted())
    }
}
