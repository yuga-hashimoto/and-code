package com.yugahashimoto.andcode.runtime.local

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class LocalRuntimeHealthProbeTest {
    @Test
    fun `sends authenticated health request and accepts a successful response`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"healthy\":true}"))
            server.start()

            assertTrue(probeLocalRuntimeHealth(server.port, "synthetic", 1000))

            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/global/health", request.path)
            assertEquals("Basic b3BlbmNvZGU6c3ludGhldGlj", request.getHeader("Authorization"))
        }
    }

    @Test
    fun `rejects unsuccessful responses`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()
            assertFalse(probeLocalRuntimeHealth(server.port, "synthetic", 1000))
        }
    }

    @Test
    fun `fails promptly when a listening server does not respond`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            assertFalse(probeLocalRuntimeHealth(server.port, "synthetic", 100))
        }
    }

    @Test
    fun `rejects invalid ports and empty passwords`() {
        assertFalse(probeLocalRuntimeHealth(0, "synthetic", 100))
        assertFalse(probeLocalRuntimeHealth(65536, "synthetic", 100))
        assertFalse(probeLocalRuntimeHealth(1, "", 100))
    }
}
