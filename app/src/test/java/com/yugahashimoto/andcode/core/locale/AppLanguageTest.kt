package com.yugahashimoto.andcode.core.locale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppLanguageTest {
    @Test
    fun `turkish is supported and mapped to its locale`() {
        assertTrue("tr" in AppLanguage.supported)
        assertEquals(Locale("tr"), AppLanguage.localeFor("tr"))
    }
}
