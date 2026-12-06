package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.ui.components.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHeaderStatusTest {
    private val approval = PermissionRequest(id = "p1", sessionId = "s1", permission = "bash")

    @Test
    fun `a run blocked on an approval shows that it needs you, not that it is running`() {
        val state = ChatUiState(isConnected = true, isRunning = true, permissions = listOf(approval))

        assertEquals(SessionStatus.PERMISSION, chatHeaderStatus(state))
    }

    @Test
    fun `a working run shows as running`() {
        assertEquals(SessionStatus.RUNNING, chatHeaderStatus(ChatUiState(isConnected = true, isRunning = true)))
    }

    @Test
    fun `an idle connected chat shows as connected`() {
        assertEquals(SessionStatus.WAITING, chatHeaderStatus(ChatUiState(isConnected = true)))
    }

    @Test
    fun `a chat whose runtime is not connected shows as idle`() {
        assertEquals(SessionStatus.IDLE, chatHeaderStatus(ChatUiState()))
    }
}
