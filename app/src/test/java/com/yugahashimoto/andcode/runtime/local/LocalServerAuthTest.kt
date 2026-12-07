package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
        assertEquals(first, File(runtime, "server-password").readText().trim())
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
        assertEquals(staged, File(runtime, "server-password").readText().trim())
        assertFalse(File(runtime, "server-password.pending").exists())
    }

    @Test
    fun `an aborted rotation keeps the published secret`() {
        val runtime = temporaryFolder.newFolder("runtime")
        val original = LocalServerAuth.password(runtime)

        LocalServerAuth.beginRotation(runtime)
        LocalServerAuth.abortRotation(runtime)

        assertEquals(original, LocalServerAuth.password(runtime))
        assertFalse(File(runtime, "server-password.pending").exists())
    }

    @Test
    fun `a secret staged by a process that died is adopted`() {
        val runtime = temporaryFolder.newFolder("runtime")
        LocalServerAuth.password(runtime)
        // What an earlier app process leaves behind when it dies while its server is starting.
        File(runtime, "server-password.pending").writeText("staged-by-dead-process")

        assertEquals("staged-by-dead-process", LocalServerAuth.password(runtime))
        assertEquals("staged-by-dead-process", File(runtime, "server-password").readText().trim())
        assertFalse(File(runtime, "server-password.pending").exists())
    }
}
