package com.yugahashimoto.andcode.data.settings

/**
 * Where the on-device setup guide was left, so that a restart reopens it there (#957). The screen's
 * own saved state survives only a process the system ended; a force-stop or a swipe from recents
 * drops it.
 */
data class SetupGuideProgress(
    val step: Int,
    /** [com.yugahashimoto.andcode.runtime.LocalAgent] ids. */
    val agentIds: Set<String>,
    val fullDevelopmentTools: Boolean,
) {
    /**
     * The step to reopen at. An install that was running when the app ended is not running now, so
     * the download step goes back one, where Next starts it again instead of waiting on nothing.
     */
    fun resumeStep(): Int = if (step == DOWNLOAD_STEP) DOWNLOAD_STEP - 1 else step

    companion object {
        const val DOWNLOAD_STEP = 3
    }
}
