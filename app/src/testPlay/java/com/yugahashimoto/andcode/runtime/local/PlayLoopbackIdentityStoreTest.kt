package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class PlayLoopbackIdentityStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun identityIsPrivateStableAcrossStoreInstancesAndUniquePerInstall() {
        val firstDirectory = temp.newFolder()
        val store = PlayLoopbackIdentityStore(firstDirectory)
        assertNull(store.load())

        val identity = store.getOrCreate()
        val reopened = PlayLoopbackIdentityStore(firstDirectory).getOrCreate()
        val secondInstall = PlayLoopbackIdentityStore(temp.newFolder()).getOrCreate()
        assertEquals(identity.certificate, reopened.certificate)
        assertEquals(identity.privateKeyFile, reopened.privateKeyFile)
        assertNotEquals(identity.certificate, secondInstall.certificate)
        assertEquals(
            "rwx------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(identity.privateKeyFile.parentFile.toPath())),
        )
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(identity.privateKeyFile.toPath())),
        )
    }

    @Test
    fun missingKeyCannotChangeTheVerifiedCertificate() {
        val store = PlayLoopbackIdentityStore(temp.newFolder())
        val identity = store.getOrCreate()
        val before = identity.certificateFile.readText()

        Files.delete(identity.privateKeyFile.toPath())

        assertThrows(IOException::class.java) { store.getOrCreate() }
        assertFalse(identity.privateKeyFile.exists())
        assertEquals(before, identity.certificateFile.readText())
    }

    @Test
    fun keyFromDifferentIdentityIsRejected() {
        val store = PlayLoopbackIdentityStore(temp.newFolder())
        val identity = store.getOrCreate()
        val other = PlayLoopbackIdentityStore(temp.newFolder()).getOrCreate()
        identity.privateKeyFile.writeText(other.privateKeyFile.readText())

        assertThrows(IllegalStateException::class.java) { store.load() }
    }
}
