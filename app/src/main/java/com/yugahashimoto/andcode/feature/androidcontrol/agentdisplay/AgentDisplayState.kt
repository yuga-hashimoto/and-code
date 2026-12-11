package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.json.JSONObject

/**
 * Where the agent display is in its life, as [AgentDisplaySession] sees it.
 *
 * [Lost] is not final: while the setting stays on and Wireless Debugging is connected the session
 * retries with a growing pause, and it starts afresh when either input changes.
 */
sealed interface AgentDisplayState {
    /** Nothing running, nothing asked for. */
    data object Off : AgentDisplayState

    /** The helper is being pushed, started or waited for. */
    data object Starting : AgentDisplayState

    /** The helper answered and wrote its display ID. */
    data class Ready(
        val displayId: Int,
    ) : AgentDisplayState

    /** The display was wanted and is gone, or never came up. [reason] is fit to show to the user and the agent. */
    data class Lost(
        val reason: String,
    ) : AgentDisplayState
}

/**
 * What `android_capabilities_status` reports under `agentDisplay`, so an agent can check the mode
 * before it relies on it. [enabled] is the user's setting, which says nothing about whether the
 * display exists: that is [state].
 */
data class AgentDisplayStatus(
    val enabled: Boolean,
    val state: AgentDisplayState,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("enabled", enabled)
            .put("state", state.wireName())
            .put("displayId", (state as? AgentDisplayState.Ready)?.displayId ?: JSONObject.NULL)
            .put("reason", (state as? AgentDisplayState.Lost)?.reason ?: JSONObject.NULL)

    companion object {
        val OFF = AgentDisplayStatus(enabled = false, state = AgentDisplayState.Off)
    }
}

private fun AgentDisplayState.wireName(): String =
    when (this) {
        AgentDisplayState.Off -> "off"
        AgentDisplayState.Starting -> "starting"
        is AgentDisplayState.Ready -> "ready"
        is AgentDisplayState.Lost -> "lost"
    }
