package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.security.SecureRandom

/**
 * The HTTP basic-auth secret shared between AndCode and its own on-device OpenCode server.
 *
 * `opencode serve` leaves its API unauthenticated unless `OPENCODE_SERVER_PASSWORD` is set, and it
 * listens on loopback - reachable by any other installed app that holds the INTERNET permission.
 * That would let another app drive sessions, run shell commands inside the sandbox, and read the
 * credentials exported into the runtime's environment.
 *
 * The secret is persisted in the app-private runtime directory, so a server that outlives our process
 * and this client keep agreeing on it. App-private storage is unreadable by other apps.
 *
 * The client sends the secret to whatever listens on the loopback port, and while our server is down
 * another app can bind that port and receive it. So the launcher rotates it every time it spawns a
 * server ([beginRotation], [commitRotation]), and publishes the new value only once that server is
 * listening: a value captured while the port was free never works against the server that follows.
 */
object LocalServerAuth {
    /** Matches OpenCode's default basic-auth username. */
    const val USERNAME: String = "opencode"

    const val PASSWORD_ENV: String = "OPENCODE_SERVER_PASSWORD"

    private const val FILE_NAME = "server-password"
    private const val PENDING_FILE_NAME = "server-password.pending"
    private const val SECRET_BYTES = 32

    /** The secret this process has staged for a server that is still starting, if any. */
    @Volatile
    private var pendingInThisProcess: String? = null

    /**
     * Returns the runtime's auth secret, generating and persisting one on first use.
     *
     * Called both when launching the server and when building the local client profile, so the same
     * value reaches both sides even across app restarts.
     */
    fun password(runtimeDirectory: File): String {
        val file = File(runtimeDirectory, FILE_NAME)
        if (pendingInThisProcess != null || !File(runtimeDirectory, PENDING_FILE_NAME).exists()) {
            read(file)?.let { return it }
        }
        return synchronized(this) {
            adoptAbandonedRotation(runtimeDirectory)
                ?: read(file)
                ?: generate().also { secret -> writeAtomically(runtimeDirectory, FILE_NAME, secret) }
        }
    }

    /**
     * Starts a rotation: generates the secret the next server process will use and returns it.
     *
     * The new value is kept out of [password] until [commitRotation]. Clients send whatever
     * [password] returns to the loopback port, and until our new server owns that port another app
     * could be listening there; handing it the new value would defeat the rotation. It is staged in
     * a separate file so a later app process can recover it if this one dies before committing.
     */
    fun beginRotation(runtimeDirectory: File): String =
        synchronized(this) {
            val secret = generate()
            writeAtomically(runtimeDirectory, PENDING_FILE_NAME, secret)
            pendingInThisProcess = secret
            secret
        }

    /** Publishes [secret] once the server started with it is listening. */
    fun commitRotation(
        runtimeDirectory: File,
        secret: String,
    ) {
        synchronized(this) {
            writeAtomically(runtimeDirectory, FILE_NAME, secret)
            File(runtimeDirectory, PENDING_FILE_NAME).delete()
            pendingInThisProcess = null
        }
    }

    /** Drops a staged secret whose server never came up; the published one stays in use. */
    fun abortRotation(runtimeDirectory: File) {
        synchronized(this) {
            File(runtimeDirectory, PENDING_FILE_NAME).delete()
            pendingInThisProcess = null
        }
    }

    /**
     * A staged secret left by an app process that died between [beginRotation] and
     * [commitRotation]. The launcher stops the previous server before staging, so any server of
     * ours that is still alive was started with the staged value, never the published one.
     */
    private fun adoptAbandonedRotation(runtimeDirectory: File): String? {
        if (pendingInThisProcess != null) return null
        val staged = read(File(runtimeDirectory, PENDING_FILE_NAME)) ?: return null
        writeAtomically(runtimeDirectory, FILE_NAME, staged)
        File(runtimeDirectory, PENDING_FILE_NAME).delete()
        return staged
    }

    private fun writeAtomically(
        runtimeDirectory: File,
        name: String,
        value: String,
    ) {
        runtimeDirectory.mkdirs()
        val target = File(runtimeDirectory, name)
        val staging = File(runtimeDirectory, "$name.tmp")
        staging.writeText(value)
        if (!staging.renameTo(target)) {
            staging.delete()
            target.writeText(value)
        }
    }

    private fun read(file: File): String? =
        runCatching { file.takeIf(File::isFile)?.readText()?.trim() }
            .getOrNull()
            ?.takeIf(String::isNotEmpty)

    private fun generate(): String =
        ByteArray(SECRET_BYTES)
            .also(SecureRandom()::nextBytes)
            .joinToString("") { byte -> "%02x".format(byte) }
}
