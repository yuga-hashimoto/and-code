package com.yugahashimoto.andcode.runtime.local

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Waits for an HTTP authentication challenge without sending a credential to the port owner. */
internal fun probeLocalRuntimeHealth(
    port: Int,
    timeoutMillis: Int = 2000,
): Boolean {
    if (port !in 1..65535 || timeoutMillis <= 0) return false
    return runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMillis)
            val request =
                "GET /global/health HTTP/1.0\r\n" +
                    "Host: 127.0.0.1\r\n" +
                    "Connection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
            val bytes = ByteArray(4096)
            var length = 0
            var complete = false
            var reading = true
            while (length < bytes.size && !complete && reading) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) {
                    reading = false
                } else {
                    socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                    val value = socket.getInputStream().read()
                    if (value < 0) {
                        reading = false
                    } else {
                        bytes[length++] = value.toByte()
                        complete =
                            length >= 4 && isCrlf(bytes, length - 4) && isCrlf(bytes, length - 2)
                    }
                }
            }
            val response = String(bytes, 0, length, StandardCharsets.US_ASCII)
            val status = response.substringBefore("\r\n")
            complete && Regex("HTTP/1\\.[01] 401(?: .*)?").matches(status)
        }
    }.getOrDefault(false)
}

private fun isCrlf(
    bytes: ByteArray,
    offset: Int,
): Boolean = bytes[offset] == '\r'.code.toByte() && bytes[offset + 1] == '\n'.code.toByte()
