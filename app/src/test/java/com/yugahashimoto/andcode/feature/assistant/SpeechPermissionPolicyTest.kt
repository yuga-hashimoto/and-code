package com.yugahashimoto.andcode.feature.assistant

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPermissionPolicyTest {
    private fun actionFor(
        code: Int? = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
        recordAudioGranted: Boolean = true,
        micAppOpAllowed: Boolean = true,
        recognitionServicePackage: String? = OTHER_RECOGNIZER,
    ): SpeechPermissionAction =
        SpeechPermissionPolicy.actionFor(
            code = code,
            recordAudioGranted = recordAudioGranted,
            micAppOpAllowed = micAppOpAllowed,
            recognitionServicePackage = recognitionServicePackage,
            ownPackage = OWN_PACKAGE,
        )

    @Test
    fun `other recogniser errors are not permission actions`() {
        assertEquals(
            SpeechPermissionAction.REPORT_ONLY,
            actionFor(code = SpeechRecognizer.ERROR_NETWORK, recordAudioGranted = false),
        )
        assertEquals(SpeechPermissionAction.REPORT_ONLY, actionFor(code = null))
    }

    @Test
    fun `a missing RECORD_AUDIO grant asks for that permission`() {
        assertEquals(
            SpeechPermissionAction.REQUEST_MIC_PERMISSION,
            actionFor(recordAudioGranted = false),
        )
    }

    @Test
    fun `a granted permission blocked by the microphone app op opens this app's settings`() {
        assertEquals(
            SpeechPermissionAction.OPEN_OWN_APP_SETTINGS,
            actionFor(micAppOpAllowed = false),
        )
    }

    @Test
    fun `when this app is the default recogniser the voice input settings open`() {
        assertEquals(
            SpeechPermissionAction.OPEN_VOICE_INPUT_SETTINGS,
            actionFor(recognitionServicePackage = OWN_PACKAGE),
        )
    }

    @Test
    fun `a granted permission refused by another recogniser opens that app's settings`() {
        // The missing grant is on the recogniser's side (or Android 15+ withheld its microphone
        // capability); asking this app for RECORD_AUDIO would change nothing, but the refusing
        // app's own settings page is where its microphone permission can be granted.
        assertEquals(SpeechPermissionAction.OPEN_RECOGNIZER_APP_SETTINGS, actionFor())
    }

    @Test
    fun `a granted permission refused by an unknown recogniser is only reported`() {
        // Without a package there is no app whose settings page could grant the permission.
        assertEquals(
            SpeechPermissionAction.REPORT_ONLY,
            actionFor(recognitionServicePackage = null),
        )
    }

    @Test
    fun `an unset default binds an external recogniser`() {
        listOf(null, "", "/.Stub").forEach { unsetDefault ->
            assertEquals(
                EXTERNAL_SERVICE_COMPONENT,
                SpeechPermissionPolicy.externalRecognitionComponent(
                    defaultFlattened = unsetDefault,
                    candidateFlattened = listOf(SELF_STUB_COMPONENT, EXTERNAL_SERVICE_COMPONENT),
                    ownPackage = OWN_PACKAGE,
                ),
            )
        }
    }

    @Test
    fun `Google's recogniser is preferred when the default is this app`() {
        assertEquals(
            EXTERNAL_SERVICE_COMPONENT,
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = SELF_STUB_COMPONENT,
                candidateFlattened = listOf(OTHER_EXTERNAL_COMPONENT, EXTERNAL_SERVICE_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `Google's recogniser is preferred when the default is unset`() {
        assertEquals(
            EXTERNAL_SERVICE_COMPONENT,
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = null,
                candidateFlattened = listOf(OTHER_EXTERNAL_COMPONENT, EXTERNAL_SERVICE_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `the first external candidate is chosen when Google's is not installed`() {
        assertEquals(
            OTHER_EXTERNAL_COMPONENT,
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = SELF_STUB_COMPONENT,
                candidateFlattened = listOf(SELF_STUB_COMPONENT, OTHER_EXTERNAL_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `an external default is left alone`() {
        assertNull(
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = EXTERNAL_SERVICE_COMPONENT,
                candidateFlattened = listOf(OTHER_EXTERNAL_COMPONENT, SELF_STUB_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `only this app's stub yields no external recogniser`() {
        listOf(SELF_STUB_COMPONENT, null).forEach { default ->
            assertNull(
                SpeechPermissionPolicy.externalRecognitionComponent(
                    defaultFlattened = default,
                    candidateFlattened = listOf(SELF_STUB_COMPONENT),
                    ownPackage = OWN_PACKAGE,
                ),
            )
        }
    }

    @Test
    fun `an empty candidate list yields no external recogniser`() {
        assertNull(
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = SELF_STUB_COMPONENT,
                candidateFlattened = emptyList(),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `candidates without a package are not external`() {
        assertNull(
            SpeechPermissionPolicy.externalRecognitionComponent(
                defaultFlattened = SELF_STUB_COMPONENT,
                candidateFlattened = listOf("", "/.SpeechService"),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `an external recognition service is available`() {
        assertTrue(
            SpeechPermissionPolicy.hasExternalRecognitionService(
                candidateFlattened = listOf(SELF_STUB_COMPONENT, EXTERNAL_SERVICE_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `only this app's stub is not an available external recognition service`() {
        assertFalse(
            SpeechPermissionPolicy.hasExternalRecognitionService(
                candidateFlattened = listOf(SELF_STUB_COMPONENT),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `no candidates means no external recognition service`() {
        assertFalse(
            SpeechPermissionPolicy.hasExternalRecognitionService(
                candidateFlattened = emptyList(),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `candidates without a package are not available external services`() {
        assertFalse(
            SpeechPermissionPolicy.hasExternalRecognitionService(
                candidateFlattened = listOf("", "/.SpeechService"),
                ownPackage = OWN_PACKAGE,
            ),
        )
    }

    @Test
    fun `flattened components reduce to their package`() {
        assertEquals(
            OWN_PACKAGE,
            SpeechPermissionPolicy.packageOfFlattenedComponent(SELF_STUB_COMPONENT),
        )
        assertEquals(
            OWN_PACKAGE,
            SpeechPermissionPolicy.packageOfFlattenedComponent(OWN_PACKAGE),
        )
        assertNull(SpeechPermissionPolicy.packageOfFlattenedComponent(null))
        assertNull(SpeechPermissionPolicy.packageOfFlattenedComponent(""))
        assertNull(SpeechPermissionPolicy.packageOfFlattenedComponent("/.SelfStub"))
    }

    private companion object {
        const val OWN_PACKAGE = "com.yugahashimoto.andcode"
        const val OTHER_RECOGNIZER = "com.google.android.googlequicksearchbox"
        const val SELF_STUB_COMPONENT = "com.yugahashimoto.andcode/.SelfStub"
        const val EXTERNAL_SERVICE_COMPONENT = "com.google.android.googlequicksearchbox/.SpeechService"
        const val OTHER_EXTERNAL_COMPONENT = "com.example.recognizer/.SpeechService"
    }
}
