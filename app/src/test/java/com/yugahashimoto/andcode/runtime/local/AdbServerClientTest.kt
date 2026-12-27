package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class AdbServerClientTest {
    private val device = "127.0.0.1:37123"
    private val requests = ByteArrayOutputStream()
    private val limits = mutableListOf<Int>()
    private var closed = false
    private var now = 1_000L
    private var answers: InputStream = ByteArrayInputStream(ByteArray(0))

    private val connection =
        object : AdbServerConnection {
            override val input get() = answers
            override val output = requests

            override fun limitReads(millis: Int) {
                assertTrue("no limit", millis > 0)
                limits += millis
            }

            override fun close() {
                closed = true
            }
        }

    private val client = AdbServerClient(connect = { connection }, timedOutMessage = { "timed out" }, clock = { now })

    @Test
    fun `a command runs on the device and its output and exit code come back`() {
        answer(OKAY, OKAY, packet(1, "Starting: Intent\n"), packet(2, "Warning\n"), packet(3, 0))

        assertEquals(LocalRuntimeCommandResult(0, "Starting: Intent\nWarning\n"), shell("am start -n 'a/b'"))
        assertEquals("001ehost:transport:${device}001eshell,v2,raw:am start -n 'a/b'", requests.toString("UTF-8"))
        // The server answers for itself at once. The device gets all the time there is.
        assertEquals(listOf(2_000, 20_000), limits.distinct())
        assertTrue(closed)
    }

    @Test
    fun `an exit code is read as an unsigned number`() {
        answer(OKAY, OKAY, packet(3, 255.toByte()))

        assertEquals(LocalRuntimeCommandResult(255, ""), shell("false"))
    }

    @Test
    fun `letters that arrive in two pieces stay whole, in requests too`() {
        val word = "Einstellungen \u00f6ffnen".toByteArray()
        answer(OKAY, OKAY, packet(1, *word.copyOf(15)), packet(1, *word.copyOfRange(15, word.size)), packet(3, 0))

        assertEquals("Einstellungen \u00f6ffnen", shell("echo \u00f6")?.output)
        assertTrue(requests.toString("UTF-8").endsWith("0014shell,v2,raw:echo \u00f6"))
    }

    @Test
    fun `a device that the server does not know leaves the command to the caller`() {
        answer("FAIL0010device not found".toByteArray())

        assertNull(shell("input keyevent 4"))
        assertFalse(requests.toString("UTF-8").contains("input"))
        assertTrue(closed)
    }

    @Test
    fun `without a server or an answer from it nothing ran`() {
        val noServer = AdbServerClient(connect = { throw IOException("refused") }, timedOutMessage = { "" }, clock = { now })

        assertNull(noServer.shell(device, "input keyevent 4", 20))
        assertNull(shell("input keyevent 4"))
        assertFalse(requests.toString("UTF-8").contains("input"))
    }

    @Test
    fun `a command too long for one request is left to the caller`() {
        assertNull(shell("x".repeat(70_000)))
        assertEquals(0, requests.size())
    }

    @Test
    fun `a connection that breaks after the command was sent is a failure, so nobody runs it twice`() {
        answer(OKAY)
        assertEquals(-1, shell("input keyevent 4")?.exitCode)

        // The server also says this when it loses the device before the command has answered.
        answer(OKAY, "FAIL0006closed".toByteArray())
        assertEquals(-1, shell("input keyevent 4")?.exitCode)

        answer(OKAY, OKAY, packet(1, "half"))
        assertEquals(-1, shell("input keyevent 4")?.exitCode)

        answer(OKAY, OKAY, byteArrayOf(1, -1, -1, -1, -1))
        assertEquals(-1, shell("input keyevent 4")?.exitCode)
    }

    @Test
    fun `a command that takes too long ends as it does in a guest shell`() {
        answers = SilentAfter(OKAY + OKAY)

        assertEquals(LocalRuntimeCommandResult(124, "timed out"), shell("input keyevent 4"))
        assertTrue(closed)
    }

    @Test
    fun `a command that never stops printing ends in time too`() {
        answers =
            object : InputStream() {
                private val start = ByteArrayInputStream(OKAY + OKAY)
                private var line = ByteArrayInputStream(ByteArray(0))

                override fun read(): Int {
                    val first = start.read()
                    if (first >= 0) return first
                    if (line.available() == 0) line = ByteArrayInputStream(packet(1, "y")).also { now += 1_000 }
                    return line.read()
                }
            }

        assertEquals(LocalRuntimeCommandResult(124, "timed out"), shell("yes"))
        assertEquals(1_000, limits.last())
    }

    @Test
    fun `the pieces of one packet share the time that is left`() {
        val packetOfHundred = byteArrayOf(1, 100, 0, 0, 0)
        answers = Endless(OKAY + OKAY + packetOfHundred, millisPerByte = 8_000)

        assertEquals(LocalRuntimeCommandResult(124, "timed out"), shell("yes"))
        assertEquals(listOf(20_000, 12_000, 4_000), limits.takeLast(3))
    }

    @Test
    fun `a socket on the device answers one line`() {
        answer(OKAY, OKAY, "ok\n".toByteArray())

        assertEquals("ok", client.ask(device, "helper", "ping", 5))
        assertEquals("001ehost:transport:${device}0014localabstract:helperping\n", requests.toString("UTF-8"))
        assertTrue(closed)
    }

    @Test
    fun `without a device, a socket or an answer there is no line`() {
        val answers =
            listOf(
                arrayOf("FAIL0010device not found".toByteArray()),
                arrayOf(OKAY, "FAIL0006closed".toByteArray()),
                arrayOf(OKAY, OKAY),
                arrayOf(),
            )
        for (parts in answers) {
            answer(*parts)

            assertNull(client.ask(device, "helper", "ping", 5))
        }
    }

    @Test
    fun `an answer that never ends or comes too slowly is no answer`() {
        // Another app may have taken the name of a helper that is gone.
        val endless = Endless(OKAY + OKAY)
        answers = endless
        assertNull(client.ask(device, "helper", "ping", 5))
        assertTrue("read ${endless.given} bytes", endless.given < 100)

        val slow = Endless(OKAY + OKAY, millisPerByte = 1_000)
        answers = slow
        assertNull(client.ask(device, "helper", "ping", 5))
        assertEquals(5, slow.given)
        assertEquals(1_000, limits.last())
    }

    private fun shell(command: String) = client.shell(device, command, 20)

    private fun answer(vararg parts: ByteArray) {
        answers = ByteArrayInputStream(parts.fold(ByteArray(0)) { all, part -> all + part })
    }

    private fun packet(
        stream: Int,
        text: String,
    ) = packet(stream, *text.toByteArray())

    private fun packet(
        stream: Int,
        vararg bytes: Byte,
    ) = byteArrayOf(stream.toByte(), bytes.size.toByte(), 0, 0, 0) + bytes

    /** Gives [bytes] and then nothing until the time is up, as a socket with a read limit does. */
    private inner class SilentAfter(bytes: ByteArray) : InputStream() {
        private val start = ByteArrayInputStream(bytes)

        override fun read(): Int {
            val next = start.read()
            if (next < 0) {
                now += 20_000
                throw IOException("Try again")
            }
            return next
        }
    }

    /** Gives [bytes] and then the letter x for ever. */
    private inner class Endless(
        bytes: ByteArray,
        private val millisPerByte: Int = 0,
    ) : InputStream() {
        private val start = ByteArrayInputStream(bytes)
        var given = 0

        override fun read(): Int {
            val next = start.read()
            if (next >= 0) return next
            given++
            now += millisPerByte
            return 'x'.code
        }

        /** Like a socket, it gives what is there already instead of waiting for more. */
        override fun read(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): Int = super.read(bytes, offset, minOf(length, 1))
    }

    private companion object {
        val OKAY = "OKAY".toByteArray()
    }
}
