package com.yugahashimoto.andcode.feature.chat

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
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
class MessageActionsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var toolbar: TextToolbar

    private fun showMessage(
        text: String,
        isUser: Boolean = false,
    ) {
        val reply = ChatMessage(isUser = isUser, parts = listOf(ChatPart.Text("part", text)))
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
    }

    @Test
    fun tappingInsideEmptyComposerDismissesPasteMenuAndKeepsFocus() {
        showMessage("Question", isUser = true)
        val input = composeRule.onNodeWithTag("chat-message-input")
        input.performTouchInput { click() }
        repeat(2) {
            input.performTouchInput { longClick(center.copy(x = 5f)) }
            composeRule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
            input.performTouchInput { click(center.copy(x = center.x * 1.5f)) }
            composeRule.runOnIdle { assertTrue(toolbar.status == TextToolbarStatus.Hidden) }
            input.assertIsFocused()
        }
        input.performTextInput("draft")
        input.assertTextContains("draft")
    }

    @Test
    fun dismissingMenuInsideComposerUsesTappedCursorPosition() {
        showMessage("Question", isUser = true)
        val input = composeRule.onNodeWithTag("chat-message-input")
        input.performTextInput("draft")
        input.performTouchInput { longClick(center.copy(x = center.x * 1.5f)) }
        composeRule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
        input.performTouchInput { click(center.copy(x = 1f)) }
        composeRule.runOnIdle { assertTrue(toolbar.status == TextToolbarStatus.Hidden) }
        input.assertIsFocused().performTextInput("!")
        input.assertTextContains("!draft")
    }

    @Test
    fun tappingChatDismissesComposerToolbarWithoutLosingDraftOrFocus() {
        showMessage("Question", isUser = true)
        val input = composeRule.onNodeWithTag("chat-message-input")
        input.performTextInput("draft")
        input.performTouchInput { longClick(center.copy(x = 5f)) }
        composeRule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
        assertFalse(input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].collapsed)

        composeRule.onNodeWithText("Question", useUnmergedTree = true).performTouchInput { click() }

        // A transient Hidden state before the collapsed selection is laid out is insufficient.
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertTrue(toolbar.status == TextToolbarStatus.Hidden) }
        input.assertIsFocused().assertTextContains("draft")
        assertTrue(input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].collapsed)
        input.performTextInput("!")
        input.assertTextContains("draft!")
    }

    @Test
    fun tappingChatClosesMenuWithCollapsedCursorAndKeepsEditing() {
        showMessage("Question", isUser = true)
        val input = composeRule.onNodeWithTag("chat-message-input")
        input.performTextInput("abc")
        input.performTouchInput { longClick(center.copy(x = center.x * 1.5f)) }
        composeRule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
        assertTrue(input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].collapsed)

        composeRule.onNodeWithText("Question", useUnmergedTree = true).performTouchInput { click() }

        composeRule.runOnIdle { assertTrue(toolbar.status == TextToolbarStatus.Hidden) }
        input.assertIsFocused().performTextInput("d")
        input.assertTextContains("abcd")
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

    @Test
    fun tappingMarkdownImageOpensOnlyViewer() {
        showMessage("![Diagram](diagram.png)")
        composeRule.onNodeWithTag("chat-image-thumbnail").performTouchInput { click() }
        composeRule.onNodeWithTag("chat-image-viewer").assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertDoesNotExist()
    }

    @Test
    fun longPressOnMarkdownImageOpensActions() {
        showMessage("![Diagram](diagram.png)")
        composeRule.onNodeWithTag("chat-image-thumbnail").performTouchInput { longClick() }
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertIsDisplayed()
    }

    private fun assertLongPressOpensActions(text: String) {
        composeRule.onNodeWithText(text, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown)).assertIsDisplayed()
    }

    @Test
    fun selectingReplyOpensSheetOnlyAfterChoosingMessageActions() {
        val text = "Selection here"
        showMessage(text)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val original = automation.serviceInfo
        val label = composeRule.activity.getString(R.string.message_actions)
        val sheet = composeRule.onNodeWithText(composeRule.activity.getString(R.string.action_copy_markdown))

        // The floating toolbar is in a separate window outside the Compose semantics tree.
        fun action() =
            automation.windows.firstNotNullOfOrNull { window ->
                window.root?.findAccessibilityNodeInfosByText(label)?.firstOrNull { it.text?.toString() == label }
            }

        try {
            automation.serviceInfo =
                automation.serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
            composeRule.onNodeWithText(text, useUnmergedTree = true).performTouchInput { longClick() }
            composeRule.waitUntil(5_000) { action() != null }
            sheet.assertDoesNotExist()
            val button = generateSequence(action()) { it.parent }.first { it.isClickable }
            check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            composeRule.waitUntil(5_000) { action() == null }
            sheet.assertIsDisplayed()
        } finally {
            automation.serviceInfo = original
        }
    }
}
