package com.yugahashimoto.andcode.feature.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val mutableSpeaking = MutableStateFlow(false)

    /** True while something is being read, so the message menu can offer to stop it. */
    val speaking: StateFlow<Boolean> = mutableSpeaking.asStateFlow()

    /** Reads a finished answer, if the speaker switch is on. */
    fun read(answer: String) {
        if (enabled()) readNow(answer)
    }

    /** Reads [text] whatever the switch says: the user asked for this message from its menu. */
    @Synchronized
    fun readNow(text: String) {
        val spoken = text.trim()
        if (spoken.isEmpty()) return
        val configuration = TtsConfiguration.from(ttsSettings())
        val tts = manager?.also { it.configure(configuration) } ?: TTSManager(appContext, configuration).also { manager = it }
        reading?.cancel()
        mutableSpeaking.value = true
        // Started only once it is recorded, so a read that ends at once still clears its own flag.
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    tts.speak(spoken)
                } finally {
                    finished(job)
                }
            }
        reading = job
        job.start()
    }

    @Synchronized
    fun stop() {
        reading?.cancel()
        reading = null
        mutableSpeaking.value = false
        manager?.stop()
    }

    @Synchronized
    private fun finished(job: Job) {
        if (reading !== job) return
        reading = null
        mutableSpeaking.value = false
    }
}
