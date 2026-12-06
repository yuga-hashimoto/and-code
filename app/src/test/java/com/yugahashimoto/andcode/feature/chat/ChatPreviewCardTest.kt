package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.feature.browser.BrowserControlOwner
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPreviewCardTest {
    @Test
    fun `agent-controlled url keeps the same preview key and label`() {
        val plain = PreviewTarget.Url("https://github.com/google/adk-python")
        val agent = PreviewTarget.Url("https://github.com/google/adk-python", agentControlled = true)

        assertEquals(plain.key, agent.key)
        assertEquals(plain.label, agent.label)
    }

    @Test
    fun `uses compact AI inline card only when agent controls an agent-opened URL`() {
        val agentUrl = PreviewTarget.Url("https://colab.research.google.com", agentControlled = true)
        val devServerUrl = PreviewTarget.Url("http://127.0.0.1:5173", agentControlled = false)
        val staticSite = PreviewTarget.Static("/workspace/site", "index.html")

        assertTrue(useAgentBrowserInlineCard(agentUrl, agentControlEnabled = true, BrowserControlOwner.AGENT))
        assertFalse(useAgentBrowserInlineCard(agentUrl, agentControlEnabled = false, BrowserControlOwner.AGENT))
        assertFalse(useAgentBrowserInlineCard(agentUrl, agentControlEnabled = true, BrowserControlOwner.USER_TAKEOVER))
        assertFalse(useAgentBrowserInlineCard(agentUrl, agentControlEnabled = true, BrowserControlOwner.AGENT_HANDOFF))
        assertFalse(useAgentBrowserInlineCard(devServerUrl, agentControlEnabled = true, BrowserControlOwner.AGENT))
        assertFalse(useAgentBrowserInlineCard(staticSite, agentControlEnabled = true, BrowserControlOwner.AGENT))
    }

    @Test
    fun `agentBrowserPreviewTarget marks only public URLs with agent control enabled as agentControlled`() {
        val publicEnabled = agentBrowserPreviewTarget("https://colab.research.google.com", agentControlEnabled = true)
        val publicDisabled = agentBrowserPreviewTarget("https://colab.research.google.com", agentControlEnabled = false)
        val loopbackIp = agentBrowserPreviewTarget("http://127.0.0.1:5173", agentControlEnabled = true)
        val loopbackHost = agentBrowserPreviewTarget("http://localhost:3000", agentControlEnabled = true)

        assertTrue(publicEnabled.agentControlled)
        assertFalse(publicDisabled.agentControlled)
        assertFalse(loopbackIp.agentControlled)
        assertFalse(loopbackHost.agentControlled)
    }
}
