package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LatestOperationTrackerTest {
    @Test
    fun `the idle callback runs once after the operation completed and is no longer active`() =
        runBlocking {
            val idleCalls = AtomicInteger()
            val activeAtIdle = AtomicReference<Boolean>()
            val trackerRef = AtomicReference<LatestOperationTracker>()
            val tracker =
                LatestOperationTracker(
                    scope = this,
                    mainDispatcher = Dispatchers.Unconfined,
                    onIdle = {
                        idleCalls.incrementAndGet()
                        activeAtIdle.set(trackerRef.get().isActive)
                    },
                )
            trackerRef.set(tracker)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val job =
                tracker.launch {
                    started.complete(Unit)
                    release.await()
                }
            withTimeout(TIMEOUT_MILLIS) { started.await() }
            assertEquals(0, idleCalls.get())

            release.complete(Unit)
            job.join()
            awaitIdle(idleCalls)

            assertEquals(1, idleCalls.get())
            assertFalse("the idle callback must observe the operation as finished", activeAtIdle.get())
            delay(SETTLE_MILLIS)
            assertEquals("the idle callback must not run twice", 1, idleCalls.get())
        }

    @Test
    fun `a superseding launch skips the idle callback for the cancelled operation`() =
        runBlocking {
            val idleCalls = AtomicInteger()
            val tracker =
                LatestOperationTracker(
                    scope = this,
                    mainDispatcher = Dispatchers.Unconfined,
                    onIdle = { idleCalls.incrementAndGet() },
                )
            val firstStarted = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val first =
                tracker.launch {
                    firstStarted.complete(Unit)
                    firstRelease.await()
                }
            withTimeout(TIMEOUT_MILLIS) { firstStarted.await() }

            val secondRelease = CompletableDeferred<Unit>()
            val second = tracker.launch { secondRelease.await() }
            first.join()
            delay(SETTLE_MILLIS)
            assertEquals("the superseded operation must not report idle", 0, idleCalls.get())
            assertTrue(tracker.isActive)

            secondRelease.complete(Unit)
            second.join()
            awaitIdle(idleCalls)
            assertEquals(1, idleCalls.get())
            assertFalse(tracker.isActive)
        }

    @Test
    fun `the idle callback is not invoked while the operation is still running`() =
        runBlocking {
            val idleCalls = AtomicInteger()
            val tracker =
                LatestOperationTracker(
                    scope = this,
                    mainDispatcher = Dispatchers.Unconfined,
                    onIdle = { idleCalls.incrementAndGet() },
                )
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val job =
                tracker.launch {
                    started.complete(Unit)
                    release.await()
                }
            withTimeout(TIMEOUT_MILLIS) { started.await() }
            delay(SETTLE_MILLIS)

            assertEquals(0, idleCalls.get())
            assertTrue(tracker.isActive)

            release.complete(Unit)
            job.join()
            awaitIdle(idleCalls)
            assertEquals(1, idleCalls.get())
        }

    private suspend fun awaitIdle(idleCalls: AtomicInteger) {
        withTimeout(TIMEOUT_MILLIS) {
            while (idleCalls.get() == 0) delay(POLL_INTERVAL_MILLIS)
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
        const val SETTLE_MILLIS = 100L
        const val POLL_INTERVAL_MILLIS = 5L
    }
}
