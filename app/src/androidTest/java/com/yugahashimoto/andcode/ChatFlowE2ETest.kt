package com.yugahashimoto.andcode

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test

class ChatFlowE2ETest {
    @get:Rule(order = 0)
    val onboardedApp = OnboardedAppRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appLaunchesAndDisplaysContent() {
        composeTestRule.onNodeWithTag("chat-message-input")
            .assertIsDisplayed()
    }

    @Test
    fun chatInputFieldExists() {
        composeTestRule.onNodeWithTag("chat-message-input")
            .assertExists()
    }

    @Test
    fun canTypeTextInChatInput() {
        composeTestRule.onNodeWithTag("chat-message-input")
            .performTextInput("Hello OpenCode")

        composeTestRule.onNodeWithText("Hello OpenCode")
            .assertIsDisplayed()
    }

    /** The closed drawer is built a moment after the start, so opening it sooner has to build it too. */
    @Test
    fun drawerOpenedRightAfterTheStartHasItsContent() {
        val activity = composeTestRule.activity
        val settings = composeTestRule.onNodeWithText(activity.getString(R.string.nav_settings))
        settings.assertDoesNotExist()

        composeTestRule.onNodeWithContentDescription(activity.getString(R.string.menu_description))
            .performClick()

        settings.assertIsDisplayed()
    }
}
