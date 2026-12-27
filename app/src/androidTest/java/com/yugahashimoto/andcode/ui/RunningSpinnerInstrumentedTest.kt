package com.yugahashimoto.andcode.ui

import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.ui.components.RunningSpinner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A run can take an hour, so the ring that shows it must not make the app draw every frame. */
@RunWith(AndroidJUnit4::class)
class RunningSpinnerInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** How often the window was shown again, and how often the ring's place in it was drawn again. */
    private var frames = 0
    private var draws = 0

    @Before
    fun stopClock() {
        composeRule.mainClock.autoAdvance = false
    }

    @Test
    fun theRingTurnsAboutTwelveTimesASecondWithoutBeingDrawnAgain() {
        composeRule.setContent { CountedRing() }

        assertTurns(framesInOneSecond())
        assertEquals(0, draws)
    }

    @Test
    fun everyStepOfTheRingCanBeSeen() {
        composeRule.setContent { CountedRing() }
        advanceFrames(10)

        val pictures =
            List(12) {
                composeRule.mainClock.advanceTimeBy(80)
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("ring").captureToImage().toPixelMap().buffer.toList()
            }

        assertEquals(pictures.size, pictures.distinct().size)
        assertFalse("the ring is empty", pictures.any { it.distinct().size == 1 })
    }

    @Test
    fun theRingStandsStillInTheClosedDrawerAndTurnsInTheOpenOne() {
        val drawer = DrawerState(DrawerValue.Closed)
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            scope = rememberCoroutineScope()
            ModalNavigationDrawer(
                drawerState = drawer,
                drawerContent = { ModalDrawerSheet { CountedRing() } },
            ) {
                Box(Modifier.fillMaxSize())
            }
        }

        assertEquals(0, framesInOneSecond())

        composeRule.runOnUiThread { scope.launch { drawer.snapTo(DrawerValue.Open) } }
        assertTurns(framesInOneSecond())

        composeRule.runOnUiThread { scope.launch { drawer.snapTo(DrawerValue.Closed) } }
        assertEquals(0, framesInOneSecond())
    }

    @Composable
    private fun CountedRing() {
        val view = LocalView.current
        DisposableEffect(view) {
            val count = ViewTreeObserver.OnDrawListener { frames++ }
            view.viewTreeObserver.addOnDrawListener(count)
            onDispose { view.viewTreeObserver.removeOnDrawListener(count) }
        }
        RunningSpinner(Modifier.testTag("ring").drawBehind { draws++ })
    }

    private fun assertTurns(frames: Int) = assertTrue("shown $frames times in a second", frames in 10..15)

    private fun framesInOneSecond(): Int {
        advanceFrames(10)
        frames = 0
        draws = 0
        advanceFrames(62)
        return frames
    }

    private fun advanceFrames(count: Int) =
        repeat(count) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
}
