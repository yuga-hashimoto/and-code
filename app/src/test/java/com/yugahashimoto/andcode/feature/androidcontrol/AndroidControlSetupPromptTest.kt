package com.yugahashimoto.andcode.feature.androidcontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidControlSetupPromptTest {
    @Test
    fun `shows when the toggle turns on`() {
        assertTrue(shouldShowAndroidControlSetup(enabled = true, wasEnabled = false))
    }

    /** An MCP server that was already on when the screen opened must not pop the sheet again. */
    @Test
    fun `does not show when the toggle was already on`() {
        assertFalse(shouldShowAndroidControlSetup(enabled = true, wasEnabled = true))
    }

    @Test
    fun `does not show when the toggle turns off`() {
        assertFalse(shouldShowAndroidControlSetup(enabled = false, wasEnabled = true))
    }

    @Test
    fun `does not show when the toggle stays off`() {
        assertFalse(shouldShowAndroidControlSetup(enabled = false, wasEnabled = false))
    }
}
