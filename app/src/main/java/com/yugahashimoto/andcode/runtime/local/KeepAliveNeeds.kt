package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

/** What the foreground hold is wanted for, from [keepAliveNeeds]. */
internal enum class KeepAliveNeed {
    None,

    /** A turn (or a sign-in) is running. */
    Turn,

    /** Only the "keep between replies" setting holds it (#1012); the notification offers Stop. */
    BetweenTurns,
}

/**
 * One reading of the hold's inputs: a turn is running, the setting is on, how often Stop was pressed,
 * whether the app is on screen, and whether the runtime is usable.
 */
internal data class KeepAliveInputs(
    val busy: Boolean,
    val keepBetweenTurns: Boolean,
    val stops: Int = 0,
    val appOpen: Boolean = false,
    /** Whether the runtime this hold is for is installed and usable; nothing is kept for one that isn't. */
    val usable: Boolean = true,
)

/**
 * Counts the presses of Stop on a runtime's notification (#1012). Every hold collector reads it, so
 * one press releases the OpenCode hold and Codex's alike.
 */
internal object LocalRuntimeStops {
    private val count = MutableStateFlow(0)
    val requests: StateFlow<Int> = count.asStateFlow()

    fun request() {
        count.update { it + 1 }
    }
}

/**
 * Whether the foreground hold is wanted. A turn always needs it. With keeping on, the hold is taken
 * when the app is opened (#1036) or a turn runs, and stays until Stop or the setting releases it
 * (#1012): opening the app lists the chats, which starts the runtime, so the first message finds it
 * up. A press of Stop drops what was kept, and a turn the press caught running gets no hold back when
 * it ends: only a new turn, or opening the app again, takes the hold again.
 */
internal fun Flow<KeepAliveInputs>.keepAliveNeeds(): Flow<KeepAliveNeed> =
    flow {
        var held = false
        var stopsSeen: Int? = null
        var stoppedTurnRunning = false
        var wasOpen = false
        collect { inputs ->
            val busy = inputs.busy
            if (stopsSeen != null && inputs.stops != stopsSeen) {
                held = false
                stoppedTurnRunning = busy
            }
            stopsSeen = inputs.stops
            if (inputs.appOpen && !wasOpen && inputs.usable) held = true
            wasOpen = inputs.appOpen
            if (!busy) stoppedTurnRunning = false
            val turn = busy && !stoppedTurnRunning
            if (turn) held = true
            emit(
                when {
                    turn -> KeepAliveNeed.Turn
                    inputs.keepBetweenTurns && held && inputs.usable -> KeepAliveNeed.BetweenTurns
                    else -> KeepAliveNeed.None
                },
            )
        }
    }
