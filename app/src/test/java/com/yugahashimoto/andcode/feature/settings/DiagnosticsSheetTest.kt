package com.yugahashimoto.andcode.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticsSheetTest {
    @Test
    fun `device name joins maker and model`() {
        assertEquals("Xiaomi 23090RA98G", deviceModelName(manufacturer = "Xiaomi", model = "23090RA98G"))
    }

    @Test
    fun `device name capitalises a lower-case maker`() {
        assertEquals("Samsung SM-E625F", deviceModelName(manufacturer = "samsung", model = "SM-E625F"))
    }

    @Test
    fun `device name does not repeat a maker the model already names`() {
        assertEquals("Google Pixel 8", deviceModelName(manufacturer = "Google", model = "Google Pixel 8"))
    }

    @Test
    fun `device name falls back when the model is missing`() {
        assertEquals("Xiaomi", deviceModelName(manufacturer = "Xiaomi", model = ""))
        assertEquals("Unknown", deviceModelName(manufacturer = "", model = ""))
    }
}
