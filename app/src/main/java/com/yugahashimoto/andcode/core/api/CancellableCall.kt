package com.yugahashimoto.andcode.core.api

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/**
 * Runs the call and suspends until its response arrives, cancelling the call if the caller is
 * cancelled first.
 *
 * A blocking `execute()` ignores coroutine cancellation: a `withTimeout` around it gives up waiting,
 * but the read itself carries on until the client's own read timeout ends it, so a caller with a
 * short limit (the inbox reading a chat before it replies) could wait far past it. Here a
 * cancellation or timeout while waiting for the response cancels the HTTP call, so that wait ends
 * when the caller's limit does. Reading the body of a response that has started is still a blocking
 * read; OpenCode sends its JSON in one go, so that part is short.
 *
 * A response that arrives as the caller is cancelled is closed rather than leaked: the value handed
 * to [kotlinx.coroutines.CancellableContinuation.resume] is closed if the caller never takes it.
 *
 * Meant for reads. A write cancelled half-way may or may not have reached the server, so the
 * clients keep sending those with `execute()`, where a cancelled caller still lets the request
 * finish.
 */
internal suspend fun Call.await(): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    // Closed if the caller is cancelled before it takes the response, including in the
                    // window after resuming and before it runs again.
                    continuation.resume(response) { _, value, _ -> value.close() }
                }

                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    // A call cancelled above fails with "Canceled"; the caller already has its
                    // cancellation, so there is nothing to report.
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            },
        )
    }
