package com.yugahashimoto.andcode.runtime

sealed interface LocalRuntimeStatus {
    data object NotInstalled : LocalRuntimeStatus

    /**
     * [agent] is the agent [step] belongs to, or null for the shared Linux environment.
     *
     * One install provisions every selected agent, so without this the setup guide put every
     * step under the OpenCode heading - including "Installing Claude Code".
     */
    data class Installing(val progress: Float?, val step: String, val agent: LocalAgent? = null) : LocalRuntimeStatus

    data class Updating(
        val currentVersion: String,
        val targetVersion: String,
        val progress: Float?,
        val step: String,
    ) : LocalRuntimeStatus

    /** Installed and ready for on-demand `opencode acp` sessions without a persistent HTTP server. */
    data class Ready(val version: String) : LocalRuntimeStatus

    data class Broken(val reason: String) : LocalRuntimeStatus

    data class UnsupportedAbi(val abi: String) : LocalRuntimeStatus
}
