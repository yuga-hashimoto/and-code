package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CustomProviderModelFetcherTest {
    private lateinit var server: MockWebServer
    private val fetcher = CustomProviderModelFetcher(OkHttpClient())

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `fetch reads OpenAI style data ids and sends the bearer key`() {
        server.enqueue(
            MockResponse().setBody("""{"object":"list","data":[{"id":"b-model"},{"id":"a-model"},{"id":"b-model"}]}"""),
        )

        val models = runBlocking { fetcher.fetch(server.url("/v1/").toString(), " sk-test-key ") }

        assertEquals(listOf("a-model", "b-model"), models)
        val request = server.takeRequest()
        assertEquals("/v1/models", request.path)
        assertEquals("Bearer sk-test-key", request.getHeader("Authorization"))
    }

    @Test
    fun `fetch omits the authorization header without a key`() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"llama3"}]}"""))

        val models = runBlocking { fetcher.fetch(server.url("/v1").toString(), "  ") }

        assertEquals(listOf("llama3"), models)
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `fetch rejects malformed api keys without leaking the key in error messages`() {
        val malformedKeys =
            listOf(
                "sk-secret\nline2",
                "Bearer sk-secret",
                "sk-secret\u200B",
                "sk-secret\u0000",
                "sk-秘密キー",
            )
        for (badKey in malformedKeys) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { fetcher.fetch(server.url("/v1").toString(), badKey) }
                }
            val message = error.message.orEmpty()
            assertTrue("Expected non-empty error message", message.isNotBlank())
            assertTrue("Error message must not leak raw API key: $message", !message.contains("sk-secret") && !message.contains("秘密キー"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetch fails on an http error`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

        val error =
            assertThrows(IllegalStateException::class.java) {
                runBlocking { fetcher.fetch(server.url("/v1").toString(), "bad") }
            }
        assertTrue(error.message.orEmpty().contains("401"))
    }

    @Test
    fun `modelsUrl rejects a non http url`() {
        assertThrows(IllegalArgumentException::class.java) { CustomProviderModelFetcher.modelsUrl("not a url") }
        assertEquals("https://api.example.com/v1/models", CustomProviderModelFetcher.modelsUrl(" https://api.example.com/v1/ "))
    }

    @Test
    fun `parseModelIds accepts bare arrays and models fields`() {
        assertEquals(listOf("x", "y"), CustomProviderModelFetcher.parseModelIds("""["y","x"," "]"""))
        assertEquals(listOf("m1"), CustomProviderModelFetcher.parseModelIds("""{"models":[{"name":"m1"}]}"""))
        assertEquals(emptyList<String>(), CustomProviderModelFetcher.parseModelIds("""{"data":"nope"}"""))
    }

    @Test
    fun `parseModelIds rejects non json`() {
        assertThrows(IllegalStateException::class.java) { CustomProviderModelFetcher.parseModelIds("<html>") }
    }

    @Test
    fun `parseModelIds rejects scalar responses rather than treating them as empty lists`() {
        listOf("null", "true", "42", "\"error\"").forEach { body ->
            assertThrows(IllegalStateException::class.java) { CustomProviderModelFetcher.parseModelIds(body) }
        }
    }

    @Test
    fun `constructor rejects non-positive maxResponseBytes`() {
        assertThrows(IllegalArgumentException::class.java) { CustomProviderModelFetcher(maxResponseBytes = 0L) }
        assertThrows(IllegalArgumentException::class.java) { CustomProviderModelFetcher(maxResponseBytes = -1L) }
    }

    @Test
    fun `fetch sends no-cache and no-store cache control so credentials are never cached`() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m1"}]}"""))

        runBlocking { fetcher.fetch(server.url("/v1").toString(), "sk-secret") }

        val cacheControl = server.takeRequest().getHeader("Cache-Control").orEmpty()
        assertTrue(cacheControl.contains("no-store"))
        assertTrue(cacheControl.contains("no-cache"))
    }

    @Test
    fun `fetch rejects oversized Content-Length and chunked responses`() {
        val smallFetcher = CustomProviderModelFetcher(OkHttpClient(), maxResponseBytes = 32L)
        val oversized = """{"data":[{"id":"${"a".repeat(64)}"}]}"""

        server.enqueue(MockResponse().setBody(oversized))
        val declaredError =
            assertThrows(IllegalStateException::class.java) {
                runBlocking { smallFetcher.fetch(server.url("/v1").toString(), null) }
            }
        assertTrue(declaredError.message.orEmpty().contains("exceeds 32 bytes"))

        server.enqueue(MockResponse().setChunkedBody(oversized, 8))
        val chunkedError =
            assertThrows(IllegalStateException::class.java) {
                runBlocking { smallFetcher.fetch(server.url("/v1").toString(), null) }
            }
        assertTrue(chunkedError.message.orEmpty().contains("exceeds 32 bytes"))
    }

    @Test
    fun `fetch accepts responses matching maxResponseBytes exactly`() {
        val exactBody = """{"data":[{"id":"exact-model"}]}"""
        val exactLimit = exactBody.toByteArray(Charsets.UTF_8).size.toLong()
        val exactFetcher = CustomProviderModelFetcher(OkHttpClient(), maxResponseBytes = exactLimit)

        server.enqueue(MockResponse().setBody(exactBody))
        assertEquals(listOf("exact-model"), runBlocking { exactFetcher.fetch(server.url("/v1").toString(), null) })

        server.enqueue(MockResponse().setChunkedBody(exactBody, 8))
        assertEquals(listOf("exact-model"), runBlocking { exactFetcher.fetch(server.url("/v1").toString(), null) })
    }

    @Test
    fun `fetch cancels the in-flight HTTP call promptly when coroutine is cancelled`() {
        val requestReceived = CountDownLatch(1)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestReceived.countDown()
                    // Never answer, but keep the socket open: shutdown() closes it at once, where a
                    // long headers delay would keep the server thread asleep past shutdown's wait.
                    return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }

        var cancelled = false
        val startNanos = System.nanoTime()
        runBlocking {
            // On its own thread: runBlocking's single thread is about to block on the latch below,
            // so a plain launch would never get to send the request.
            val job =
                launch(Dispatchers.IO) {
                    try {
                        fetcher.fetch(server.url("/v1").toString(), null)
                    } catch (e: CancellationException) {
                        cancelled = true
                        throw e
                    }
                }
            assertTrue(requestReceived.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue(cancelled)
        assertTrue("Expected fast cancellation, took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun `models a chat cannot use are left out of the fetched list`() {
        val ids =
            listOf(
                "llama-3.1-8b",
                "nomic-embed-text",
                "text-embedding-3-small",
                "bge-reranker-v2",
                "whisper-1",
                "gpt-4o-mini-tts",
                "gpt-4o-transcribe",
                "omni-moderation-latest",
                "dall-e-3",
                "openai/dall-e-2",
                "openai/text-embedding-3-large",
                "qwen2.5-coder",
            )

        assertEquals(
            listOf("llama-3.1-8b", "qwen2.5-coder"),
            CustomProviderModelFetcher.chatModelIds(ids),
        )
    }

    @Test
    fun `fetch leaves non-chat models out of what it returns`() {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[{"id":"llama3"},{"id":"nomic-embed-text"},{"id":"openai/dall-e-3"},{"id":"openai/gpt-4o"}]}""",
            ),
        )

        val models = runBlocking { fetcher.fetch(server.url("/v1").toString(), null) }

        assertEquals(listOf("llama3", "openai/gpt-4o"), models)
    }

    @Test
    fun `a list of only non-chat models is kept whole`() {
        val ids = listOf("nomic-embed-text", "whisper-1")

        assertEquals(ids, CustomProviderModelFetcher.chatModelIds(ids))
    }
}
