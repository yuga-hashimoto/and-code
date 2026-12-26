package com.yugahashimoto.andcode.ui.components

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RunningSpinnerTest {
    @Test
    fun `the ring moves one step at the time it said, and not before`() {
        for (now in 0L..2_000L) {
            val pause = millisToNextSpinnerStep(now)

            assertEquals(spinnerStep(now), spinnerStep(now + pause - 1))
            assertEquals((spinnerStep(now) + 1) % 12, spinnerStep(now + pause))
        }
    }

    @Test
    fun `a round takes about a second`() {
        assertEquals((0..11) + 0, (0L..960L step 80).map(::spinnerStep))
    }

    @Test
    fun `the ring asks for one frame per step`() =
        runTest {
            val screen = Screen(this)
            val steps = mutableListOf<Int>()
            val ring = launch(screen) { turnSpinner { steps += it } }

            advanceTimeBy(1_920)
            ring.cancel()

            assertEquals((0..11) + (0..11), steps)
            assertEquals(steps.size, screen.frames)
        }

    @Test
    fun `the ring follows the switch that turns the phone's animations off`() =
        runTest {
            val screen = Screen(this)
            val phone = Animations()
            val ring = launch(screen + phone) { turnSpinner {} }

            fun framesInOneSecondWith(scale: Float): Int {
                phone.scaleFactor = scale
                Snapshot.sendApplyNotifications()
                advanceTimeBy(100)
                val before = screen.frames
                advanceTimeBy(960)
                return screen.frames - before
            }

            assertEquals(listOf(0, 12, 0, 12), listOf(0f, 1f, 0f, 0.5f).map(::framesInOneSecondWith))
            ring.cancel()
        }

    /** Shows a frame every 16 ms to those who ask for one. */
    private class Screen(private val test: TestScope) : MonotonicFrameClock {
        var frames = 0

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            frames++
            delay(16 - test.currentTime % 16)
            return onFrame(test.currentTime * 1_000_000)
        }
    }

    private class Animations : MotionDurationScale {
        override var scaleFactor by mutableFloatStateOf(1f)
    }
}
