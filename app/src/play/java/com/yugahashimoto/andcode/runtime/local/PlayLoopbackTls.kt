package com.yugahashimoto.andcode.runtime.local

import okhttp3.CertificatePinner
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.IOException
import java.net.Proxy
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit

/**
 * Transport for the bundled Play runtime. Do not select it by URL for user-supplied remotes.
 * Its expected certificate comes from the app, never from whatever answers on the port.
 */
internal class PlayLoopbackTls(
    expectedCertificate: X509Certificate,
    private val port: Int,
) {
    init {
        require(port in 1..MAX_PORT)
    }

    val baseUrl: HttpUrl =
        HttpUrl.Builder()
            .scheme("https")
            .host(HOST)
            .port(port)
            .build()

    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(expectedCertificate).build()

    val client: OkHttpClient =
        OkHttpClient.Builder()
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .certificatePinner(CertificatePinner.Builder().add(HOST, CertificatePinner.pin(expectedCertificate)).build())
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val url = chain.request().url
                if (!url.isHttps || url.host != HOST || url.port != port) {
                    throw IOException("OpenCode request is outside the pinned loopback endpoint")
                }
                chain.proceed(chain.request())
            }.build()

    /** Accepts a challenge only after verifying the TLS peer. Never attaches Basic credentials. */
    fun respondsToUnauthenticatedHealthProbe(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val health = baseUrl.newBuilder().addPathSegments("global/health").build()
        val call = client.newCall(Request.Builder().url(health).build())
        call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { it.code == HTTP_UNAUTHORIZED }
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        private const val HOST = "127.0.0.1"
        private const val MAX_PORT = 65535
        private const val CONNECT_TIMEOUT_SECONDS = 15L
        private const val READ_TIMEOUT_SECONDS = 120L
        private const val WRITE_TIMEOUT_SECONDS = 30L
        private const val HTTP_UNAUTHORIZED = 401
        private const val CERTIFICATE_VALIDITY_DAYS = 3650L

        fun createCertificate(): HeldCertificate =
            HeldCertificate.Builder()
                .ecdsa256()
                .duration(CERTIFICATE_VALIDITY_DAYS, TimeUnit.DAYS)
                .commonName("AndCode local runtime")
                .addSubjectAlternativeName(HOST)
                .build()
    }
}
