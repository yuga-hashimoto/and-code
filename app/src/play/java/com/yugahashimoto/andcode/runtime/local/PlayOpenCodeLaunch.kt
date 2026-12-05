package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Prepares the identity only for the executable pinned by this Play app.
 * The expected digest must come from the packaged manifest, not install metadata or the workspace.
 *
 * This protects the connection from other Android UIDs; it is not an isolation boundary between
 * guest processes running under the app's own UID.
 */
internal class PlayOpenCodeLaunch(
    private val identityStore: PlayLoopbackIdentityStore,
    private val expectedExecutableSha256: String,
) {
    data class Configuration(
        val prootArguments: List<String>,
        val environment: Map<String, String>,
        val transport: PlayLoopbackTls,
    )

    init {
        require(SHA256.matches(expectedExecutableSha256)) { "Missing pinned Play OpenCode executable digest" }
    }

    fun prepare(
        rootfs: File,
        port: Int,
    ): Configuration {
        require(port in 1..MAX_PORT) { "Invalid OpenCode loopback port" }
        val executable = File(rootfs.canonicalFile, "usr/local/bin/opencode")
        val path = executable.toPath()
        require(
            executable.canonicalFile == executable &&
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.isExecutable(path),
        ) { "Play OpenCode is not a regular executable in the runtime filesystem" }
        require(fileDigest(executable) == expectedExecutableSha256) { "Installed OpenCode does not match the bundled Play build" }

        val identity = identityStore.getOrCreate()
        return Configuration(
            prootArguments =
                listOf(
                    "-b",
                    "${identity.certificateFile.absolutePath}:$GUEST_CERTIFICATE",
                    "-b",
                    "${identity.privateKeyFile.absolutePath}:$GUEST_PRIVATE_KEY",
                ),
            environment =
                mapOf(
                    "ANDCODE_OPENCODE_TLS_CERT_FILE" to GUEST_CERTIFICATE,
                    "ANDCODE_OPENCODE_TLS_KEY_FILE" to GUEST_PRIVATE_KEY,
                ),
            transport = PlayLoopbackTls(identity.certificate, port),
        )
    }

    private fun fileDigest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_PORT = 65535
        private val SHA256 = Regex("[a-f0-9]{64}")
        private const val GUEST_CERTIFICATE = "/etc/andcode-opencode-cert.pem"
        private const val GUEST_PRIVATE_KEY = "/etc/andcode-opencode-key.pem"
    }
}
