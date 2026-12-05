package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class PlayOpenCodeLaunchTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun configuresPinnedArtifactWithIdentityOutsideGuestRootfs() {
        val (rootfs, executable) = installation()
        val privateFolder = temporary.newFolder()
        val store = PlayLoopbackIdentityStore(privateFolder)
        val configuration = PlayOpenCodeLaunch(store, digest(executable)).prepare(rootfs, 4096)
        val identity = requireNotNull(store.load())
        assertNotNull(configuration.transport)
        assertEquals("https://127.0.0.1:4096/", configuration.transport.baseUrl.toString())
        assertEquals(
            listOf(
                "-b",
                "${identity.certificateFile.absolutePath}:/etc/andcode-opencode-cert.pem",
                "-b",
                "${identity.privateKeyFile.absolutePath}:/etc/andcode-opencode-key.pem",
            ),
            configuration.prootArguments,
        )
        assertEquals("/etc/andcode-opencode-key.pem", configuration.environment["ANDCODE_OPENCODE_TLS_KEY_FILE"])
        assertEquals("/etc/andcode-opencode-cert.pem", configuration.environment["ANDCODE_OPENCODE_TLS_CERT_FILE"])
        assertFalse(identity.privateKeyFile.canonicalPath.startsWith(rootfs.canonicalPath + File.separator))
        assertEquals(privateFolder.canonicalFile, identity.privateKeyFile.parentFile.parentFile.canonicalFile)
    }

    @Test
    fun staleOrModifiedExecutableCannotCreateIdentity() {
        val (rootfs, executable) = installation()
        val store = PlayLoopbackIdentityStore(temporary.newFolder())
        val launch = PlayOpenCodeLaunch(store, digest(executable))
        executable.writeText("an older upstream build")
        assertThrows(IllegalArgumentException::class.java) { launch.prepare(rootfs, 4096) }
        assertNull(store.load())
    }

    @Test
    fun symlinkCannotSupplyEvenTheExpectedExecutable() {
        val (rootfs, executable) = installation()
        val store = PlayLoopbackIdentityStore(temporary.newFolder())
        val launch = PlayOpenCodeLaunch(store, digest(executable))
        val elsewhere = temporary.newFile()
        executable.copyTo(elsewhere, overwrite = true)
        assertTrue(elsewhere.setExecutable(true))
        assertTrue(executable.delete())
        Files.createSymbolicLink(executable.toPath(), elsewhere.toPath())
        assertThrows(IllegalArgumentException::class.java) { launch.prepare(rootfs, 4096) }
        assertNull(store.load())
    }

    private fun installation(): Pair<File, File> {
        val rootfs = temporary.newFolder()
        val executable =
            File(rootfs, "usr/local/bin/opencode").apply {
                require(parentFile?.mkdirs() == true)
                writeText("the pinned test executable")
                require(setExecutable(true))
            }
        return rootfs to executable
    }

    private fun digest(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
