package com.yugahashimoto.andcode.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatVoiceInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun runningComposerReplacesStopWithSendAndOffersOneShotSteering() {
        val content = mutableStateOf(false)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val stop = composeRule.onNodeWithContentDescription(context.getString(R.string.stop_run))
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send_description))
        composeRule.setContent {
            ComposerAction(true, content.value, true, false, onSend = {
                org.junit.Assert.assertEquals(SendBehavior.STEER, it)
                content.value = false
            }, onAbort = {})
        }
        stop.assertIsDisplayed()
        send.assertDoesNotExist()
        composeRule.runOnIdle { content.value = true }
        stop.assertDoesNotExist()
        send.performTouchInput { longClick() }
        composeRule.onNodeWithText(context.getString(R.string.send_behavior_steer)).performClick()
        stop.assertIsDisplayed()
        send.assertDoesNotExist()
    }

    @Test
    fun listeningComposerShowsTranscriptWithoutWaveform() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val screenState =
            mutableStateOf(
                ChatUiState(
                    isListening = true,
                    partialText = "こんにちは",
                ),
            )

        composeRule.setContent {
            ChatHomeScreen(
                state = screenState.value,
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

        composeRule.onNodeWithText(context.getString(R.string.voice_state_listening)).assertIsDisplayed()
        composeRule.onNodeWithTag("chat-message-input").assertTextContains("こんにちは")
        composeRule.onNodeWithTag("chat-voice-waveform").assertDoesNotExist()
        // In English the overlay's placeholder and the composer's state label are the same
        // "Listening…", so count nodes: only the label may carry that text while a transcript shows.
        val placeholder = context.getString(R.string.voice_listening_placeholder)
        val label = context.getString(R.string.voice_state_listening)
        composeRule.onAllNodesWithText(placeholder).assertCountEquals(if (placeholder == label) 1 else 0)

        screenState.value = ChatUiState(isSpeechProcessing = true)

        composeRule.onNodeWithTag("chat-voice-processing").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.processing)).assertIsDisplayed()
    }
}
