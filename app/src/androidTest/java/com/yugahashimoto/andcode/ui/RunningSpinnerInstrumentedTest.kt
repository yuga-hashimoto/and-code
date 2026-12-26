package com.yugahashimoto.andcode.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.ui.components.RunningSpinner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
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

    private var draws = 0

    @Before
    fun stopClock() {
        composeRule.mainClock.autoAdvance = false
    }

    @Test
    fun theRingIsDrawnAboutTwelveTimesASecond() {
        composeRule.setContent { RunningSpinner(Modifier.drawBehind { draws++ }) }

        assertTurns(drawsInOneSecond())
    }

    @Test
    fun theRingStandsStillInTheClosedDrawerAndTurnsInTheOpenOne() {
        val drawer = DrawerState(DrawerValue.Closed)
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            scope = rememberCoroutineScope()
            ModalNavigationDrawer(
                drawerState = drawer,
                drawerContent = { ModalDrawerSheet { RunningSpinner(Modifier.drawBehind { draws++ }) } },
            ) {
                Box(Modifier.fillMaxSize())
            }
        }

        assertEquals(0, drawsInOneSecond())

        composeRule.runOnUiThread { scope.launch { drawer.snapTo(DrawerValue.Open) } }
        assertTurns(drawsInOneSecond())

        composeRule.runOnUiThread { scope.launch { drawer.snapTo(DrawerValue.Closed) } }
        assertEquals(0, drawsInOneSecond())
    }

    private fun assertTurns(draws: Int) = assertTrue("drawn $draws times in a second", draws in 10..15)

    private fun drawsInOneSecond(): Int {
        advanceFrames(10)
        draws = 0
        advanceFrames(62)
        return draws
    }

    private fun advanceFrames(count: Int) =
        repeat(count) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
}
