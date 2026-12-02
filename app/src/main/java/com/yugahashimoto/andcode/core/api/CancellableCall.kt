package com.yugahashimoto.andcode.core.api

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Runs the call and suspends until its response arrives, cancelling the call if the caller is
 * cancelled first.
 *
 * A blocking `execute()` ignores coroutine cancellation: a `withTimeout` around it gives up waiting,
 * but the read itself carries on until the client's own read timeout ends it, so a caller with a
 * short limit (the inbox reading a chat before it replies) could wait far past it. Here a
 * cancellation or timeout cancels the HTTP call, so the wait ends when the caller's limit does.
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
                    // Nobody will read a response that arrives after the caller gave up.
                    if (continuation.isActive) continuation.resume(response) else response.close()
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
