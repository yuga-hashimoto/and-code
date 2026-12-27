package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SetupGuideProgressTest {
    private fun at(step: Int) = SetupGuideProgress(step, setOf("opencode"), fullDevelopmentTools = false)

    @Test
    fun `the guide reopens at the step it was left on`() {
        assertEquals(1, at(1).resumeStep())
        assertEquals(2, at(2).resumeStep())
        assertEquals(4, at(4).resumeStep())
        assertEquals(5, at(5).resumeStep())
    }

    @Test
    fun `a download the app was killed in goes back to the step that starts it`() {
        assertEquals(2, at(SetupGuideProgress.DOWNLOAD_STEP).resumeStep())
    }
}
