package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.os.Build
import android.util.Log
import com.yugahashimoto.andcode.feature.androidcontrol.withAdbConnect
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/** Size and density of the virtual display, as the helper's `server` arguments. */
data class AgentDisplaySize(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
)

/**
 * Keeps one invisible display alive on the phone for as long as the user wants it and Wireless
 * Debugging can reach it.
 *
 * The display is made by the `:agentdisplay` helper, which runs as the `shell` user: AndCode
 * pushes it to `/data/local/tmp`, starts it through `adb shell`, and stops it with the helper's own
 * `client` mode, which also finds out whether a helper is already there. Those go through the guest
 * shell of [shellRunner], the same runner (and so the same lock) as the other adb tools, because two
 * adb shells at once can kill the server one of them is using. While the display is up, a ping goes
 * straight to the helper's socket.
 *
 * What is wanted is [wanted] (the setting, with Android control on). The display is only started
 * while [adbState] is Connected and the API level allows it. Every change of those inputs restarts
 * [handle], so there is one place that decides what to do.
 *
 * Cleaning up has two layers. A clean shutdown sends `stop`. When AndCode is killed or the link
 * drops there is nobody to send it, so the helper's own watchdog ends the display when the pings
 * stop. The process has no "app stopped" callback to hook: a background app is normal here, since
 * the agent's apps run on the display while the user uses other apps.
 *
 * Pings go straight to the app's own adb server while it is up. Without it they need the guest's adb
 * shell, which is serialized with every other adb shell. A very long shell (a big install, for
 * example) can then delay a ping, and the 30 second watchdog is the limit.
 */
