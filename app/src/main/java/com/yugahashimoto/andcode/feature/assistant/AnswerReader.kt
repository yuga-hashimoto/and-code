package com.yugahashimoto.andcode.feature.assistant

import android.content.Context
import android.widget.Toast
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.chat.withoutLeakedToolCalls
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
 * Reads chat answers aloud while the speaker switch by the message box is on (#873).
 *
 * One reader serves the whole app, so an answer keeps playing while the user is in another app.
 * Normally a new answer cuts the one before short. With [live] on, what the agent writes between
 * its steps is read as it is finished too, and those pieces and the final answer queue up behind
 * each other so none is cut off. The voice settings are read again for each piece, so a change
 * there applies to the next one.
 */
internal class AnswerReader(
    context: Context,
    private val enabled: () -> Boolean,
    private val ttsSettings: () -> TtsSettings,
    private val live: () -> Boolean = { false },
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var manager: TTSManager? = null
    private var managerSettings: TtsSettings? = null
    private var reading: Job? = null
    private val pending = ArrayDeque<String>()
    private var lastQueued: String? = null
    private val mutableSpeaking = MutableStateFlow(false)

    /** True while something is being read, so the message menu can offer to stop it. */
    val speaking: StateFlow<Boolean> = mutableSpeaking.asStateFlow()

    /** Reads a finished answer, if the speaker switch is on. */
    @Synchronized
    fun read(answer: String) {
        if (!enabled()) return
        if (!live()) {
            readNow(answer)
            return
        }
        // The answer's last stretch may already have been read as progress when a step followed it.
        if (speakableText(answer.withoutLeakedToolCalls()) != lastQueued) enqueue(answer)
        lastQueued = null
    }

    /** True while what the agent writes between its steps would be read. */
    fun wantsProgress(): Boolean = enabled() && live()

    /** Reads what the agent wrote before its next step, if the switch is on and progress is read too. */
    @Synchronized
    fun readProgress(text: String) {
        if (enabled() && live()) enqueue(text)
    }

    /** Reads [text] whatever the switch says: the user asked for this message from its menu. */
    @Synchronized
    fun readNow(text: String) {
        stop()
        enqueue(text)
    }

    @Synchronized
    fun stop() {
        pending.clear()
        lastQueued = null
        reading?.cancel()
        reading = null
        mutableSpeaking.value = false
        manager?.stop()
    }

    private fun enqueue(text: String) {
        // As it reads on screen, so no Markdown markers, code or leaked call markup are read out (#1027, #1028).
        val spoken = speakableText(text.withoutLeakedToolCalls())
        if (spoken.isEmpty()) return
        // In pieces, so a long answer is read to the end instead of being cut by one utterance's limit (#1008).
        speechPieces(spoken).forEach(pending::addLast)
        lastQueued = spoken
        if (reading?.isActive != true) startReading()
    }

    private fun startReading() {
        mutableSpeaking.value = true
        // Started only once it is recorded, so a read that ends at once still clears its own flag.
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    var reported = false
                    while (true) {
                        val next = nextFor(job) ?: break
                        // A piece the engine could not speak is said once, and the rest is still read.
                        // A piece cut short by Stop is no failure: stopping cancels this job first.
                        if (!tts().speak(next) && job.isActive && !reported) {
                            reported = true
                            Toast.makeText(appContext, R.string.read_aloud_piece_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                } finally {
                    finished(job)
                }
            }
        reading = job
        job.start()
    }

    /** The next piece for [job], or null once it has run out; running out ends it under the same lock. */
    @Synchronized
    private fun nextFor(job: Job): String? {
        if (reading !== job) return null
        val next = pending.removeFirstOrNull()
        if (next == null) finished(job)
        return next
    }

    /** The speech engine, rebuilt only when the voice settings changed: building one is slow. */
    @Synchronized
    private fun tts(): TTSManager {
        val settings = ttsSettings()
        val current = manager
        if (current != null && settings == managerSettings) return current
        val configuration = TtsConfiguration.from(settings)
        managerSettings = settings
        return current?.also { it.configure(configuration) } ?: TTSManager(appContext, configuration).also { manager = it }
    }

    @Synchronized
    private fun finished(job: Job) {
        if (reading !== job) return
        reading = null
        mutableSpeaking.value = false
    }
}
