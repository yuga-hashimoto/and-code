package com.yugahashimoto.andcode.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecognitionServiceSelectorTest {
    private val own = RecognitionServiceCandidate(OWN_PACKAGE, "com.example.own.StubRecognitionService")
    private val google =
        RecognitionServiceCandidate(
            "com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService",
        )
    private val other = RecognitionServiceCandidate("com.example.other", "com.example.other.Recognizer")

    @Test
    fun `prefers the Google service over our own stub and other services`() {
        assertEquals(google, RecognitionServiceSelector.select(listOf(own, other, google), OWN_PACKAGE))
    }

    @Test
    fun `prefers the exact Google service over other Google-package services`() {
        val variant =
            RecognitionServiceCandidate(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.SomeVariantService",
            )

        assertEquals(google, RecognitionServiceSelector.select(listOf(own, variant, google), OWN_PACKAGE))
    }

    @Test
    fun `falls back to any service from the Google package`() {
        val variant =
            RecognitionServiceCandidate(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.SomeVariantService",
            )

        assertEquals(variant, RecognitionServiceSelector.select(listOf(own, variant, other), OWN_PACKAGE))
    }

    @Test
    fun `uses the first external service when Google is absent`() {
        assertEquals(other, RecognitionServiceSelector.select(listOf(own, other), OWN_PACKAGE))
    }

    @Test
    fun `never selects our own stub`() {
        assertNull(RecognitionServiceSelector.select(listOf(own), OWN_PACKAGE))
        assertNull(RecognitionServiceSelector.select(emptyList(), OWN_PACKAGE))
    }

    private companion object {
        const val OWN_PACKAGE = "com.example.app"
    }
}
