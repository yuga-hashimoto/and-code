package com.yugahashimoto.andcode.runtime.local

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Told about runtime writes, so a long-lived guest process can get out of the way (see [GuestAdbServer]). */
interface RuntimeWriteListener {
    /**
     * Called with the write lock held, just before the write, so commands that were running under
     * the read side have finished. Must not wait for
     * anything that takes the coordinator's lock.
     */
    fun beforeWrite()

    /** Called once no writer is pending any more. Must not block. */
    fun afterWrite()
}

class LocalRuntimeAccessCoordinator {
    private val lock = ReentrantReadWriteLock(true)
    private val listeners = CopyOnWriteArrayList<RuntimeWriteListener>()
    private val pendingWrites = AtomicInteger()

    /** True from just before a notifying [write] starts waiting until it has finished. */
    val writePending: Boolean get() = pendingWrites.get() > 0

    /** True on the thread that is inside [write]. */
    val isWriting: Boolean get() = lock.isWriteLockedByCurrentThread

    fun addWriteListener(listener: RuntimeWriteListener) {
        listeners.add(listener)
    }

    fun <T> read(block: () -> T): T = lock.read(block)

    /**
     * Runs [block] with exclusive access. Unless [notifyListeners] is false, the listeners are told
     * once the running readers are done and before [block] runs, so a background process that a reader
     * may be using is stopped only after that reader. Pass false for a write that changes nothing the guest can see.
     */
    fun <T> write(
        notifyListeners: Boolean = true,
        block: () -> T,
    ): T {
        if (!notifyListeners) return lock.write(block)
        pendingWrites.incrementAndGet()
        try {
            return lock.write {
                listeners.forEach { it.beforeWrite() }
                block()
            }
        } finally {
            if (pendingWrites.decrementAndGet() == 0) listeners.forEach { it.afterWrite() }
        }
    }
}
