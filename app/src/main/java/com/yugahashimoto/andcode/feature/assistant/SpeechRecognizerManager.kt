package com.yugahashimoto.andcode.feature.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.yugahashimoto.andcode.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.coroutines.EmptyCoroutineContext

private const val TAG = "SpeechRecognizerManager"
private const val CLEANUP_DELAY_MS = 300L
private const val MAX_RESULTS = 3

// A short pause is common in the middle of a sentence. Giving the recognizer more time here
// avoids finalizing a segment before the user has finished the thought; chat then starts the next
// segment after a genuine recognition result so long dictation remains in one composer value.
//
// Int, not Long: these extras are read with Bundle.getInt, and a Long is dropped for the default
// ("expected Integer but value was a java.lang.Long" in the recognizer's log) - which is how this
// spent a release having no effect at all.
private const val SILENCE_LENGTH_MS = 3000

// Settings.Secure.VOICE_RECOGNITION_SERVICE, read by name as in AssistantStatus: the constant
// is not public API, the key itself is readable.
private const val VOICE_RECOGNITION_SERVICE_SETTING = "voice_recognition_service"

/**
 * Manages the platform speech recognizer.
 */
class SpeechRecognizerManager(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    /**
     * Checks whether speech recognition is available on this device.
     *
     * The platform check counts this app's own stub recognition service, so on modern Android
     * availability means an external service was actually found; below API 31 there is no
     * explicit-component overload to select one with, so the platform default has to do.
     */
    fun isAvailable(): Boolean = RecognitionServices.isAvailable(context)

    /**
     * Starts listening and returns the results as a Flow. The caller must pass the user's
     * language tag; there is no default so a missing locale can never silently fall back to
     * the wrong language.
     */
    fun startListening(language: String): Flow<SpeechResult> =
        callbackFlow {
            Log.d(TAG, "startListening called")

            recognizer?.let { rec ->
                try {
                    rec.cancel()
                    rec.destroy()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up previous recognizer", e)
                }
                recognizer = null
            }

            delay(CLEANUP_DELAY_MS)

            val appContext = context.applicationContext
            val newRecognizer = RecognitionServices.create(appContext)
            recognizer = newRecognizer

            newRecognizer.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        trySend(SpeechResult.Ready)
                    }

                    override fun onBeginningOfSpeech() {
                        trySend(SpeechResult.Listening)
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        trySend(SpeechResult.Processing)
                    }

                    override fun onError(error: Int) {
                        val errorMessage =
                            when (error) {
                                SpeechRecognizer.ERROR_AUDIO -> context.getString(R.string.speech_error_audio)
                                SpeechRecognizer.ERROR_CLIENT -> context.getString(R.string.speech_error_client)
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> context.getString(R.string.speech_error_permissions)
                                SpeechRecognizer.ERROR_NETWORK -> context.getString(R.string.speech_error_network)
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> context.getString(R.string.speech_error_network_timeout)
                                SpeechRecognizer.ERROR_NO_MATCH -> context.getString(R.string.speech_error_no_match)
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> context.getString(R.string.speech_error_busy)
                                SpeechRecognizer.ERROR_SERVER -> context.getString(R.string.speech_error_server)
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> context.getString(R.string.speech_error_timeout)
                                else -> context.getString(R.string.speech_error_unknown, error)
                            }

                        trySend(SpeechResult.Error(errorMessage, error))
                        close()
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)

                        if (!matches.isNullOrEmpty()) {
                            trySend(
                                SpeechResult.Result(
                                    text = matches[0],
                                    confidence = confidence?.getOrNull(0) ?: 0f,
                                    alternatives = matches.drop(1),
                                ),
                            )
                        } else {
                            trySend(SpeechResult.Error(context.getString(R.string.speech_error_no_result), SpeechRecognizer.ERROR_NO_MATCH))
                        }
                        close()
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!matches.isNullOrEmpty()) {
                            trySend(SpeechResult.PartialResult(matches[0]))
                        }
                    }

                    override fun onEvent(
                        eventType: Int,
                        params: Bundle?,
                    ) {}
                },
            )

            val intent =
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_RESULTS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_LENGTH_MS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_LENGTH_MS)
                }

            Dispatchers.Main.dispatch(
                EmptyCoroutineContext,
                Runnable {
                    try {
                        newRecognizer.startListening(intent)
                    } catch (e: Exception) {
                        trySend(SpeechResult.Error(context.getString(R.string.speech_error_start, e.message)))
                        close()
                    }
                },
            )

            awaitClose {
                Dispatchers.Main.dispatch(
                    EmptyCoroutineContext,
                    Runnable {
                        try {
                            newRecognizer.cancel()
                            newRecognizer.destroy()
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to destroy recognizer", e)
                        }
                        if (recognizer == newRecognizer) {
                            recognizer = null
                        }
                    },
                )
            }
        }

    /**
     * Stop listening manually
     */
    fun stopListening() {
        // No-op, flow cancellation triggers cleanup
    }

    /**
     * Completely destroy the recognizer resources
     */
    fun destroy() {
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to destroy recognizer", e)
        }
        recognizer = null
    }
}

