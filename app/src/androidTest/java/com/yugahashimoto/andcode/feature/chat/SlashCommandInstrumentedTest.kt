package com.yugahashimoto.andcode.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The composer's built-in slash commands run in the app instead of going to the agent (#758). */
@RunWith(AndroidJUnit4::class)
class SlashCommandInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val sent = mutableListOf<String>()
    private var newChats = 0

    private fun showScreen() {
        composeRule.setContent {
            ChatHomeScreen(
                state = ChatUiState(),
                providers = emptyList(),
                agents = emptyList(),
                selectedProviderId = null,
                selectedModelId = null,
                selectedAgentId = null,
                runtimeTargets = emptyList(),
                selectedRuntimeId = null,
                onSelectRuntime = {},
                onSelectModel = { _, _ -> },
                onSelectAgent = {},
                onSelectQuestionAnswer = { _, _, _ -> },
                onSubmitQuestion = {},
                onSendMessage = { sent += it },
                onPermission = { _, _, _ -> },
                onAbort = {},
                onMic = {},
                onNewChat = { newChats++ },
                onOpenLocalSetup = {},
                onOpenRemoteSetup = {},
                onOpenDrawer = {},
            )
        }
    }

    @Test
    fun sendingTypedHelpShowsTheCommandListInsteadOfSendingIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        showScreen()

        composeRule.onNodeWithTag("chat-message-input").performTextInput("/help")
        composeRule.onNodeWithContentDescription(context.getString(R.string.send_description)).performClick()

        composeRule.onNodeWithText(context.getString(R.string.slash_help_title)).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), sent) }
    }

    @Test
    fun pickingNewFromThePopupStartsANewChat() {
        showScreen()

        composeRule.onNodeWithTag("chat-message-input").performTextInput("/ne")
        composeRule.onNodeWithText("/new").performClick()

        composeRule.runOnIdle {
            assertEquals(1, newChats)
            assertEquals(emptyList<String>(), sent)
        }
    }
}
