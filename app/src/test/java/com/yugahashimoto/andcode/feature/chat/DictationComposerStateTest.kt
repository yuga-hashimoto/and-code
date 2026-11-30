package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationComposerStateTest {
    @Test
    fun `the composer text is captured once when dictation starts`() {
        val started =
            DictationComposerState()
                .afterDictationChanged(dictating = true, composerText = "typed")

        assertEquals("typed", started.textBeforeDictation)

        val nextPartial =
            started.afterDictationChanged(dictating = true, composerText = "typed said")

        assertEquals("typed", nextPartial.textBeforeDictation)
    }

    @Test
    fun `a capture restored mid-dictation is not taken from the transcript again`() {
        val restored = DictationComposerState(textBeforeDictation = "typed", captured = true)

        val afterReturn =
            restored.afterDictationChanged(dictating = true, composerText = "typed said")

        assertEquals(restored, afterReturn)
    }

    @Test
    fun `ending dictation clears the capture for the next one`() {
        val idle =
            DictationComposerState(textBeforeDictation = "typed", captured = true)
                .afterDictationChanged(dictating = false, composerText = "typed said")

        assertEquals(DictationComposerState(), idle)

        val restarted = idle.afterDictationChanged(dictating = true, composerText = "typed said more")

        assertEquals("typed said more", restarted.textBeforeDictation)
    }
}
