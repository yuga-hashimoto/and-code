package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Tracks the single latest maintenance operation for [LocalRuntimeService] and reports when it
 * completes so the caller can stop the foreground service once nothing remains active.
 */
internal class LatestOperationTracker(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onIdle: () -> Unit,
) {
    // Written on the caller's thread, read by the completion handler on whichever thread ends the job.
    @Volatile
    private var operation: Job? = null

    val isActive: Boolean get() = operation?.isActive == true

    fun launch(block: suspend () -> Unit): Job {
        val job = scope.launch(Dispatchers.IO) { block() }
        val previous = operation
        operation = job
        // Replace the tracked job before cancelling the old one so its completion handler can
        // tell that a newer launch superseded it and skip the idle callback.
        previous?.cancel()
        // Observe completion instead of posting from a `finally` inside the job: the job is still
        // active while its own finally block runs, so that post could see work left and never retry.
        job.invokeOnCompletion {
            if (operation === job) {
                scope.launch(mainDispatcher) { onIdle() }
            }
        }
        return job
    }

    fun cancel() {
        operation?.cancel()
    }
}
