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

/** One reading of the hold's inputs: a turn is running, the setting is on, and how often Stop was pressed. */
internal data class KeepAliveInputs(
    val busy: Boolean,
    val keepBetweenTurns: Boolean,
    val stops: Int = 0,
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
 * Whether the foreground hold is wanted. A turn always needs it. With keeping on, the hold a turn
 * took stays once it ends (#1012), but a hold is never taken just because the setting is on: the app
 * may not have used a runtime yet. A press of Stop drops what was kept, and a turn the press caught
 * running gets no hold back when it ends: only a new turn asks for the hold again.
 */
internal fun Flow<KeepAliveInputs>.keepAliveNeeds(): Flow<KeepAliveNeed> =
    flow {
        var turnRan = false
        var stopsSeen: Int? = null
        var stoppedTurnRunning = false
        collect { (busy, keepBetweenTurns, stops) ->
            if (stopsSeen != null && stops != stopsSeen) {
                turnRan = false
                stoppedTurnRunning = busy
            }
            stopsSeen = stops
            if (!busy) stoppedTurnRunning = false
            val turn = busy && !stoppedTurnRunning
            if (turn) turnRan = true
            emit(
                when {
                    turn -> KeepAliveNeed.Turn
                    keepBetweenTurns && turnRan -> KeepAliveNeed.BetweenTurns
                    else -> KeepAliveNeed.None
                },
            )
        }
    }
