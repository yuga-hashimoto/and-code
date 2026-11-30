package com.yugahashimoto.andcode.feature.assistant

import android.speech.SpeechRecognizer

/** What chat dictation should do once a recognition segment has ended in an error. */
internal enum class VoiceDictationOutcome {
    /** Open another segment: the recogniser heard nothing, which is not a failure yet. */
    RESTART,

    /** Stop listening quietly, keeping what has been dictated so far. */
    FINISH,

    /** Stop listening and put the error in front of the user. */
    REPORT,
}

/**
 * Dictation runs as a chain of recognition segments, and a segment that heard nothing ends in an
 * error rather than an empty result. Reporting every one of those stopped dictation at the first
 * pause and showed "could not recognise" for what was really just a silent moment, so silence is
 * only worth saying out loud once nothing at all has been heard for several segments in a row.
 */
internal object VoiceDictationPolicy {
    /** How many silent segments in a row before silence is reported rather than retried. */
    const val MAX_SILENT_SEGMENTS = 3

    /**
     * With [keepListeningThroughPauses], how many silent segments in a row end dictation that has
     * already heard something. Each one lasts until the recogniser's own silence timeout, so this
     * is a pause of the better part of a minute, not a breath between sentences.
     */
    const val MAX_PAUSE_SEGMENTS = 8

    /**
     * [keepListeningThroughPauses] is for chat dictation, which the user stops with the microphone
     * button: a pause to think must not end it. The voice assistant leaves it off, so a pause
     * after speaking still submits what was said.
     */
    fun outcomeFor(
        code: Int?,
        hasTranscript: Boolean,
        consecutiveFailures: Int,
        keepListeningThroughPauses: Boolean = false,
    ): VoiceDictationOutcome =
        when {
            !isTransient(code) -> VoiceDictationOutcome.REPORT
            hasTranscript && !keepListeningThroughPauses -> VoiceDictationOutcome.FINISH
            hasTranscript && consecutiveFailures < MAX_PAUSE_SEGMENTS -> VoiceDictationOutcome.RESTART
            hasTranscript -> VoiceDictationOutcome.FINISH
            consecutiveFailures < MAX_SILENT_SEGMENTS -> VoiceDictationOutcome.RESTART
            else -> VoiceDictationOutcome.REPORT
        }

    /**
     * Errors that say "nothing was heard this time" rather than "something is wrong". A missing
     * code means the recogniser never started, which retrying cannot fix.
     */
    private fun isTransient(code: Int?): Boolean =
        code == SpeechRecognizer.ERROR_NO_MATCH ||
            code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
            code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
}

/**
 * Counts consecutive recognition segments that heard nothing.
 *
 * A segment that produced a non-blank partial or a final result was not silent, even when it
 * ended in "no match": resetting only on a final result made eight segments of ordinary speech
 * look like a long pause. Finishing the same segment twice (an error followed by the end of the
 * recogniser's collection) does not count it twice.
 */
internal class VoiceDictationSilenceTracker {
    private var silentSegments = 0
    private var heardInSegment = false
    private var segmentOpen = false

    /** Starts a recognition segment; its partials and result belong to a fresh silence count. */
    fun startSegment() {
        heardInSegment = false
        segmentOpen = true
    }

    fun onPartial(text: String) {
        if (text.isNotBlank()) heardInSegment = true
    }

    fun onResult(text: String) {
        if (text.isBlank()) return
        silentSegments = 0
        heardInSegment = true
    }

    /** Ends the segment in progress and returns how many segments in a row heard nothing. */
    fun endSegment(): Int {
        if (segmentOpen) {
            silentSegments = if (heardInSegment) 0 else silentSegments + 1
            heardInSegment = false
            segmentOpen = false
        }
        return silentSegments
    }
}
