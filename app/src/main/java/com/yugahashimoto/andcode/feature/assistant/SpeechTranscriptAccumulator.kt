package com.yugahashimoto.andcode.feature.assistant

/**
 * Keeps recognition segments together while Android rotates its speech session.
 *
 * @param clock milliseconds on a monotonic clock, used to tell a pause from continuous speech
 */
internal class SpeechTranscriptAccumulator(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var value = ""

    /** The latest partial result of the segment in progress, not yet part of [value]. */
    private var partial = ""

    /** [value] when the segment in progress began. */
    private var segmentStart = ""

    /** What this segment's earlier utterances added to [value], before its final result. */
    private var keptFromSegment = ""

    private var lastPartialAt: Long? = null

    val text: String
        get() = value

    /**
     * Adds a segment's final result. Recognisers differ in what it holds after a pause: only the
     * last utterance, or everything said in the segment. In the second case it replaces what
     * [preview] kept from the segment, instead of repeating it.
     */
    fun append(segment: String) {
        val next = segment.trim()
        // Nothing final to add: what was said is in the partials, which must not be dropped.
        if (next.isEmpty()) {
            endSegment()
            return
        }
        val kept = lettersAndDigits(keptFromSegment)
        value =
            if (kept.isNotEmpty() && lettersAndDigits(next).startsWith(kept)) {
                combine(segmentStart, next)
            } else {
                combine(value, next)
            }
        startSegment()
    }

    /**
     * Ends the segment in progress. A segment cut short by a pause can end in "no match" or a
     * timeout instead of a final result, leaving what was said only in its last partial result;
     * that is kept here, or the next segment's partials would replace it.
     */
    fun endSegment() {
        value = combine(value, partial)
        startSegment()
    }

    /**
     * The transcript so far plus [segment], the latest partial result. During long speech, and
     * after a pause, some recognisers close an utterance internally without a final result and
     * start the partials over: Google's on a Samsung phone sends an empty partial when speech
     * resumes, then partials for the new utterance alone. The text before such a restart is kept
     * here, or everything said before it would be lost.
     */
    fun preview(segment: String): String {
        val next = segment.trim()
        if (next.isEmpty()) {
            keepPartial()
            return value
        }
        val now = clock()
        val paused = lastPartialAt?.let { now - it >= PAUSE_MILLIS } ?: false
        lastPartialAt = now
        if (startedOver(partial, next, paused)) keepPartial()
        partial = next
        return combine(value, partial)
    }

    /** Moves the utterance in progress into the transcript; its partials have stopped revising it. */
    private fun keepPartial() {
        value = combine(value, partial)
        keptFromSegment = combine(keptFromSegment, partial)
        partial = ""
    }

    private fun startSegment() {
        partial = ""
        segmentStart = value
        keptFromSegment = ""
        lastPartialAt = null
    }

    /**
     * Whether [next] begins a new utterance instead of revising [previous]. A revision keeps the
     * opening words. After a [paused] gap, any partial that does not is a new utterance. Without
     * one, it must also be much shorter, and short partials are never treated as a restart,
     * since recognisers often rewrite the first word or two while the speaker is still talking.
     */
    private fun startedOver(
        previous: String,
        next: String,
        paused: Boolean,
    ): Boolean {
        if (previous.isEmpty() || next.isEmpty()) return false
        if (openingOf(previous) == openingOf(next)) return false
        if (paused) return !normalized(next).startsWith(normalized(previous))
        return previous.length >= MIN_RESTART_CHARS && next.length * 2 <= previous.length
    }

    private fun openingOf(text: String): String {
        val words = text.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
        return if (words.size > 1) words.take(2).joinToString(" ") else text.lowercase().take(OPENING_CHARS)
    }

    private fun normalized(text: String): String = text.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")

    /**
     * The part of [text] a repeat check can compare: recognisers often punctuate and space the
     * same words differently, which is not a second utterance. Combining marks stay, because in
     * scripts such as Devanagari or Thai they are what tells two words apart.
     */
    private fun lettersAndDigits(text: String): String = text.filter { it.isLetterOrDigit() || it.category in COMBINING_MARKS }.lowercase()

    private fun combine(
        prefix: String,
        segment: String,
    ): String = joinSpeech(prefix, segment)

    internal companion object {
        private const val MIN_RESTART_CHARS = 40

        /** Partials stop while the speaker is silent; a gap this long between two is a pause. */
        private const val PAUSE_MILLIS = 1_200L
        private const val OPENING_CHARS = 4

        private val COMBINING_MARKS =
            setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)

        private val NO_SPACE_BEFORE_PUNCTUATION =
            setOf('、', '。', '，', '．', ',', '.', '!', '?', '！', '？', ':', ';', '：', '；')
        private val OPENING_PUNCTUATION = setOf('(', '[', '{', '（', '「', '『', '【')

        /**
         * [prefix] followed by [segment], with a space between them where the language uses one.
         * Also joins dictation to text already in the composer.
         */
        fun joinSpeech(
            prefix: String,
            segment: String,
        ): String {
            val next = segment.trim()
            if (next.isEmpty()) return prefix
            if (prefix.isEmpty()) return next

            val separator =
                if (prefix.last().isWhitespace() || next.first().isWhitespace() ||
                    prefix.last().isCjk() || next.first().isCjk() ||
                    prefix.last() in NO_SPACE_BEFORE_PUNCTUATION || next.first() in OPENING_PUNCTUATION
                ) {
                    ""
                } else {
                    " "
                }
            return prefix + separator + next
        }

        private fun Char.isCjk(): Boolean = this in '\u3040'..'\u30ff' || this in '\u3400'..'\u4dbf' || this in '\u4e00'..'\u9fff'
    }
}
