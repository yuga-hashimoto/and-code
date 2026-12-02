package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.PermissionRequest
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
        assertFalse(showsChatWelcome(ChatUiState(error = "Connection lost")))
        assertFalse(showsChatWelcome(ChatUiState(permissions = listOf(PermissionRequest("p1", "s1", "bash")))))
    }
}
