package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class PrivilegedExecPrompt(
    val id: String = UUID.randomUUID().toString(),
    val source: PrivilegedExecSource,
    val command: String,
    val workingDirectory: String?,
    val timeoutSeconds: Int,
    val invokesRootInTermux: Boolean = false,
    val destructiveCategory: DestructiveRootCategory? = null,
    val grantsSessionOnApprove: Boolean = false,
)

/**
 * Host-side confirmation gate for privileged commands (`android_su_exec` and `android_termux_exec`).
 *
 * Implementations MUST require explicit per-call user approval and MUST NEVER respect
 * `autoAcceptPermissions`.
 */
fun interface PrivilegedExecConfirmer {
    fun confirm(prompt: PrivilegedExecPrompt): Boolean
}

/**
 * Application-scoped queue bridging the background MCP file bridge and Compose UI dialogs.
 *
 * Prompts are shown strictly one at a time in FIFO order; dismissing the dialog or letting the
 * prompt time out always resolves to `false` (denied).
 */
class PrivilegedExecConfirmationBus(
    private val responseTimeoutMs: Long = DEFAULT_CONFIRM_TIMEOUT_MS,
) : PrivilegedExecConfirmer {
    private class PendingRequest(
        val prompt: PrivilegedExecPrompt,
    ) {
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
    }

    private val lock = Any()
    private val queue = ArrayDeque<PendingRequest>()
    private val mutableCurrentPrompt = MutableStateFlow<PrivilegedExecPrompt?>(null)
    val currentPrompt: StateFlow<PrivilegedExecPrompt?> = mutableCurrentPrompt.asStateFlow()

    override fun confirm(prompt: PrivilegedExecPrompt): Boolean {
        val request = PendingRequest(prompt)
        synchronized(lock) {
            queue.addLast(request)
            publishHeadLocked()
        }
        val answered =
            try {
                request.latch.await(responseTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        if (!answered) {
            synchronized(lock) {
                queue.remove(request)
                publishHeadLocked()
            }
            return false
        }
        return request.approved.get()
    }

    fun respond(
        promptId: String,
        approved: Boolean,
    ) {
        val matched: PendingRequest? =
            synchronized(lock) {
                val found = queue.firstOrNull { it.prompt.id == promptId }
                if (found != null) {
                    queue.remove(found)
                    publishHeadLocked()
                }
                found
            }
        if (matched != null) {
            matched.approved.set(approved)
            matched.latch.countDown()
        }
    }

    private fun publishHeadLocked() {
        mutableCurrentPrompt.value = queue.firstOrNull()?.prompt
    }

    companion object {
        const val DEFAULT_CONFIRM_TIMEOUT_MS = 60_000L
    }
}
