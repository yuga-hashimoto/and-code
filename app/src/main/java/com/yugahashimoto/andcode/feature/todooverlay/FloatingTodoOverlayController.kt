package com.yugahashimoto.andcode.feature.todooverlay

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns the floating todo card's lifetime for the whole process: folds the newest running chat
 * snapshot, the user's opt-in, app foreground state, and the draw-over-other-apps grant into the
 * state the overlay service renders.
 *
 * The grant is not a flow - Android offers no change callback for it - so while the feature is on
 * the folds re-run on a slow ticker. That is also what catches a mid-run revocation: the next fold
 * recomputes with the grant gone and the card comes down. Every failure here is swallowed into
 * "no card": an overlay that will not start must never take the running session down with it.
 */
class FloatingTodoOverlayController(
    private val context: Context,
    private val enabledFlow: Flow<Boolean>,
    private val isAppForegroundFlow: Flow<Boolean>,
    private val overlayPermissionGranted: () -> Boolean,
) {
    private val registry = FloatingTodoSnapshotRegistry()

    private val mutableDismissals = MutableStateFlow<Pair<String, Int>?>(null)
    val dismissals: StateFlow<Pair<String, Int>?> = mutableDismissals.asStateFlow()

    private var dismissalSequence = 0

    private val mutableViewState = MutableStateFlow<FloatingTodoViewState?>(null)
    val viewState: StateFlow<FloatingTodoViewState?> = mutableViewState.asStateFlow()

    @Volatile private var serviceRunning = false

    /** Stores a chat view model's latest todo facts; see [FloatingTodoChatSnapshot]. */
    fun publish(
        key: String,
        snapshot: FloatingTodoChatSnapshot,
    ) {
        registry.publish(key, snapshot)
    }

    /** Drops a chat view model's snapshot when it is cleared, leaving other chats untouched. */
    fun clear(key: String) {
        registry.clear(key)
    }

    /**
     * Forwards an overlay dismiss tap to the chat, which owns the dismissal state. Every stored
     * snapshot carrying this entry id is marked dismissed here as well, so the card hides at once
     * and stays hidden even if the chat has no collector running at this instant; the chat's next
     * published snapshot carries the same dismissal once it has applied it.
     */
    fun dismiss(entryId: String) {
        dismissalSequence++
        mutableDismissals.value = entryId to dismissalSequence
        registry.dismiss(entryId)
    }

    fun start(scope: CoroutineScope) {
        scope.launch {
            enabledFlow.collectLatest { enabled ->
                if (!enabled) {
                    mutableViewState.update { null }
                    stopService()
                    return@collectLatest
                }
                // Started while the app is still on screen (the toggle lives in Settings), so the
                // start does not depend on the background-start rules that apply once the agent has
                // switched the user into another app. The service then only shows and hides its
                // window; a start that still fails is retried by the ticker below.
                ensureServiceStarted()
                combine(registry.current, isAppForegroundFlow, permissionRechecks()) { snapshot, isAppForeground, _ ->
                    floatingTodoViewState(
                        enabled = true,
                        overlayPermissionGranted = overlayPermissionGranted(),
                        isRunning = snapshot?.isRunning ?: false,
                        isAppForeground = isAppForeground,
                        snapshot = snapshot,
                    )
                }.collect { state ->
                    mutableViewState.value = state
                    if (state != null) ensureServiceStarted()
                }
            }
        }
    }

    internal fun onServiceStarted() {
        serviceRunning = true
    }

    internal fun onServiceStopped() {
        serviceRunning = false
    }

    private fun permissionRechecks(): Flow<Unit> =
        flow {
            while (true) {
                emit(Unit)
                delay(PERMISSION_RECHECK_MS)
            }
        }

    private fun ensureServiceStarted() {
        if (serviceRunning) return
        // The service clears this flag from its own onCreate/onDestroy, never from here: a start
        // the platform accepted but the service refused must stay retryable on the next tick.
        runCatching { context.startService(Intent(context, FloatingTodoOverlayService::class.java)) }
    }

    private fun stopService() {
        serviceRunning = false
        runCatching { context.stopService(Intent(context, FloatingTodoOverlayService::class.java)) }
    }

    private companion object {
        const val PERMISSION_RECHECK_MS = 3_000L
    }
}
