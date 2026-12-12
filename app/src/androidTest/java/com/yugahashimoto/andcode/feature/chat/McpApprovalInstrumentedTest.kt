package com.yugahashimoto.andcode.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.core.api.McpElicitation
import com.yugahashimoto.andcode.core.api.QuestionRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpApprovalInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emptyFormShowsApprovalWithThreeDistinctActions() {
        val params =
            Json.parseToJsonElement(
                """{"mode":"form","serverName":"codex_apps","message":"Create pull request?","requestedSchema":{"type":"object","properties":{}}}""",
            )
        val form = requireNotNull(McpElicitation.parse(params.jsonObject))
        val request = QuestionRequest("rpc", "thread", form.questions, elicitation = form)
        val decisions = mutableListOf<String>()
        compose.setContent {
            QuestionCard(
                question = PendingQuestionUi.from(request),
                onAnswerSelected = { _, _, _ -> },
                onSubmit = { decisions.add("accept") },
                onCancel = { decisions.add("decline") },
                onDismiss = { decisions.add("cancel") },
            )
        }
        compose.onNodeWithText("Create pull request?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, decisions.size) }
        compose.onNodeWithTag("question-submit-rpc").performClick()
        compose.onNodeWithTag("question-cancel-rpc").performClick()
        compose.onNodeWithTag("question-dismiss-rpc").performClick()
        compose.runOnIdle { assertEquals(listOf("accept", "decline", "cancel"), decisions) }
    }
}
