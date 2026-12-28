package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Whether the local runtime's foreground hold is wanted, from pairs of (a turn is running, keep the
 * hold between turns). A turn always needs it. With keeping on, the hold a turn took stays once it
 * ends (#1012), but a hold is never taken just because the setting is on: the app may not have used
 * a runtime yet. Every pair is answered, so a new turn asks for the hold again even after the user
 * stopped the runtime from its notification.
 */
internal fun Flow<Pair<Boolean, Boolean>>.keepAliveNeeds(): Flow<Boolean> =
    flow {
        var turnRan = false
        collect { (busy, keepBetweenTurns) ->
            if (busy) turnRan = true
            emit(busy || (keepBetweenTurns && turnRan))
        }
    }
