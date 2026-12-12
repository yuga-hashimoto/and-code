package com.yugahashimoto.andcode.feature.assistant

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Placeholder recognition service, declared because a VoiceInteractionService must name one.
 * AndCode has no speech recognition engine of its own: its dictation and assistant session bind
 * an external recogniser explicitly (SpeechPermissions.createSpeechRecognizerWithBoundComponent)
 * precisely because selecting AndCode as the default assistant would otherwise make this stub the
 * system default voice recognition service. Failing fast here gives any other caller a prompt
 * ERROR_CLIENT instead of a session that never calls back.
 */
class AndCodeRecognitionService : RecognitionService() {
    override fun onStartListening(
        intent: Intent?,
        listener: Callback?,
    ) {
        Log.w(TAG, "Recognition requested from AndCodeRecognitionService, which has no engine")
        listener?.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit

    private companion object {
        const val TAG = "AndCodeRecognitionService"
    }
}
