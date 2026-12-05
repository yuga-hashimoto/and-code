package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatWelcomeTest {
    @Test
    fun `a chat with nothing in it shows the welcome`() {
        assertTrue(showsChatWelcome(ChatUiState()))
    }

    @Test
    fun `anything that puts a row in the transcript keeps the transcript`() {
        val message = ChatMessage(id = "m1", isUser = true, parts = listOf(ChatPart.Text("p1", "hello")))
        assertFalse(showsChatWelcome(ChatUiState(messages = listOf(message))))
        // A run that has started but not answered yet shows its "thinking" row.
        assertFalse(showsChatWelcome(ChatUiState(isRunning = true)))
        assertFalse(showsChatWelcome(ChatUiState(isThinking = true)))
        assertFalse(showsChatWelcome(ChatUiState(error = "Connection lost")))
        assertFalse(showsChatWelcome(ChatUiState(permissions = listOf(PermissionRequest("p1", "s1", "bash")))))
        val question = PendingQuestionUi(QuestionRequest("q1", "s1", questions = emptyList()), selectedAnswers = emptyList())
        assertFalse(showsChatWelcome(ChatUiState(pendingQuestions = listOf(question))))
        assertFalse(showsChatWelcome(ChatUiState(isReadOnly = true)))
    }

    @Test
    fun `a starter fills an empty composer, and goes after what is already typed`() {
        assertEquals("Find and fix a bug", withStarter("", "Find and fix a bug"))
        assertEquals("Find and fix a bug", withStarter("  ", "Find and fix a bug"))
        assertEquals("In LoginScreen.kt\n\nFind and fix a bug", withStarter("In LoginScreen.kt \n", "Find and fix a bug"))
    }
}
