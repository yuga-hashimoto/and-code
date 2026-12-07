package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val PASSWORD_FILE = "server-password"
private const val PENDING_FILE = "server-password.pending"
private const val STAGED_SECRET = "staged-by-dead-process"

class LocalServerAuthTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `generates and persists a secret reused across calls`() {
        val runtime = temporaryFolder.newFolder("runtime")

        val first = LocalServerAuth.password(runtime)
        val second = LocalServerAuth.password(runtime)

        assertEquals(first, second)
        assertTrue(first.isNotBlank())
        assertEquals(first, File(runtime, PASSWORD_FILE).readText().trim())
    }

    @Test
    fun `distinct runtimes get distinct secrets`() {
        val a = LocalServerAuth.password(temporaryFolder.newFolder("a"))
        val b = LocalServerAuth.password(temporaryFolder.newFolder("b"))

        assertNotEquals(a, b)
    }

    @Test
    fun `a staged secret stays hidden until the rotation is committed`() {
        val runtime = temporaryFolder.newFolder("runtime")
        val original = LocalServerAuth.password(runtime)

        val staged = LocalServerAuth.beginRotation(runtime)

        assertNotEquals(original, staged)
        assertEquals(original, LocalServerAuth.password(runtime))

        LocalServerAuth.commitRotation(runtime, staged)

        assertEquals(staged, LocalServerAuth.password(runtime))
        assertEquals(staged, File(runtime, PASSWORD_FILE).readText().trim())
        assertFalse(File(runtime, PENDING_FILE).exists())
    }

    @Test
    fun `an aborted rotation keeps the published secret`() {
        val runtime = temporaryFolder.newFolder("runtime")
        val original = LocalServerAuth.password(runtime)

        LocalServerAuth.beginRotation(runtime)
        LocalServerAuth.abortRotation(runtime)

        assertEquals(original, LocalServerAuth.password(runtime))
        assertFalse(File(runtime, PENDING_FILE).exists())
    }

    @Test
    fun `a secret staged by a process that died is adopted`() {
        val runtime = temporaryFolder.newFolder("runtime")
        LocalServerAuth.password(runtime)
        // What an earlier app process leaves behind when it dies while its server is starting.
        File(runtime, PENDING_FILE).writeText(STAGED_SECRET)

        assertEquals(STAGED_SECRET, LocalServerAuth.password(runtime))
        assertEquals(STAGED_SECRET, File(runtime, PASSWORD_FILE).readText().trim())
        assertFalse(File(runtime, PENDING_FILE).exists())
    }
}
