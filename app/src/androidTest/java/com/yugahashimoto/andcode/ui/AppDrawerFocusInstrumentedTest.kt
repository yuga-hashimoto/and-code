package com.yugahashimoto.andcode.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The drawer is built after the first frame, when someone may already be typing in the chat. */
@RunWith(AndroidJUnit4::class)
class AppDrawerFocusInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var built by mutableStateOf(false)
    private var open by mutableStateOf(false)

    @Test
    fun buildingTheClosedDrawerLeavesTheInputFocused() {
        showInputAndDrawer()
        composeRule.onNodeWithTag("input").performClick().assertIsFocused()

        composeRule.runOnIdle { built = true }

        composeRule.onNodeWithTag("input").assertIsFocused()
    }

    @Test
    fun closingTheDrawerTakesTheFocusAway() {
        built = true
        open = true
        showInputAndDrawer()
        composeRule.onNodeWithTag("input").performClick().assertIsFocused()

        composeRule.runOnIdle { open = false }

        composeRule.onNodeWithTag("input").assertIsNotFocused()
    }

    private fun showInputAndDrawer() {
        composeRule.setContent {
            AndCodeTheme {
                Column {
                    BasicTextField(value = "", onValueChange = {}, modifier = Modifier.testTag("input"))
                    if (built) {
                        AppDrawerContent(
                            recentSessions = emptyList(),
                            workspaces = emptyList(),
                            selectedWorkspacePath = null,
                            onNewChat = {},
                            onSelectProject = {},
                            onOpenSession = { _, _, _ -> },
                            onNavigate = {},
                            drawerOpen = open,
                        )
                    }
                }
            }
        }
    }
}