/** One service answering the recognition-service intent, as plain strings for testability. */
internal data class RecognitionServiceCandidate(
    val packageName: String,
    val className: String,
)

/**
 * Picks the service [SpeechRecognizerManager] binds to.
 *
 * This app's own stub is never eligible: it exists only to satisfy the voice-interaction
 * metadata, has no implementation behind it, and would swallow every session. Google's
 * service wins over the rest because it is the one guaranteed to be present wherever the
 * platform recogniser works at all; the remaining order is the package manager's.
 */
internal object RecognitionServiceSelector {
    private const val GOOGLE_PACKAGE = "com.google.android.googlequicksearchbox"
    private const val GOOGLE_CLASS = "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"

    fun select(
        candidates: List<RecognitionServiceCandidate>,
        ownPackage: String,
    ): RecognitionServiceCandidate? {
        val external = candidates.filter { it.packageName != ownPackage }
        return external.firstOrNull { it.packageName == GOOGLE_PACKAGE && it.className == GOOGLE_CLASS }
            ?: external.firstOrNull { it.packageName == GOOGLE_PACKAGE }
            ?: external.firstOrNull()
    }
}

/**
 * Creates recognisers bound to an external recognition service.
 *
 * The platform default (no component) is whatever `Settings.Secure` calls the selected voice
 * recognition service, and two states of that setting both break it instantly: empty, which
 * the framework turns into an immediate ERROR_CLIENT, and pointing at this app's own stub
 * service (which is where it points once AndCode is the default assistant, because our
 * voice-interaction metadata names the stub). Neither is recoverable from here, so an
 * external service is picked explicitly instead; below API 31 there is no explicit-component
 * overload, and the platform default is the only option.
 *
 * Every caller goes through here — chat dictation, the voice assistant session and the
 * quick-input widget all used to create the recogniser in their own way, and each of them
 * would have hit the same instant failure on its own.
 */
internal object RecognitionServices {
    fun isAvailable(context: Context): Boolean =
        component(context) != null ||
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && SpeechRecognizer.isRecognitionAvailable(context))

    fun create(context: Context): SpeechRecognizer {
        val appContext = context.applicationContext
        val serviceComponent = component(appContext)
        // The selected-system-service value is logged because it is the difference between
        // the two instant-ERROR_CLIENT states above, and it is otherwise invisible:
        // neither the settings screen nor this app can change it.
        val systemSelected =
            Settings.Secure.getString(appContext.contentResolver, VOICE_RECOGNITION_SERVICE_SETTING)
        Log.i(
            TAG,
            "Recognition service: ${serviceComponent?.flattenToShortString() ?: "platform default"} " +
                "(system selected: $systemSelected)",
        )
        return if (serviceComponent != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.createSpeechRecognizer(appContext, serviceComponent)
        } else {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        }
    }

    private fun component(context: Context): ComponentName? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val selected =
            RecognitionServiceSelector.select(
                candidates = candidates(context),
                ownPackage = context.packageName,
            ) ?: return null
        return ComponentName(selected.packageName, selected.className)
    }

    /** All services answering the recognition-service intent that this app may bind to. */
    private fun candidates(context: Context): List<RecognitionServiceCandidate> {
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val resolved =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentServices(intent, 0)
            }
        return resolved.mapNotNull { resolveInfo ->
            resolveInfo.serviceInfo?.let { service ->
                RecognitionServiceCandidate(service.packageName, service.name)
            }
        }
    }
}

/**
 * A speech recognition result.
 */
sealed interface SpeechResult {
    data object Ready : SpeechResult

    data object Listening : SpeechResult

    data object Processing : SpeechResult

    data class PartialResult(val text: String) : SpeechResult

    data class Result(
        val text: String,
        val confidence: Float,
        val alternatives: List<String>,
    ) : SpeechResult

    data class Error(val message: String, val code: Int? = null) : SpeechResult
}
