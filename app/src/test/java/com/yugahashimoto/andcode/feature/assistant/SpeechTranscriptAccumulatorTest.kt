package com.yugahashimoto.andcode.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechTranscriptAccumulatorTest {
    @Test
    fun `concatenates Japanese recognition segments without adding spaces`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.append("前半")
        accumulator.append("後半")

        assertEquals("前半後半", accumulator.text)
    }

    @Test
    fun `keeps a word boundary between Latin recognition segments`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.append("hello")
        accumulator.append("world")

        assertEquals("hello world", accumulator.text)
    }

    @Test
    fun `keeps speech from before the recogniser started its partials over`() {
        val accumulator = SpeechTranscriptAccumulator()
        val first = "so the first thing I want to explain is how the handoff tool moves projects"

        accumulator.preview("so the first thing")
        accumulator.preview(first)
        val restarted = accumulator.preview("between devices")
        accumulator.append("between devices without losing work")

        assertEquals("$first between devices", restarted)
        assertEquals("$first between devices without losing work", accumulator.text)
    }

    @Test
    fun `a revised partial replaces the previous one instead of adding to it`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("the quick brown fox jumps over the lazy dog near the river")
        val revised = accumulator.preview("the quick brown fox jumped over the lazy dog by the river")
        accumulator.append("the quick brown fox jumped over the lazy dog by the river bank")

        assertEquals("the quick brown fox jumped over the lazy dog by the river", revised)
        assertEquals("the quick brown fox jumped over the lazy dog by the river bank", accumulator.text)
    }

    @Test
    fun `a rewritten first word in a short partial is not mistaken for a restart`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("I want")
        accumulator.preview("Hi")
        accumulator.append("Hi there")

        assertEquals("Hi there", accumulator.text)
    }

    @Test
    fun `speech heard only as a partial survives the end of its segment`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("first thought")
        accumulator.endSegment()
        val next = accumulator.preview("second")

        assertEquals("first thought second", next)
        accumulator.append("second thought")
        assertEquals("first thought second thought", accumulator.text)
    }

    @Test
    fun `ending a segment after its final result adds nothing twice`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("hello wor")
        accumulator.append("hello world")
        accumulator.endSegment()
        accumulator.endSegment()

        assertEquals("hello world", accumulator.text)
    }

    private class FakeClock {
        var now = 0L

        fun at(millis: Long): FakeClock = apply { now = millis }
    }

    @Test
    fun `speech after a pause in the same segment is added, not swapped in`() {
        val clock = FakeClock()
        val accumulator = SpeechTranscriptAccumulator { clock.now }

        clock.at(0)
        accumulator.preview("hello there")
        clock.at(300)
        accumulator.preview("hello there friend")
        clock.at(3_000)
        val afterPause = accumulator.preview("and")
        clock.at(3_300)
        accumulator.preview("and more")
        accumulator.append("and more stuff")

        assertEquals("hello there friend and", afterPause)
        assertEquals("hello there friend and more stuff", accumulator.text)
    }

    @Test
    fun `a final result that repeats the whole segment is not added twice`() {
        val clock = FakeClock()
        val accumulator = SpeechTranscriptAccumulator { clock.now }

        clock.at(0)
        accumulator.preview("hello there friend")
        clock.at(3_000)
        accumulator.preview("and more")
        accumulator.append("Hello there friend and more stuff")

        assertEquals("Hello there friend and more stuff", accumulator.text)
    }

    @Test
    fun `a final result that repeats the segment with different punctuation is not added twice`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("hello there friend")
        accumulator.preview("")
        accumulator.preview("and more")
        accumulator.append("Hello there, friend. And more.")

        assertEquals("Hello there, friend. And more.", accumulator.text)
    }

    @Test
    fun `a Japanese final result that repeats the segment with punctuation is not added twice`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("こんにちは")
        accumulator.preview("")
        accumulator.preview("元気です")
        accumulator.append("こんにちは、元気です。")

        assertEquals("こんにちは、元気です。", accumulator.text)
    }

    @Test
    fun `text kept before the final has to contain letters or digits to be a repeat`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("...")
        accumulator.preview("")
        accumulator.append("... hello")

        assertEquals("...... hello", accumulator.text)
    }

    @Test
    fun `an empty final result keeps what the partials said`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("hello")
        accumulator.append("")

        assertEquals("hello", accumulator.text)
    }

    @Test
    fun `words that differ only in a vowel sign are not a repeat`() {
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("का")
        accumulator.preview("")
        accumulator.append("की बात")

        assertEquals("का की बात", accumulator.text)
    }

    @Test
    fun `a pause before a revision of the same words is not a new utterance`() {
        val clock = FakeClock()
        val accumulator = SpeechTranscriptAccumulator { clock.now }

        clock.at(0)
        accumulator.preview("hello there")
        clock.at(2_000)
        val revised = accumulator.preview("hello there friend")

        assertEquals("hello there friend", revised)
    }

    @Test
    fun `an empty partial when speech resumes keeps the utterance before it`() {
        // Recorded from Google's recogniser on a Samsung phone: after a pause it reports the end and
        // start of speech, sends an empty partial, then partials for the new utterance alone.
        val accumulator = SpeechTranscriptAccumulator()

        accumulator.preview("")
        accumulator.preview("so this is a test to check if the listening module can write")
        accumulator.preview("")
        accumulator.preview(" sentences")
        val shown = accumulator.preview(" sentences continuously")
        accumulator.endSegment()

        assertEquals("so this is a test to check if the listening module can write sentences continuously", shown)
        assertEquals(shown, accumulator.text)
    }

    @Test
    fun `dictation joins text already in the composer`() {
        assertEquals("typed first said next", SpeechTranscriptAccumulator.joinSpeech("typed first", " said next"))
        assertEquals("typed first\nsaid next", SpeechTranscriptAccumulator.joinSpeech("typed first\n", "said next"))
        assertEquals("said next", SpeechTranscriptAccumulator.joinSpeech("", "said next"))
        assertEquals("前半後半", SpeechTranscriptAccumulator.joinSpeech("前半", "後半"))
    }
}
