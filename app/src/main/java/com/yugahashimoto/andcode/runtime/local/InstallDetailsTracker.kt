package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** What the install is doing right now beyond its one-line step label. */
data class InstallDetails(
    /** The log the current step writes to, or null for steps that have none (downloads, extraction). */
    val logFile: File? = null,
    val download: DownloadProgress? = null,
)

/**
 * Where installers publish the log file and download counters of the step in progress.
 *
 * Process-wide on purpose: the install progress callbacks only carry a fraction and a label, and
 * four different status types (shared runtime, Claude Code, Codex, Antigravity) carry them to the
 * UI. Threading log paths and byte counts through all of those would touch every controller for
 * data that is only ever relevant to the single install that can run at a time (the runtime work
 * lease and the manager's mutex guarantee that). The UI reads this next to whichever status it
 * already renders.
 */
object InstallDetailsTracker {
    /** A faster rate would only repaint the screen; the speed itself is averaged over seconds. */
    private const val MIN_PUBLISH_INTERVAL_MILLIS = 250L

    private val mutableState = MutableStateFlow(InstallDetails())
    val state: StateFlow<InstallDetails> = mutableState

    private var speedMeter = DownloadSpeedMeter()
    private var lastPublishMillis = 0L

    @Synchronized
    fun showLog(file: File) {
        mutableState.value = InstallDetails(logFile = file)
    }

    @Synchronized
    fun downloadProgress(
        done: Long,
        total: Long?,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val speed = speedMeter.record(done, nowMillis)
        val finished = total != null && done >= total
        if (!finished && nowMillis - lastPublishMillis < MIN_PUBLISH_INTERVAL_MILLIS) return
        lastPublishMillis = nowMillis
        mutableState.value = InstallDetails(download = DownloadProgress(done, total, speed))
    }

    /** Called when a step ends or changes, so the next one never shows the previous step's log or bytes. */
    @Synchronized
    fun clear() {
        speedMeter = DownloadSpeedMeter()
        mutableState.value = InstallDetails()
    }
}
