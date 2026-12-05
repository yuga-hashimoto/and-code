package com.yugahashimoto.andcode.runtime.local

import okhttp3.tls.HeldCertificate
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate

/** Keeps the trust anchor separate from the runtime rootfs and workspace/export paths. */
internal class PlayLoopbackIdentityStore(
    private val noBackupDirectory: File,
) {
    data class Identity(
        val certificateFile: File,
        val privateKeyFile: File,
        val certificate: X509Certificate,
    )

    private val identityDirectory = File(noBackupDirectory, IDENTITY_DIRECTORY_NAME)

    /** Returns null only when there is no identity yet. A broken pair must not be replaced implicitly. */
    fun load(): Identity? = synchronized(lock) { loadExisting() }

    fun getOrCreate(): Identity =
        synchronized(lock) {
            loadExisting() ?: createIdentity()
        }

    private fun loadExisting(): Identity? = identityDirectory.takeIf(File::exists)?.let(::readIdentity)

    private fun createIdentity(): Identity {
        val privateDirectory =
            Files.createTempDirectory(
                noBackupDirectory.toPath(),
                ".open-code-identity-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            ).toFile()
        try {
            val pair = PlayLoopbackTls.createCertificate()
            File(privateDirectory, CERTIFICATE_FILE_NAME).writeText(pair.certificatePem())
            Files.createFile(
                File(privateDirectory, PRIVATE_KEY_FILE_NAME).toPath(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).toFile().writeText(pair.privateKeyPkcs8Pem())
            readIdentity(privateDirectory)
            Files.move(privateDirectory.toPath(), identityDirectory.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return readIdentity(identityDirectory)
        } finally {
            privateDirectory.deleteRecursively()
        }
    }

    private fun readIdentity(directory: File): Identity {
        val certFile = File(directory, CERTIFICATE_FILE_NAME)
        val keyFile = File(directory, PRIVATE_KEY_FILE_NAME)
        if (!certFile.isFile || !keyFile.isFile) throw IOException("Incomplete OpenCode TLS identity")
        val pair = HeldCertificate.decode(certFile.readText() + "\n" + keyFile.readText())
        verifyPair(pair)
        return Identity(certFile, keyFile, pair.certificate)
    }

    private fun verifyPair(pair: HeldCertificate) {
        pair.certificate.checkValidity()
        val verifier = Signature.getInstance("SHA256withECDSA")
        val challenge = ByteArray(CHALLENGE_BYTES).also(SecureRandom()::nextBytes)
        verifier.initSign(pair.keyPair.private)
        verifier.update(challenge)
        val proof = verifier.sign()
        verifier.initVerify(pair.certificate.publicKey)
        verifier.update(challenge)
        check(verifier.verify(proof)) { "OpenCode TLS identity key does not match certificate" }
    }

    companion object {
        private const val IDENTITY_DIRECTORY_NAME = "opencode-loopback-identity"
        private const val CERTIFICATE_FILE_NAME = "certificate.pem"
        private const val PRIVATE_KEY_FILE_NAME = "private-key.pem"
        private const val CHALLENGE_BYTES = 32
        private val lock = Any()
    }
}
