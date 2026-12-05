package com.yugahashimoto.andcode.runtime.local

import okhttp3.Credentials
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class PlayLoopbackTlsTest {
    @Test
    fun trustedPeerCanChallengeWithoutReceivingCredentials() {
        val certificate = PlayLoopbackTls.createCertificate()
        server(certificate).use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val transport = PlayLoopbackTls(certificate.certificate, server.port)
            assertTrue(transport.respondsToUnauthenticatedHealthProbe(2_000))
            val received = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/global/health", received.path)
            assertNull(received.getHeader("Authorization"))
        }
    }

    @Test
    fun matchingLoopbackNameWithDifferentCertificateCannotReceiveAuthorization() {
        val expected = PlayLoopbackTls.createCertificate()
        val other = PlayLoopbackTls.createCertificate()
        server(other).use { server ->
            val transport = PlayLoopbackTls(expected.certificate, server.port)
            assertFalse(transport.respondsToUnauthenticatedHealthProbe(2_000))
            assertThrows(IOException::class.java) {
                transport.client.newCall(authorizedRequest(transport)).execute().close()
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun trustedCertificateStillRequiresMatchingIpSan() {
        val wrongHost =
            HeldCertificate.Builder()
                .commonName("AndCode local runtime")
                .addSubjectAlternativeName("localhost")
                .build()
        server(wrongHost).use { server ->
            val transport = PlayLoopbackTls(wrongHost.certificate, server.port)
            assertFalse(transport.respondsToUnauthenticatedHealthProbe(2_000))
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun disallowsCleartextAndDoesNotFollowRedirects() {
        val certificate = PlayLoopbackTls.createCertificate()
        server(certificate).use { server ->
            MockWebServer().use { redirect ->
                redirect.start(loopback(), 0)
                val transport = PlayLoopbackTls(certificate.certificate, server.port)
                val cleartext = authorizedRequest(transport).newBuilder().url(redirect.url("/")).build()
                assertThrows(IOException::class.java) {
                    transport.client.newCall(cleartext).execute().close()
                }
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", redirect.url("/")))
                transport.client.newCall(authorizedRequest(transport)).execute().use { assertEquals(302, it.code) }
                assertEquals(1, server.requestCount)
                assertEquals(0, redirect.requestCount)
            }
        }
    }

    private fun authorizedRequest(transport: PlayLoopbackTls): Request =
        Request.Builder()
            .url(transport.baseUrl)
            .header("Authorization", Credentials.basic("opencode", "synthetic-test-secret"))
            .build()

    private fun server(certificate: HeldCertificate): MockWebServer =
        MockWebServer().apply {
            val certs = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            useHttps(certs.sslSocketFactory(), false)
            start(loopback(), 0)
        }

    private fun loopback(): InetAddress = InetAddress.getByName("127.0.0.1")
}
