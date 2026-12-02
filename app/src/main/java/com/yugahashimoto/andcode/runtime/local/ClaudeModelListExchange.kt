package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Drives the `initialize` + `list_models` exchange that discovers the signed-in Claude Code
 * account's models.
 *
 * `initialize` answers as soon as the CLI knows the built-in models, before the account fetch has
 * finished, so account-added models can be missing from it. `list_models` returns the same shape
 * and includes them once that fetch lands, but it does not wait for it; the only way to see them is
 * to ask again for a short while. [accept] is the pure state machine for those lines and [run] is
 * the driver that reads stdout, schedules the polls and settles on a list. An instance keeps the
 * `initialize` answer, so it serves one lookup: call [run] once.
 */
internal class ClaudeModelListExchange(
    private val json: Json,
    private val pollCount: Int = ClaudeModels.LIST_MODELS_POLL_COUNT,
    private val pollIntervalMillis: Long = ClaudeModels.LIST_MODELS_POLL_INTERVAL_MILLIS,
    private val graceMillis: Long = ClaudeModels.LIST_MODELS_GRACE_MILLIS,
) {
    /** What one stdout line means to the exchange. */
    sealed interface Step {
        /** Nothing settled yet; keep reading. */
        data object Waiting : Step

        /** The `initialize` answer arrived and the polls may start. */
        data class Answered(val models: List<ClaudeModelInfo>) : Step

        /** The exchange is settled on [models]; [note] is a fixed reason string when it is not clean. */
        data class Done(
            val models: List<ClaudeModelInfo>,
            val note: String? = null,
        ) : Step

        /** No model list can be produced (the `initialize` answer itself failed). */
        data class Failed(val reason: String) : Step
    }

    /** What the driver settled on once its read loop stopped. */
    sealed interface Outcome {
        /** A model list, plus a fixed reason string when it is only the `initialize` fallback. */
        data class Models(
            val models: List<ClaudeModelInfo>,
            val note: String?,
        ) : Outcome

        /** The `initialize` answer itself failed. */
        data class Failed(val reason: String) : Outcome

        /** Stdout ended before any model list could be produced. */
        data object Ended : Outcome
    }

    private var initialModels: List<ClaudeModelInfo>? = null
    private var listAnswers = 0

    /** The `initialize` answer, or null before it has arrived. */
    fun fallback(): List<ClaudeModelInfo>? = initialModels

    /** Feeds one stdout line to the exchange; see [Step]. */
    fun accept(line: String): Step {
        val initial = initialModels
        if (initial == null) {
            return when (val result = ClaudeModels.parseInitializeResponseLine(line, json = json)) {
                ClaudeModels.InitializeLineResult.Ignored -> Step.Waiting
                is ClaudeModels.InitializeLineResult.Models -> {
                    initialModels = result.models
                    Step.Answered(result.models)
                }
                is ClaudeModels.InitializeLineResult.Failed -> Step.Failed(result.reason)
            }
        }
        return when (val result = ClaudeModels.parseListModelsResponseLine(line, json = json)) {
            ClaudeModels.InitializeLineResult.Ignored -> Step.Waiting
            is ClaudeModels.InitializeLineResult.Models -> {
                listAnswers++
                when {
                    // The account fetch has landed: the CLI now knows models initialize did not.
                    result.models != initial -> Step.Done(result.models)
                    listAnswers >= pollCount -> Step.Done(initial)
                    else -> Step.Waiting
                }
            }
            is ClaudeModels.InitializeLineResult.Failed ->
                Step.Done(initial, note = "list_models: ${result.reason}")
        }
    }

    /**
     * Runs the exchange until stdout ends, [accept] settles it, or the polls go unanswered.
     *
     * [readLine] blocks and returns null at end of stream; [send] writes one request line without a
     * newline; [closeInput] closes the CLI's stdin so it exits once the polls are over.
     */
    fun run(
        scope: CoroutineScope,
        readLine: () -> String?,
        send: (String) -> Unit,
        closeInput: () -> Unit,
    ): Outcome {
        var poller: Job? = null
        try {
            while (true) {
                val line = readLine()
                if (line == null) {
                    return fallback()?.let { Outcome.Models(it, "ended before list_models settled") } ?: Outcome.Ended
                }
                when (val step = accept(line)) {
                    Step.Waiting -> Unit
                    is Step.Answered -> poller = scope.launch { poll(send, closeInput) }
                    is Step.Done -> return Outcome.Models(step.models, step.note)
                    is Step.Failed -> return Outcome.Failed(step.reason)
                }
            }
        } finally {
            poller?.cancel()
        }
    }

    private suspend fun poll(
        send: (String) -> Unit,
        closeInput: () -> Unit,
    ) {
        for (poll in 1..pollCount) {
            delay(pollIntervalMillis)
            try {
                send(ClaudeModels.listModelsRequestJson(poll))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // stdin is gone, so no further request can be delivered.
                break
            }
        }
        delay(graceMillis)
        try {
            closeInput()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The process may already have exited; the caller closes stdin in its own finally too.
        }
    }
}
