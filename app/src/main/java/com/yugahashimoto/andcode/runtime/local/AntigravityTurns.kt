package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Runs Antigravity turns one at a time per chat, without serializing different chats, and tracks
 * which chats have one running.
 *
 * The launch gate only covers agy's startup window (see [AntigravityProcessGate]), so without the
 * per-chat lock a second send for the same chat would start a second guest process for a turn that
 * is still streaming. The wait is bounded; a turn that outlives it is reported as busy rather than
 * hanging the send forever.
 */
internal class AntigravityTurns {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val inFlight = TurnsInFlight()

    /**
     * True while any chat has a turn running. The agent runs as a child of this process, so Android
     * may kill it with the app once nothing keeps the app in the foreground (#841); the application
     * holds the local runtime's keep-alive for as long as this is true.
     */
    val running: StateFlow<Boolean> = inFlight.active

    suspend fun <T> run(
        sessionId: String,
        block: suspend () -> T,
    ): T {
        val created = Mutex()
        val lock = locks.putIfAbsent(sessionId, created) ?: created
        // The timeout can fire just after lock() succeeds, in which case withTimeoutOrNull still
        // returns null; the owner token lets that case be told apart, so a lock taken at the last
        // moment is used (and released) instead of being held by nobody forever.
        val owner = Any()
        val acquired =
            withTimeoutOrNull(TimeUnit.MINUTES.toMillis(LOCK_WAIT_MINUTES)) {
                lock.lock(owner)
                true
            } ?: lock.holdsLock(owner)
        if (!acquired) error("Antigravity is busy with this chat")
        // The lock is held for exactly one turn, so the turn holds the foreground for as long too.
        try {
            inFlight.started(sessionId)
            return block()
        } finally {
            inFlight.ended(sessionId)
            lock.unlock(owner)
        }
    }

    private companion object {
        const val LOCK_WAIT_MINUTES = 30L
    }
}
