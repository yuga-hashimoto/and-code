package com.yugahashimoto.andcode.feature.chat

/**
 * What the app does before sending a prompt into a chat whose context is nearly full
 * (issues #819 and #684).
 */
enum class CompactionMode(val key: String) {
    /** Compact first, then send. */
    AUTOMATIC("auto"),

    /** Ask before sending. */
    ASK("ask"),

    /** Send as is. */
    OFF("off"),
    ;

    companion object {
        fun fromKey(key: String?): CompactionMode = entries.firstOrNull { it.key == key } ?: AUTOMATIC
    }
}

data class CompactionPolicy(
    val mode: CompactionMode = CompactionMode.AUTOMATIC,
    /** Share of the context window, in percent, at which the chat counts as nearly full. */
    val thresholdPercent: Int = DEFAULT_THRESHOLD_PERCENT,
) {
    /**
     * Whether a chat with [used] of [limit] tokens is nearly full: from the threshold upwards, or
     * from the point where the runtime compacts by itself, whichever comes first.
     *
     * OpenCode compacts a session once it no longer has room for a whole answer, that is once
     * more than the window less the model's output limit (at most [RUNTIME_OUTPUT_RESERVE]) is used.
     * For a 128k model with a 32k output limit that is three quarters full, so a threshold of 90%
     * was never reached and "Ask first" never asked (#935).
     */
    fun isNearlyFull(
        used: Long,
        limit: Long,
        outputLimit: Long = 0L,
    ): Boolean {
        if (limit <= 0L) return false
        if (used.toDouble() * 100 >= limit.toDouble() * thresholdPercent) return true
        val reserve = outputLimit.takeIf { it > 0L }?.coerceAtMost(RUNTIME_OUTPUT_RESERVE) ?: RUNTIME_OUTPUT_RESERVE
        // A window hardly larger than an answer would count as full from the start.
        return reserve * 2 < limit && used >= limit - reserve
    }

    companion object {
        /** The most of the window that OpenCode keeps free for an answer before it compacts. */
        const val RUNTIME_OUTPUT_RESERVE = 32_000L
        const val DEFAULT_THRESHOLD_PERCENT = 90
        const val MIN_THRESHOLD_PERCENT = 50
        const val MAX_THRESHOLD_PERCENT = 95
    }
}

/** A prompt held back while the user decides whether to compact first. */
data class CompactionQuestion(
    val text: String,
    val behavior: SendBehavior?,
    val chatGeneration: Long,
)
