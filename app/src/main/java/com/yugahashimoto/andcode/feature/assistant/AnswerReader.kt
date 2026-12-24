package com.yugahashimoto.andcode.feature.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Reads finished chat answers aloud while the speaker switch by the message box is on (#873).
 *
 * One reader serves the whole app, so an answer keeps playing while the user is in another app,
 * and a new answer cuts the one before short instead of queueing behind it. The voice settings are
 * read again for each answer, so a change there applies to the next one.
 */
internal class AnswerReader(
    context: Context,
    private val enabled: () -> Boolean,
    private val ttsSettings: () -> TtsSettings,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var manager: TTSManager? = null
    private var reading: Job? = null

    @Synchronized
    fun read(answer: String) {
        val text = answer.trim()
        if (text.isEmpty() || !enabled()) return
        val configuration = TtsConfiguration.from(ttsSettings())
        val tts = manager?.also { it.configure(configuration) } ?: TTSManager(appContext, configuration).also { manager = it }
        reading?.cancel()
        reading = scope.launch { tts.speak(text) }
    }

    @Synchronized
    fun stop() {
        reading?.cancel()
        reading = null
        manager?.stop()
    }
}
