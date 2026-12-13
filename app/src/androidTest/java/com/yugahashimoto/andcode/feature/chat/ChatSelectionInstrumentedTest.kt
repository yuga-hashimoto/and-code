package com.yugahashimoto.andcode.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatSelectionInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun tappingEmptyTimelineDismissesReplySelection() {
        val text = "Selection"
        val reply = ChatMessage(isUser = false, parts = listOf(ChatPart.Text("part", text)))
        lateinit var toolbar: TextToolbar
        composeRule.setContent {
            toolbar = LocalTextToolbar.current
            ChatHomeScreen(
                state = ChatUiState(messages = listOf(reply)),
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
                onSendMessage = {},
                onPermission = { _, _, _ -> },
                onAbort = {},
                onMic = {},
                onNewChat = {},
                onOpenLocalSetup = {},
                onOpenRemoteSetup = {},
                onOpenDrawer = {},
            )
        }

        composeRule.onNodeWithText(text, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.runOnIdle { assertEquals(TextToolbarStatus.Shown, toolbar.status) }
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertDoesNotExist()
        composeRule.onNode(hasScrollAction() and hasAnyDescendant(hasText(text)))
            .performTouchInput { click(center) }
        composeRule.runOnIdle { assertEquals(TextToolbarStatus.Hidden, toolbar.status) }
    }
}
