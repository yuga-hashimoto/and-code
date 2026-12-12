package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentImageSizeTest {
    @Test
    fun `a phone screenshot is kept at full size`() {
        assertEquals(1, AttachmentImageSize.sampleSize(1080, 2400))
    }

    @Test
    fun `a 12 MP photo is halved, not quartered as with the old 1024 px cap`() {
        assertEquals(2, AttachmentImageSize.sampleSize(4000, 3000))
    }

    @Test
    fun `a long screenshot keeps readable width`() {
        val sample = AttachmentImageSize.sampleSize(1080, 10_000)
        assertEquals(2, sample)
        assertTrue(1080 / sample >= 540)
    }

    @Test
    fun `the long edge stays under the providers limit`() {
        val sample = AttachmentImageSize.sampleSize(400, 20_000)
        assertTrue(20_000 / sample <= AttachmentImageSize.MAX_DIMENSION)
    }

    @Test
    fun `a 50 MP photo fits the pixel budget`() {
        val sample = AttachmentImageSize.sampleSize(8160, 6120)
        assertTrue((8160L / sample) * (6120L / sample) <= AttachmentImageSize.MAX_PIXELS)
    }
}
