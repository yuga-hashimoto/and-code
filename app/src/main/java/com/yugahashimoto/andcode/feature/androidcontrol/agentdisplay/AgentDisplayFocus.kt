package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.util.Log
import com.yugahashimoto.andcode.feature.androidcontrol.withAdbConnect
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner

/**
 * Keeps the user's own app focused while the agent touches the agent display.
 *
 * Why: a touch, a swipe or a key on the agent display makes it the top focused display, so the app
 * on the user's screen loses window focus and, for example, closes its keyboard while they type.
 * Android 12 has no `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS` (it is API 34 and above), so AndCode asks the
 * helper which task has focus before the action and puts focus back after it.
 *
 * It is best effort. Any failure is logged and ignored, and the action runs and returns its own
 * result either way.
 */
interface AgentDisplayFocus {
    /** Runs [action], which touches display [displayId], and restores focus around it. */
    fun <T> keepingUserFocus(
        displayId: Int,
        action: () -> T,
    ): T

    companion object {
        /** Does nothing: the action just runs. */
        val NONE: AgentDisplayFocus =
            object : AgentDisplayFocus {
                override fun <T> keepingUserFocus(
                    displayId: Int,
                    action: () -> T,
                ): T = action()
            }
    }
}

/** What the helper's `focused` command answered. [displayId] is null when the helper did not say. */
internal data class FocusedTask(
    val taskId: Int,
    val displayId: Int?,
)

/** Parses `ok <rootTaskId> [<displayId>]`; null for anything else (an error reply, noise before it). */
internal fun parseFocusedReply(output: String): FocusedTask? =
    output.lines().firstNotNullOfOrNull { line ->
        val parts = line.trim().split(' ').filter(String::isNotEmpty)
        if (parts.size !in 2..3 || parts[0] != "ok") return@firstNotNullOfOrNull null
        val taskId = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return@firstNotNullOfOrNull null
        val displayId = parts.getOrNull(2)?.let { it.toIntOrNull()?.takeIf { id -> id >= 0 } ?: return@firstNotNullOfOrNull null }
        FocusedTask(taskId, displayId)
    }

/**
 * The task to hand focus back to, or null. Only a task known to be on another display counts: when
 * the focused task is already on the agent display, or its display is unknown, there is nothing to
 * restore, and "restoring" the agent's own task would only repeat the problem.
 */
internal fun taskToRestore(
    focused: FocusedTask?,
    agentDisplayId: Int,
): Int? = focused?.takeIf { it.displayId != null && it.displayId != agentDisplayId }?.taskId

/** [AgentDisplayFocus] over the helper's `focused` and `refocus` commands, through the shared adb shell. */
class AdbAgentDisplayFocus(
    private val adbStateProvider: () -> AdbConnectionState,
    private val adbShellRunner: AdbShellRunner,
    private val helperSha256: () -> String?,
) : AgentDisplayFocus {
    override fun <T> keepingUserFocus(
        displayId: Int,
        action: () -> T,
    ): T {
        val restore = runCatching { taskToRestore(readFocused(), displayId) }.onFailure { logFailure("focused", it) }.getOrNull()
        try {
            return action()
        } finally {
            if (restore != null) runCatching { refocus(restore) }.onFailure { logFailure("refocus", it) }
        }
    }

    private fun readFocused(): FocusedTask? {
        val (target, sha256) = connection() ?: return null
        val result = run(target, AgentDisplayCommands.focused(target, sha256))
        return if (result.exitCode == 0) parseFocusedReply(result.output) else null
    }

    private fun refocus(rootTaskId: Int) {
        val (target, sha256) = connection() ?: return
        val result = run(target, AgentDisplayCommands.refocus(target, sha256, rootTaskId))
        if (result.exitCode != 0) Log.w(TAG, "refocus $rootTaskId failed: ${result.output.trim()}")
    }

    private fun connection(): Pair<String, String>? {
        val port = (adbStateProvider() as? AdbConnectionState.Connected)?.port ?: return null
        val sha256 = helperSha256() ?: return null
        return "127.0.0.1:$port" to sha256
    }

    private fun run(
        target: String,
        command: String,
    ) = adbShellRunner.runShell(withAdbConnect(target, command), TIMEOUT_SECONDS)

    private fun logFailure(
        what: String,
        error: Throwable,
    ) {
        Log.w(TAG, "$what failed, ignored: $error")
    }

    private companion object {
        const val TAG = "AgentDisplayFocus"
        const val TIMEOUT_SECONDS = 15L
    }
}
