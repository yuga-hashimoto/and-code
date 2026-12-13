package com.yugahashimoto.andcode.feature.chat

import android.accessibilityservice.AccessibilityServiceInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatSelectionInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun showMessage(
        text: String,
        isUser: Boolean = false,
    ) {
        val reply = ChatMessage(isUser = isUser, parts = listOf(ChatPart.Text("part", text)))
        composeRule.setContent {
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
    }

    @Test
    fun longPressOnUserMessageOpensActions() {
        showMessage("Question", isUser = true)
        assertLongPressOpensActions("Question")
    }

    @Test
    fun longPressOnCodeOpensActions() {
        showMessage("```\nexample\n```")
        assertLongPressOpensActions("example")
    }

    private fun assertLongPressOpensActions(text: String) {
        composeRule.onNodeWithText(text, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertIsDisplayed()
    }

    @Test
    fun tappingEmptyTimelineDismissesReplySelection() {
        val text = "Selection here"
        showMessage(text)
        // The floating ActionMode belongs to a separate Android window, outside Compose semantics.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val original = automation.serviceInfo
        val label = composeRule.activity.getString(R.string.message_actions)

        fun menuVisible() =
            automation.windows.any { window ->
                window.root?.findAccessibilityNodeInfosByText(label)?.isNotEmpty() == true
            }

        try {
            automation.serviceInfo =
                automation.serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
            val reply = composeRule.onNodeWithText(text, useUnmergedTree = true)
            val unselected = reply.captureToImage().asAndroidBitmap()
            reply.performTouchInput { longClick() }
            composeRule.waitUntil(5_000) { menuVisible() }
            // Compare just the static text node so a hidden menu cannot mask a lingering highlight.
            assertFalse(unselected.sameAs(reply.captureToImage().asAndroidBitmap()))
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertDoesNotExist()
            composeRule.onNode(hasScrollAction() and hasAnyDescendant(hasText(text)))
                .performTouchInput { click(center) }
            composeRule.waitUntil(5_000) { !menuVisible() }
            assertTrue(unselected.sameAs(reply.captureToImage().asAndroidBitmap()))
        } finally {
            automation.serviceInfo = original
        }
    }
}
