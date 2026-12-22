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
    fun isNearlyFull(
        used: Long,
        limit: Long,
    ): Boolean = limit > 0L && used.toDouble() * 100 >= limit.toDouble() * thresholdPercent

    companion object {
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
