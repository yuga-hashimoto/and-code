package com.yugahashimoto.andcode.runtime.local

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** A connection to an adb server. A seam, because unit tests have no Unix sockets. */
internal interface AdbServerConnection : Closeable {
    val input: InputStream
    val output: OutputStream

    /** Makes every later read throw an [IOException] when nothing arrives for this long. Android limits writes by it too. */
    fun limitReads(millis: Int)
}

/**
 * Reaches the device through an adb server that is already up, as the `adb` program does, but without starting that
 * program, and a guest shell around it, every time.
 *
 * This is adb's own protocol. A request is its length in four hex digits and then its text, and the server answers
 * `OKAY` or `FAIL`. After the request for a device comes the one for a service on it.
 */
internal class AdbServerClient(
    private val connect: () -> AdbServerConnection,
    private val timedOutMessage: () -> String,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    /**
     * Runs [command] in the device's shell. Null means that it did not run and the caller can run it in another way: there
     * is no server, or it does not reach [device]. From the moment the command is sent every failure is a result, because
     * the command may have run. That includes a `FAIL`, which the server also sends when it loses the device.
     */
    fun shell(
        device: String,
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult? {
        val service = "shell,v2,raw:$command"
        if (service.toByteArray().size > MAX_REQUEST_BYTES) return null
        val deadline = clock() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        var sent = false
        return try {
            connect().use { server ->
                server.request("host:transport:$device", clock() + ANSWER_MILLIS)
                sent = true
                server.request(service, deadline)
                readResult(server.answersUntil(deadline))
            }
        } catch (_: IOException) {
            when {
                !sent -> null
                clock() >= deadline -> LocalRuntimeCommandResult(TIMED_OUT, timedOutMessage())
                else -> LocalRuntimeCommandResult(CONNECTION_LOST, "The connection to ADB was lost. The command may have run.")
            }
        }
    }

    /**
     * Sends [line] to the abstract socket [socketName] on [device] and returns the short line it answers, null without one.
     * Any app can take a name that is free, so whoever answers gets neither more time nor more memory than a real answer needs.
     */
    fun ask(
        device: String,
        socketName: String,
        line: String,
        timeoutSeconds: Long,
    ): String? {
        val deadline = clock() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        return try {
            connect().use { server ->
                server.request("host:transport:$device", clock() + ANSWER_MILLIS)
                server.request("localabstract:$socketName", deadline)
                server.output.write("$line\n".toByteArray())
                readLine(server.answersUntil(deadline))
            }
        } catch (_: IOException) {
            null
        }
    }

    /** Sends [request], and throws unless the server accepts it before [deadline]. */
    private fun AdbServerConnection.request(
        request: String,
        deadline: Long,
    ) {
        val text = request.toByteArray()
        limitReads(millisUntil(deadline))
        output.write(text.size.toString(HEX).padStart(PREFIX_BYTES, '0').toByteArray() + text)
        val answer = ByteArray(PREFIX_BYTES)
        answersUntil(deadline).readFully(answer)
        if (String(answer) != "OKAY") throw IOException("refused")
    }

    /** What the server sends. No read waits past [deadline], however many pieces an answer arrives in. */
    private fun AdbServerConnection.answersUntil(deadline: Long) =
        DataInputStream(
            object : InputStream() {
                override fun read(): Int {
                    limitReads(millisUntil(deadline))
                    return input.read()
                }

                override fun read(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    limitReads(millisUntil(deadline))
                    return input.read(bytes, offset, length)
                }
            },
        )

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (line.size() < MAX_LINE_BYTES) {
            when (val next = input.read()) {
                '\n'.code -> return line.toString("UTF-8")
                -1 -> throw IOException("no whole line")
                else -> line.write(next)
            }
        }
        throw IOException("line too long")
    }

    private fun millisUntil(deadline: Long): Int {
        val left = deadline - clock()
        if (left <= 0) throw IOException("out of time")
        return left.toInt()
    }

    /** The output comes in packets: a stream number, the length and the bytes. */
    private fun readResult(input: DataInputStream): LocalRuntimeCommandResult {
        val output = ByteArrayOutputStream()
        while (true) {
            val stream = input.readUnsignedByte()
            val size = Integer.reverseBytes(input.readInt())
            if (size !in 0..MAX_PACKET_BYTES) throw IOException("unexpected packet of $size bytes")
            val bytes = ByteArray(size).also(input::readFully)
            when (stream) {
                STDOUT, STDERR -> output.write(bytes)
                EXIT -> {
                    val code = bytes.firstOrNull()?.toUByte()?.toInt() ?: CONNECTION_LOST
                    return LocalRuntimeCommandResult(code, output.toString("UTF-8").takeLast(MAX_OUTPUT))
                }
            }
        }
    }

    companion object {
        /** The exit code of a command that was sent and whose result never came. */
        const val CONNECTION_LOST = -1

        private const val HEX = 16
        private const val PREFIX_BYTES = 4
        private const val MAX_REQUEST_BYTES = 0xffff
        private const val MAX_PACKET_BYTES = 1 shl 20
        private const val MAX_LINE_BYTES = 64
        private const val MAX_OUTPUT = 4_000
        private const val STDOUT = 1
        private const val STDERR = 2
        private const val EXIT = 3

        /** The server knows without asking the device whether it is connected. */
        private const val ANSWER_MILLIS = 2_000

        /** As [LocalRuntimeCommandRunner] reports it. */
        private const val TIMED_OUT = 124
    }
}

/** Connects to the adb server whose Unix socket is at host path [socket]. */
@Throws(IOException::class)
internal fun connectToAdbServer(socket: File): AdbServerConnection {
    val connection = LocalSocket()
    try {
        connection.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
    } catch (e: IOException) {
        connection.close()
        throw e
    }
    return object : AdbServerConnection {
        override val input = connection.inputStream
        override val output = connection.outputStream

        override fun limitReads(millis: Int) {
            connection.soTimeout = millis
        }

        override fun close() = connection.close()
    }
}
