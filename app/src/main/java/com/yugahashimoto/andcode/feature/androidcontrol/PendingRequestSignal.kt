package com.yugahashimoto.andcode.feature.androidcontrol

import android.os.FileObserver
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.File

/** Tells [AndroidControlBridge] that a request may have arrived, so it need not wait for its next poll. */
interface PendingRequestSignal {
    /** Receives after a request file appeared in the watched directory. Several can arrive as one. */
    val arrivals: ReceiveChannel<Unit>

    /** Makes sure [dir] is being watched. Called before every poll, so it must be cheap when it already is. */
    fun watch(dir: File)
}

/**
 * [PendingRequestSignal] over inotify. It only shortens the wait: the bridge still polls, so a
 * directory that cannot be watched, or an event that never comes, costs one poll interval and no more.
 *
 * The guest writes a request under another name and renames it into place, so a rename into the
 * directory is the one event that means a complete request.
 */
class FileObserverRequestSignal : PendingRequestSignal {
    override val arrivals = Channel<Unit>(Channel.CONFLATED)

    /** Android stops an observer that is garbage collected, so this reference also keeps it running. */
    private var observer: DirectoryObserver? = null

    @Synchronized
    override fun watch(dir: File) {
        if (observer?.active == true) return
        observer?.stopWatching()
        observer = if (dir.isDirectory) DirectoryObserver(dir).apply { startWatching() } else null
    }

    // The File constructor needs Android 10.
    @Suppress("DEPRECATION")
    private inner class DirectoryObserver(dir: File) : FileObserver(dir.path, MOVED_TO or DELETE_SELF or MOVE_SELF) {
        /** False once the directory itself is gone, as after the workspace was cleared. */
        @Volatile
        var active = true
            private set

        override fun onEvent(
            event: Int,
            path: String?,
        ) {
            if (event and MOVED_TO != 0) arrivals.trySend(Unit) else active = false
        }
    }
}
