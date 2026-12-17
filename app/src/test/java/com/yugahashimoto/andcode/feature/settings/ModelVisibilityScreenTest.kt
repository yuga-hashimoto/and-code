package com.yugahashimoto.andcode.feature.settings

import androidx.compose.ui.state.ToggleableState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelVisibilityScreenTest {
    @Test
    fun `header state follows how many of the provider's models are visible`() {
        assertEquals(ToggleableState.On, providerVisibilityState(visibleCount = 3, total = 3))
        assertEquals(ToggleableState.Off, providerVisibilityState(visibleCount = 0, total = 3))
        assertEquals(ToggleableState.Indeterminate, providerVisibilityState(visibleCount = 1, total = 3))
    }

    @Test
    fun `tapping a mixed or hidden group shows all and a fully shown group hides all`() {
        assertTrue(showAllOnToggle(ToggleableState.Indeterminate))
        assertTrue(showAllOnToggle(ToggleableState.Off))
        assertFalse(showAllOnToggle(ToggleableState.On))
    }
}
