package com.yugahashimoto.andcode.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DrawerBackInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var showScreenWithBackHandler by mutableStateOf(false)
    private var screenBackCount = 0

    @Test
    fun backClosesTheOpenDrawer() {
        setDrawerContent(DrawerState(DrawerValue.Open))
        composeRule.onNodeWithTag("drawer-content").assertIsDisplayed()

        pressBack()

        composeRule.onNodeWithTag("drawer-content").assertIsNotDisplayed()
        assertFalse(composeRule.activity.isFinishing)
    }

    @Test
    fun backClosesTheDrawerBeforeTheScreenBehindItHandlesBack() {
        val openDrawer = setDrawerContent(DrawerState(DrawerValue.Closed))
        composeRule.runOnIdle { showScreenWithBackHandler = true }
        composeRule.waitForIdle()
        openDrawer()
        composeRule.onNodeWithTag("drawer-content").assertIsDisplayed()

        pressBack()

        composeRule.onNodeWithTag("drawer-content").assertIsNotDisplayed()
        assertEquals(0, screenBackCount)

        pressBack()

        assertEquals(1, screenBackCount)
    }

    @Test
    fun backClosesTheDrawerWhileItIsStillOpening() {
        val drawerState = DrawerState(DrawerValue.Closed)
        val openDrawer = setDrawerContent(drawerState)
        composeRule.mainClock.autoAdvance = false
        openDrawer()
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.runOnUiThread {
            assertTrue(drawerState.isAnimationRunning)
            assertFalse(drawerState.isOpen)
        }

        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("drawer-content").assertIsNotDisplayed()
        assertFalse(composeRule.activity.isFinishing)
    }

    /** Returns a function that opens the drawer. */
    private fun setDrawerContent(drawerState: DrawerState): () -> Unit {
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            scope = rememberCoroutineScope()
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ModalDrawerSheet {
                        Text("Drawer", modifier = Modifier.testTag("drawer-content"))
                    }
                },
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (showScreenWithBackHandler) {
                        BackHandler { screenBackCount++ }
                    }
                }
            }
            CloseDrawerOnBack(drawerState, onClose = { scope.launch { drawerState.close() } })
        }
        composeRule.waitForIdle()
        return {
            composeRule.runOnUiThread { scope.launch { drawerState.open() } }
            if (composeRule.mainClock.autoAdvance) composeRule.waitForIdle()
        }
    }

    private fun pressBack() {
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }
}