class AgentDisplaySession(
    private val wanted: Flow<Boolean>,
    private val adbState: Flow<AdbConnectionState>,
    private val shellRunner: AdbShellRunner,
    private val helperApk: HelperApkSource,
    private val displaySize: () -> AgentDisplaySize,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableState = MutableStateFlow<AgentDisplayState>(AgentDisplayState.Off)
    val state: StateFlow<AgentDisplayState> = mutableState.asStateFlow()

    /** True from the moment a helper may have been started until it has been told to stop. */
    private var helperMayBeRunning = false

    /** The staged helper, kept once copied: every command that runs it checks its hash. */
    private var stagedHelper: StagedHelper? = null

    private fun setState(newState: AgentDisplayState) {
        val old = mutableState.value
        mutableState.value = newState
        if (old != newState) {
            when (newState) {
                is AgentDisplayState.Lost -> Log.w(TAG, "$old -> $newState")
                else -> Log.i(TAG, "$old -> $newState")
            }
        }
    }

    private class StartFailure(
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    private data class Inputs(
        val wanted: Boolean,
        val adb: AdbConnectionState,
    )

    /** Begins reacting to the inputs. The returned job lives as long as [scope]. */
    fun start(scope: CoroutineScope): Job =
        scope.launch {
            combine(wanted, adbState, ::Inputs)
                .distinctUntilChanged()
                .collectLatest { handle(it) }
        }

    private suspend fun handle(inputs: Inputs) {
        val target = (inputs.adb as? AdbConnectionState.Connected)?.target
        when {
            !inputs.wanted || sdkInt < MIN_SDK -> turnOff(target)
            target == null -> loseIfRunning(REASON_ADB_DISCONNECTED)
            else -> keepRunning(target)
        }
    }

    /**
     * Starts the display and, whenever it is lost while the inputs stay the same, starts it again
     * after a growing pause (see [retryDelayMillis]). Without this, a first attempt that failed
     * early - the guest runtime still starting, say - would leave the session lost for good, since
     * the inputs (wanted, Connected) never change again to restart [handle]. A change of the inputs
     * cancels this loop and starts a new one with the pause reset.
     */
    private suspend fun keepRunning(target: String) {
        var attempt = 0
        while (true) {
            runSession(target)
            val pause = retryDelayMillis(attempt++)
            Log.i(TAG, "retrying in ${pause / MILLIS_PER_SECOND} s")
            delay(pause)
        }
    }

    private suspend fun turnOff(target: String?) {
        if (helperMayBeRunning && target != null) {
            // A failure here is fine: the helper's watchdog ends the display within 30 seconds.
            val staged = stagedHelper ?: runCatching { stageHelper() }.getOrNull()
            if (staged != null) exec(target, AgentDisplayCommands.stop(target, staged.sha256), SHORT_TIMEOUT_SECONDS)
        }
        helperMayBeRunning = false
        setState(AgentDisplayState.Off)
    }

    private fun loseIfRunning(reason: String) {
        val current = mutableState.value
        if (current is AgentDisplayState.Starting || current is AgentDisplayState.Ready) {
            setState(AgentDisplayState.Lost(reason))
        }
    }

    /** One attempt: returns when the display is lost, after setting the state to [AgentDisplayState.Lost]. */
    private suspend fun runSession(target: String) {
        setState(AgentDisplayState.Starting)
        helperMayBeRunning = true
        val displayId =
            try {
                startOrAdopt(target)
            } catch (failure: StartFailure) {
                setState(AgentDisplayState.Lost(failure.message.orEmpty()))
                return
            }
        setState(AgentDisplayState.Ready(displayId))
        pingWhileReady(target)
    }

    private suspend fun pingWhileReady(target: String) {
        var failures = 0
        while (true) {
            delay(PING_INTERVAL_MILLIS)
            if (answersDirectly(target) || isAnswering(target)) {
                failures = 0
            } else if (++failures >= PING_FAILURES_BEFORE_LOST) {
                setState(AgentDisplayState.Lost(REASON_PING_FAILED))
                return
            }
        }
    }

    /** A helper left by an earlier app process is adopted, not replaced: it holds the socket name. */
    private suspend fun startOrAdopt(target: String): Int {
        val staged = stageHelper()
        if (!isAnswering(target)) {
            try {
                installAndStart(target, staged)
            } catch (e: IllegalStateException) {
                throw StartFailure(e.message.orEmpty(), e)
            }
        }
        return waitForDisplayId(target)
    }

    private suspend fun installAndStart(
        target: String,
        staged: StagedHelper,
    ) {
        pushIfChanged(target, staged)
        startHelper(target, staged)
    }

    private suspend fun stageHelper(): StagedHelper {
        val staged =
            try {
                withContext(ioDispatcher) { helperApk.stage() }
            } catch (e: IOException) {
                throw StartFailure("Could not prepare the agent display helper: ${e.message}", e)
            }
        stagedHelper = staged
        return staged
    }

    /** The push is skipped when the device already holds this exact APK. */
    private suspend fun pushIfChanged(
        target: String,
        staged: StagedHelper,
    ) {
        if (deviceApkHash(target) == staged.sha256) return
        val push = exec(target, AgentDisplayCommands.push(target, staged.guestPath), PUSH_TIMEOUT_SECONDS)
        check(push.exitCode == 0) { "Could not copy the agent display helper to the device: ${push.output.trim()}" }
    }

    private suspend fun startHelper(
        target: String,
        staged: StagedHelper,
    ) {
        val size = displaySize()
        val start =
            exec(
                target,
                AgentDisplayCommands.start(target, size.width, size.height, size.densityDpi, staged.sha256),
                SHORT_TIMEOUT_SECONDS,
            )
        check(start.exitCode == 0) { "Could not start the agent display helper: ${start.output.trim()}" }
    }

    private suspend fun deviceApkHash(target: String): String? {
        val result = exec(target, AgentDisplayCommands.sha256(target), SHORT_TIMEOUT_SECONDS)
        if (result.exitCode != 0) return null
        return result.output.trim().substringBefore(' ').lowercase().takeIf { it.isNotEmpty() }
    }

    private suspend fun waitForDisplayId(target: String): Int {
        val deadline = clock() + START_TIMEOUT_MILLIS
        while (true) {
            val result = exec(target, AgentDisplayCommands.readState(target), SHORT_TIMEOUT_SECONDS)
            if (result.exitCode == 0) {
                parseDisplayId(result.output)?.let { return it }
            }
            if (clock() >= deadline) throw StartFailure(timeoutReason(target))
            delay(POLL_INTERVAL_MILLIS)
        }
    }

    private suspend fun timeoutReason(target: String): String {
        val log = exec(target, AgentDisplayCommands.readLogTail(target), SHORT_TIMEOUT_SECONDS)
        val lastLine = log.output.lines().map(String::trim).lastOrNull(String::isNotEmpty)
        return if (log.exitCode == 0 && lastLine != null) {
            "The agent display did not start: $lastLine"
        } else {
            "The agent display did not start in time."
        }
    }

    /**
     * A ping that starts no program, neither in the guest nor on the device. Only for a display that is up: it does not
     * check, as [isAnswering] does, that a helper left by an earlier app process is the one this app would start.
     */
    private suspend fun answersDirectly(target: String): Boolean {
        val answer =
            withContext(ioDispatcher) {
                shellRunner.askOnDevice(target, AgentDisplayCommands.HELPER_SOCKET, AgentDisplayCommands.PING, ASK_TIMEOUT_SECONDS)
            }
        return answer == AgentDisplayCommands.PING_ANSWER
    }

    private suspend fun isAnswering(target: String): Boolean {
        val sha256 = stagedHelper?.sha256 ?: return false
        val result = exec(target, AgentDisplayCommands.ping(target, sha256), SHORT_TIMEOUT_SECONDS)
        return result.exitCode == 0 && result.output.lines().any { it.trim() == AgentDisplayCommands.PING_ANSWER }
    }

    /** Runs one adb command in the shared guest shell; a thrown error becomes a failed result. */
    private suspend fun exec(
        target: String,
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult =
        withContext(ioDispatcher) {
            try {
                shellRunner.runShell(withAdbConnect(target, command), timeoutSeconds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LocalRuntimeCommandResult(EXEC_FAILED, e.message.orEmpty())
            }
        }

    companion object {
        const val MIN_SDK = Build.VERSION_CODES.R
        const val PING_INTERVAL_MILLIS = 10_000L
        const val PING_FAILURES_BEFORE_LOST = 2
        const val START_TIMEOUT_MILLIS = 15_000L
        const val POLL_INTERVAL_MILLIS = 500L
        const val REASON_ADB_DISCONNECTED = "Wireless Debugging disconnected"
        const val REASON_PING_FAILED = "The agent display stopped answering."
        private const val TAG = "AgentDisplay"
        private const val MILLIS_PER_SECOND = 1_000L
        private const val SHORT_TIMEOUT_SECONDS = 20L
        private const val ASK_TIMEOUT_SECONDS = 5L
        private const val PUSH_TIMEOUT_SECONDS = 60L
        private const val EXEC_FAILED = -1
    }
}

/** Pause before retry number [attempt] (0 is the first): 5 s, 15 s, 30 s, then every 60 s. */
internal fun retryDelayMillis(attempt: Int): Long = RETRY_STEPS_MILLIS[attempt.coerceIn(0, RETRY_STEPS_MILLIS.lastIndex)]

private val RETRY_STEPS_MILLIS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)

/** The display ID in the helper's `state.json`, or null when [json] is not (yet) a complete state file. */
internal fun parseDisplayId(json: String): Int? =
    runCatching { JSONObject(json.trim()).getInt("displayId") }.getOrNull()?.takeIf { it >= 0 }
