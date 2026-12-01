package com.yugahashimoto.andcode.feature.schedule

import android.os.SystemClock

/** Tracks schedule jobs independently while the shared foreground service is alive. */
internal class ScheduleExecutionCoordinator {
    private val activeSchedules = mutableSetOf<String>()
    private var latestStartId = 0

    @Synchronized
    fun noteStart(startId: Int) {
        latestStartId = maxOf(latestStartId, startId)
    }

    @Synchronized
    fun tryStart(
        scheduleId: String,
        startId: Int,
    ): Boolean {
        noteStart(startId)
        return activeSchedules.add(scheduleId)
    }

    /**
     * The start id a schedule-less start may stop, or null while another run still needs the service.
     *
     * A null-intent start (the platform redelivering one, or a start with no extra) used to call
     * stopSelf unconditionally and kill unrelated schedules hosted by the same service instance.
     */
    @Synchronized
    fun startIdToStopWhenIdle(): Int? = if (activeSchedules.isEmpty()) latestStartId else null

    @Synchronized
    fun hasActiveSchedules(): Boolean = activeSchedules.isNotEmpty()

    /** Returns the newest service start ID when this completion leaves no job running. */
    @Synchronized
    fun finish(scheduleId: String): Int? {
        if (!activeSchedules.remove(scheduleId) || activeSchedules.isNotEmpty()) return null
        return latestStartId
    }
}

/** Progress and stream state owned by one scheduled session. */
internal class ScheduleExecutionState {
    @Volatile var streamFailure: String? = null

    @Volatile var lastProgressAt: Long = 0L

    fun markProgress() {
        lastProgressAt = SystemClock.elapsedRealtime()
    }
}
