package com.yugahashimoto.andcode.runtime.local

/**
 * Remembers the wireless-debugging port the user last connected to, so the ADB link can be
 * restored automatically after the app or the Linux runtime restarts. The pairing keys already
 * survive restarts inside the rootfs (`/root/.android` is carried over on reinstall), so only the
 * port has to be persisted — a saved port can be re-connected without pairing again.
 */
interface AdbConnectionStore {
    fun saveConnectedPort(port: Int)

    fun loadConnectedPort(): Int?

    /** A retry hint only. Suppresses automatic adoption until an explicit connect succeeds. */
    fun manuallyDisconnectedPort(): Int?

    fun markDisconnected(port: Int)

    fun resumeObservation()
}

/** Volatile in-memory store used as a safe default and by unit tests. */
class InMemoryAdbConnectionStore : AdbConnectionStore {
    @Volatile
    private var port: Int? = null

    @Volatile
    private var retryPort: Int? = null

    override fun saveConnectedPort(port: Int) {
        retryPort = null
        this.port = port
    }

    override fun loadConnectedPort(): Int? = port

    override fun manuallyDisconnectedPort(): Int? = retryPort

    override fun resumeObservation() {
        retryPort = null
    }

    override fun markDisconnected(port: Int) {
        this.port = null
        retryPort = port
    }
}
