package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BuiltInMcpOptInCatalogTest {
    @Test
    fun `first-time or post-update user is prompted for unprompted disabled mcp`() {
        val prefs = AppPreferences(androidDeviceControlEnabled = false, promptedMcpOptInIds = emptySet())
        val pending = BuiltInMcpOptInCatalog.nextPendingPrompt(prefs)
        assertEquals("and-code-android", pending?.id)
    }

    @Test
    fun `already prompted or manually enabled mcp is skipped`() {
        val prompted = AppPreferences(androidDeviceControlEnabled = false, promptedMcpOptInIds = setOf("and-code-android"))
        assertNull(BuiltInMcpOptInCatalog.nextPendingPrompt(prompted))

        val manuallyEnabled = AppPreferences(androidDeviceControlEnabled = true, promptedMcpOptInIds = emptySet())
        assertNull(BuiltInMcpOptInCatalog.nextPendingPrompt(manuallyEnabled))
    }

    @Test
    fun `adding a future mcp entry prompts existing users who already answered earlier entries`() {
        val futureEntry =
            BuiltInMcpOptInEntry(
                id = "and-code-future",
                titleRes = 0,
                descriptionRes = 0,
                isEnabled = { false },
                setEnabled = { _, _ -> },
            )
        val catalog = BuiltInMcpOptInCatalog.entries + futureEntry
        val existingUser = AppPreferences(promptedMcpOptInIds = setOf("and-code-android"))

        val pending = BuiltInMcpOptInCatalog.nextPendingPrompt(existingUser, catalog = catalog)
        assertEquals("and-code-future", pending?.id)
    }
}
