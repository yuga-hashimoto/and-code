package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalRuntimeReleaseClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `compares numeric OpenCode versions`() {
        assertTrue(compareRuntimeVersions("1.18.10", "1.18.3") > 0)
        assertTrue(compareRuntimeVersions("v2.0.0", "1.99.99") > 0)
        assertEquals(0, compareRuntimeVersions("v1.18.3", "1.18.3"))
        assertTrue(compareRuntimeVersions("1.18.2", "1.18.3") < 0)
    }

    @Test
    fun `reads the OpenCode 2 version output with its program name`() {
        assertEquals("2.4.4", normalizeRuntimeVersion("opencode v2.4.4"))
        assertEquals("2.4.4", normalizeRuntimeVersion("  OpenCode 2.4.4\n"))
        assertEquals("1.19.6", normalizeRuntimeVersion("1.19.6"))
        assertEquals("2.4.4", normalizeRuntimeVersion("v2.4.4"))
        assertTrue(compareRuntimeVersions("opencode v2.4.4", "1.19.6") > 0)
    }

    @Test
    fun `reads the first version in text with build info colour codes or warning lines`() {
        assertEquals("2.5.1", normalizeRuntimeVersion("opencode 2.5.1 (abc123)"))
        assertEquals("2.5.1", normalizeRuntimeVersion("2.5.1\n"))
        assertEquals("2.5.1", normalizeRuntimeVersion("\u001B[32m2.5.1\u001B[0m"))
        assertEquals("2.5.1", normalizeRuntimeVersion("\u001B[1m\u001B[32mopencode v2.5.1\u001B[0m"))
        assertEquals("2.5.1", normalizeRuntimeVersion("warning: unable to read config file\n2.5.1\n"))
        assertEquals("2.5.1", normalizeRuntimeVersion("warning: deprecated-flag ignored\n2.5.1"))
        assertEquals("2.5.1", normalizeRuntimeVersion("v2.5.1-beta.1"))
        assertEquals("2.5.1", normalizeRuntimeVersion("2.5.1+build.5"))
        assertEquals("2.5.1", normalizeRuntimeVersion("warning: config schema v1.2 is deprecated\n2.5.1\n"))
    }

    @Test
    fun `rejects version text without a release number`() {
        listOf("opencode", "", "abc", "2").forEach { version ->
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    normalizeRuntimeVersion(version)
                }
            assertTrue(error.message.orEmpty().contains("Invalid OpenCode version"))
        }
    }

    @Test
    fun `compares versions embedded in noisy output`() {
        assertTrue(compareRuntimeVersions("opencode 2.5.1 (abc123)", "2.5.0") > 0)
        assertEquals(0, compareRuntimeVersions("2.5.1\n", "2.5.1"))
    }

    @Test
    fun `selects exact arm64 musl asset and returns available release`() =
        runTest {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(
                        tag = "v1.19.0",
                        notes = "release notes",
                        assets =
                            listOf(
                                asset("opencode-linux-arm64.tar.gz", "a".repeat(64)),
                                asset("opencode-linux-arm64-musl.tar.gz", "b".repeat(64), size = 57_000_000),
                            ),
                    ),
                ),
            )
            val client = client()

            val result = client.check("1.18.3", "arm64-v8a")

            val available = result as LocalRuntimeUpdateCheck.Available
            assertEquals("1.18.3", available.currentVersion)
            assertEquals("1.19.0", available.release.version)
            assertEquals("release notes", available.release.releaseNotes)
            assertEquals("opencode-linux-arm64-musl.tar.gz", available.release.asset.name)
            assertEquals("b".repeat(64), available.release.asset.sha256)
            assertEquals(57_000_000, available.release.asset.sizeBytes)
            val request = server.takeRequest()
            assertEquals("application/vnd.github+json", request.getHeader("Accept"))
            assertEquals("AndCode", request.getHeader("User-Agent"))
        }

    @Test
    fun `returns up to date when latest is not newer`() =
        runTest {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(
                        tag = "v1.18.3",
                        notes = "same",
                        assets = listOf(asset("opencode-linux-x64-musl.tar.gz", "c".repeat(64))),
                    ),
                ),
            )

            val result = client().check("v1.18.3", "x86_64")

            assertEquals(
                LocalRuntimeUpdateCheck.UpToDate(currentVersion = "1.18.3", latestVersion = "1.18.3"),
                result,
            )
        }

    @Test
    fun `truncates release notes`() =
        runTest {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(
                        tag = "v1.19.0",
                        notes = "x".repeat(40),
                        assets = listOf(asset("opencode-linux-arm64-musl.tar.gz", "d".repeat(64))),
                    ),
                ),
            )

            val result =
                client(maxReleaseNotesCharacters = 12)
                    .check("1.18.3", "arm64-v8a") as LocalRuntimeUpdateCheck.Available

            assertEquals("x".repeat(12), result.release.releaseNotes)
        }

    @Test
    fun `rejects missing GitHub digest`() =
        runTest {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(
                        tag = "v1.19.0",
                        assets =
                            listOf(
                                """{"name":"opencode-linux-arm64-musl.tar.gz","size":100,"browser_download_url":"https://github.com/anomalyco/opencode/releases/download/v1.19.0/opencode-linux-arm64-musl.tar.gz","digest":null}""",
                            ),
                    ),
                ),
            )

            val error = runCatching { client().check("1.18.3", "arm64-v8a") }.exceptionOrNull()

            assertTrue(error?.message.orEmpty().contains("digest", ignoreCase = true))
        }

    @Test
    fun `rejects non https asset URL`() =
        runTest {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(
                        tag = "v1.19.0",
                        assets =
                            listOf(
                                asset(
                                    name = "opencode-linux-arm64-musl.tar.gz",
                                    digest = "e".repeat(64),
                                    url = "http://example.com/opencode.tar.gz",
                                ),
                            ),
                    ),
                ),
            )

            val error = runCatching { client().check("1.18.3", "arm64-v8a") }.exceptionOrNull()

            assertTrue(error?.message.orEmpty().contains("HTTPS", ignoreCase = true))
        }

    @Test
    fun `rejects unsupported ABI before network request`() =
        runTest {
            val error = runCatching { client().check("1.18.3", "armeabi-v7a") }.exceptionOrNull()

            assertTrue(error?.message.orEmpty().contains("ABI"))
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `sends the saved GitHub token and omits it when none is saved`() =
        runTest {
            val body = releaseJson(tag = "v1.18.3", assets = listOf(asset("opencode-linux-arm64-musl.tar.gz", "b".repeat(64))))
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))

            client(token = " ghp_saved ").check("1.18.3", "arm64-v8a")
            client(token = "").check("1.18.3", "arm64-v8a")

            assertEquals("Bearer ghp_saved", server.takeRequest().getHeader("Authorization"))
            assertNull(server.takeRequest().getHeader("Authorization"))
        }

    @Test
    fun `retries without the token when GitHub rejects it`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJson(tag = "v1.18.3", assets = listOf(asset("opencode-linux-arm64-musl.tar.gz", "b".repeat(64)))),
                ),
            )

            val result = client(token = "ghp_revoked").check("1.18.3", "arm64-v8a")

            assertTrue(result is LocalRuntimeUpdateCheck.UpToDate)
            assertEquals("Bearer ghp_revoked", server.takeRequest().getHeader("Authorization"))
            assertNull(server.takeRequest().getHeader("Authorization"))
        }

    private fun client(
        maxReleaseNotesCharacters: Int = 12_000,
        token: String? = null,
    ) = LocalRuntimeReleaseClient(
        httpClient = OkHttpClient(),
        endpoint = server.url("/repos/anomalyco/opencode/releases/latest"),
        maxReleaseNotesCharacters = maxReleaseNotesCharacters,
        tokenProvider = { token },
    )

    private fun releaseJson(
        tag: String,
        notes: String = "notes",
        assets: List<String>,
    ): String =
        """
        {
          "tag_name": "$tag",
          "body": ${jsonString(notes)},
          "assets": [${assets.joinToString(",")}]
        }
        """.trimIndent()

    private fun asset(
        name: String,
        digest: String,
        size: Long = 100,
        url: String = "https://github.com/anomalyco/opencode/releases/download/v1.19.0/$name",
    ): String =
        """
        {
          "name": "$name",
          "size": $size,
          "browser_download_url": "$url",
          "digest": "sha256:$digest"
        }
        """.trimIndent()

    private fun jsonString(value: String): String =
        buildString {
            append('"')
            value.forEach { character ->
                when (character) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    else -> append(character)
                }
            }
            append('"')
        }
}
