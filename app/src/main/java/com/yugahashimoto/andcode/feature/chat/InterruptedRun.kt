package com.yugahashimoto.andcode.feature.chat

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Why Android ended the previous AndCode process, as far as [ApplicationExitInfo] tells. */
enum class ProcessExitReason {
    LOW_MEMORY,
    KILLED_BY_SYSTEM,
    CRASH,
    NOT_RESPONDING,
    USER_STOPPED,
    OTHER,
}

/** Chats that were mid-run when the previous process ended, and why it ended if known. */
data class InterruptedRunNotice(
    val sessionIds: Set<String>,
    val reason: ProcessExitReason?,
)

/** Persists which chats are running, so the next process can tell the last one died mid-run. */
interface RunningSessionStore {
    var runningSessionIds: Set<String>
}

object InterruptedRunDetector {
    /**
     * A notice is due only when chats were still running as the previous process ended. A process
     * the user stopped themselves (force stop, or swiping away where the OEM treats that as a stop)
     * needs no explanation.
     */
    fun detect(
        previouslyRunning: Set<String>,
        readReason: () -> ProcessExitReason?,
    ): InterruptedRunNotice? {
        val ids = previouslyRunning.filter { it.isNotBlank() }.toSet()
        if (ids.isEmpty()) return null
        val reason = readReason()
        if (reason == ProcessExitReason.USER_STOPPED) return null
        return InterruptedRunNotice(sessionIds = ids, reason = reason)
    }
}

object ProcessExitReasons {
    // Only the int constants are compared; the newer ones are inlined and harmless on older APIs.
    @SuppressLint("InlinedApi")
    fun fromApplicationExitReason(reason: Int): ProcessExitReason =
        when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> ProcessExitReason.LOW_MEMORY
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED,
            ApplicationExitInfo.REASON_FREEZER,
            -> ProcessExitReason.KILLED_BY_SYSTEM
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            -> ProcessExitReason.CRASH
            ApplicationExitInfo.REASON_ANR -> ProcessExitReason.NOT_RESPONDING
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            -> ProcessExitReason.USER_STOPPED
            else -> ProcessExitReason.OTHER
        }

    /** The main process's most recent exit reason; null before Android 11 or when unavailable. */
    fun readLast(context: Context): ProcessExitReason? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return null
        return runCatching {
            activityManager
                .getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_RECORDS)
                .firstOrNull { it.processName == context.packageName }
                ?.let { fromApplicationExitReason(it.reason) }
        }.getOrNull()
    }

    private const val MAX_EXIT_RECORDS = 5
}

/**
 * Remembers which chats are running across process death. When Android closes AndCode in the
 * middle of a run (most often for low memory), the PRoot guest and its turn die with it and the
 * chat would otherwise just look finished on the next start. This turns that into a notice.
 */
class InterruptedRunTracker(
    private val store: RunningSessionStore,
    readExitReason: () -> ProcessExitReason?,
) {
    private val mutableNotice =
        MutableStateFlow(InterruptedRunDetector.detect(store.runningSessionIds, readExitReason))
    val notice: StateFlow<InterruptedRunNotice?> = mutableNotice.asStateFlow()

    init {
        // Shown once: the record belongs to the previous process only.
        store.runningSessionIds = emptySet()
    }

    fun dismiss() {
        mutableNotice.value = null
    }

    fun track(
        activeSessionIds: Flow<Set<String>>,
        scope: CoroutineScope,
    ): Job =
        scope.launch {
            activeSessionIds.distinctUntilChanged().collect { store.runningSessionIds = it }
        }
}
