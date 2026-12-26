package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which chats have a turn running, so the app can stay in the foreground for exactly that long. A live
 * agent process is not the signal: Claude Code's CLI outlives its turns, so a turn starts when a prompt
 * is written to it and ends at its result line, when the process exits, or on stop; an Antigravity
 * turn lasts as long as its send.
 */
internal class TurnsInFlight {
    private val sessions = mutableSetOf<String>()
    private val mutableActive = MutableStateFlow(false)

    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    @Synchronized
    fun started(sessionId: String) {
        sessions += sessionId
        mutableActive.value = true
    }

    @Synchronized
    fun ended(sessionId: String) {
        sessions -= sessionId
        mutableActive.value = sessions.isNotEmpty()
    }
}
