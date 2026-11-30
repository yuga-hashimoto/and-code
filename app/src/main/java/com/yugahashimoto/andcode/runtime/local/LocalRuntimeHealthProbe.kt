package com.yugahashimoto.andcode.runtime.local

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Checks the authenticated HTTP endpoint without reusing the app's connection pool. */
internal fun probeLocalRuntimeHealth(
    port: Int,
    password: String,
    timeoutMillis: Int = 2000,
): Boolean {
    if (port !in 1..65535 || password.isEmpty() || timeoutMillis <= 0) return false
    return runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMillis)
            val token = Base64.getEncoder().encodeToString("${LocalServerAuth.USERNAME}:$password".toByteArray())
            val request =
                "GET /global/health HTTP/1.0\r\n" +
                    "Host: 127.0.0.1\r\n" +
                    "Authorization: Basic $token\r\n" +
                    "Connection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
            val bytes = ByteArray(128)
            var length = 0
            var complete = false
            var reading = true
            while (length < bytes.size && !complete && reading) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) {
                    reading = false
                } else {
                    socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                    when (val value = socket.getInputStream().read()) {
                        -1 -> reading = false
                        '\n'.code -> complete = true
                        else -> bytes[length++] = value.toByte()
                    }
                }
            }
            val status = String(bytes, 0, length, StandardCharsets.US_ASCII).trimEnd('\r')
            complete && Regex("HTTP/1\\.[01] 200(?: .*)?").matches(status)
        }
    }.getOrDefault(false)
}
