package com.yugahashimoto.andcode.runtime.local

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class LocalRuntimeHealthProbeTest {
    @Test
    fun `sends no credentials and accepts the authentication challenge`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()

            assertTrue(probeLocalRuntimeHealth(server.port, 1000))

            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/global/health", request.path)
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test
    fun `rejects responses other than an authentication challenge`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(MockResponse().setResponseCode(500))
            server.start()
            assertFalse(probeLocalRuntimeHealth(server.port, 1000))
            assertFalse(probeLocalRuntimeHealth(server.port, 1000))
        }
    }

    @Test
    fun `fails promptly when a listening server does not respond`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            assertFalse(probeLocalRuntimeHealth(server.port, 100))
        }
    }

    @Test
    fun `rejects an oversized response header`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).addHeader("X-Fill", "x".repeat(5000)))
            server.start()
            assertFalse(probeLocalRuntimeHealth(server.port, 1000))
        }
    }

    @Test
    fun `rejects invalid ports`() {
        assertFalse(probeLocalRuntimeHealth(0, 100))
        assertFalse(probeLocalRuntimeHealth(65536, 100))
    }
}
