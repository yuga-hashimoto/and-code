package com.yugahashimoto.andcode.feature.chat

import android.app.ApplicationExitInfo
import com.yugahashimoto.andcode.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class InterruptedRunTest {
    private class FakeStore(initial: Set<String> = emptySet()) : RunningSessionStore {
        override var runningSessionIds: Set<String> = initial
    }

    private fun map(reason: Int) = ProcessExitReasons.fromApplicationExitReason(reason)

    @Test
    fun `no notice when nothing was running`() {
        var reasonRead = false
        val notice =
            InterruptedRunDetector.detect(emptySet()) {
                reasonRead = true
                ProcessExitReason.LOW_MEMORY
            }
        assertNull(notice)
        // The exit history is only consulted when a run was actually in flight.
        assertFalse(reasonRead)
    }

    @Test
    fun `notice names the chats and the reason`() {
        val notice = InterruptedRunDetector.detect(setOf("ses_1", " ")) { ProcessExitReason.LOW_MEMORY }
        assertEquals(InterruptedRunNotice(setOf("ses_1"), ProcessExitReason.LOW_MEMORY), notice)
    }

    @Test
    fun `notice without a reason before Android 11`() {
        val notice = InterruptedRunDetector.detect(setOf("ses_1")) { null }
        assertEquals(InterruptedRunNotice(setOf("ses_1"), null), notice)
        assertNull(interruptedRunReasonText(null))
    }

    @Test
    fun `no notice when the user stopped the app`() {
        assertNull(InterruptedRunDetector.detect(setOf("ses_1")) { ProcessExitReason.USER_STOPPED })
    }

    @Test
    fun `exit reasons map to what the dialog says`() {
        assertEquals(ProcessExitReason.LOW_MEMORY, map(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals(ProcessExitReason.KILLED_BY_SYSTEM, map(ApplicationExitInfo.REASON_SIGNALED))
        assertEquals(ProcessExitReason.CRASH, map(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals(ProcessExitReason.NOT_RESPONDING, map(ApplicationExitInfo.REASON_ANR))
        assertEquals(ProcessExitReason.USER_STOPPED, map(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals(ProcessExitReason.OTHER, map(ApplicationExitInfo.REASON_UNKNOWN))
        assertEquals(R.string.interrupted_run_reason_low_memory, interruptedRunReasonText(ProcessExitReason.LOW_MEMORY))
        assertNull(interruptedRunReasonText(ProcessExitReason.OTHER))
    }

    @Test
    fun `tracker shows the notice once and clears the record`() {
        val store = FakeStore(setOf("ses_1"))
        val tracker = InterruptedRunTracker(store) { ProcessExitReason.KILLED_BY_SYSTEM }
        assertEquals(InterruptedRunNotice(setOf("ses_1"), ProcessExitReason.KILLED_BY_SYSTEM), tracker.notice.value)
        assertEquals(emptySet<String>(), store.runningSessionIds)

        tracker.dismiss()
        assertNull(tracker.notice.value)

        // The next process starts with nothing recorded, so no second notice.
        assertNull(InterruptedRunTracker(store) { ProcessExitReason.KILLED_BY_SYSTEM }.notice.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `tracker records running chats as they change`() =
        runTest(UnconfinedTestDispatcher()) {
            val store = FakeStore()
            val tracker = InterruptedRunTracker(store) { null }
            val active = MutableStateFlow(emptySet<String>())
            val job = tracker.track(active, this)

            active.value = setOf("ses_1", "ses_2")
            assertEquals(setOf("ses_1", "ses_2"), store.runningSessionIds)
            active.value = emptySet()
            assertEquals(emptySet<String>(), store.runningSessionIds)
            job.cancel()
        }
}
