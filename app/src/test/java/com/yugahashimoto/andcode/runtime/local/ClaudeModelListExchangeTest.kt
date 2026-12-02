package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ClaudeModelListExchangeTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val initial =
        listOf(
            ClaudeModelInfo("default", "Default (recommended)"),
            ClaudeModelInfo("opus", "Opus 5.5"),
            ClaudeModelInfo("sonnet", "Sonnet 5.5"),
        )

    private val late = initial + ClaudeModelInfo("claude-account-only", "Account only")

    private fun exchange(
        pollIntervalMillis: Long = 10L,
        graceMillis: Long = 50L,
    ) = ClaudeModelListExchange(
        json,
        pollIntervalMillis = pollIntervalMillis,
        graceMillis = graceMillis,
    )

    @Test
    fun `a failed initialize is reported as failed`() {
        val exchange = exchange()

        assertEquals(
            ClaudeModelListExchange.Step.Failed("control_response subtype=error"),
            exchange.accept(
                """{"type":"control_response","response":{"subtype":"error","request_id":"init-1","error":"not signed in"}}""",
            ),
        )
        assertNull(exchange.fallback())
    }

    @Test
    fun `unrelated lines are ignored until the initialize answer`() {
        val exchange = exchange()

        assertEquals(
            ClaudeModelListExchange.Step.Waiting,
            exchange.accept("""{"type":"system","subtype":"hook_started"}"""),
        )
        // A list_models answer cannot arrive before initialize; it must not answer initialize.
        assertEquals(ClaudeModelListExchange.Step.Waiting, exchange.accept(listLine(1, late)))
        assertNull(exchange.fallback())
    }

    @Test
    fun `a differing poll answer is done at once`() {
        val exchange = exchange()

        assertEquals(ClaudeModelListExchange.Step.Answered(initial), exchange.accept(initializeLine()))
        assertEquals(ClaudeModelListExchange.Step.Done(late), exchange.accept(listLine(1, late)))
    }

    @Test
    fun `reads the entries Claude Code 2_1_311 really sends`() {
        // Trimmed from a real exchange: every entry carries more keys than this app keeps, and a
        // list_models answer holds only `models`, while initialize also carries commands and more.
        val builtIn =
            """{"value":"opus","resolvedModel":"claude-opus-5-5","displayName":"Opus","description":"Opus 5.5","supportsEffort":true,"supportedEffortLevels":["low","medium","high","xhigh","max"],"supportsAdaptiveThinking":true,"supportsFastMode":true,"supportsAutoMode":true,"supportsThinkingOff":false}"""
        val accountOption =
            """{"value":"claude-probe-server-1","resolvedModel":"claude-probe-server-1","displayName":"Probe Server","description":"from bootstrap","supportsEffort":true,"supportedEffortLevels":["low","medium","high","xhigh","max"],"supportsAdaptiveThinking":true,"supportsAutoMode":true,"supportsThinkingOff":true}"""
        val exchange = exchange()

        exchange.accept(
            """{"type":"control_response","response":{"subtype":"success","request_id":"init-1","response":{"commands":[],"models":[$builtIn],"pid":1}}}""",
        )
        val step =
            exchange.accept(
                """{"type":"control_response","response":{"subtype":"success","request_id":"list-3","response":{"models":[$builtIn,$accountOption]}}}""",
            ) as ClaudeModelListExchange.Step.Done

        assertEquals(listOf("opus", "claude-probe-server-1"), step.models.map { it.value })
        assertEquals("claude-probe-server-1", step.models.last().resolvedModel)
        assertNull(step.note)
    }

    @Test
    fun `identical poll answers are done only at the last poll`() {
        val exchange = exchange()

        exchange.accept(initializeLine())
        repeat(ClaudeModels.LIST_MODELS_POLL_COUNT - 1) { index ->
            assertEquals(
                ClaudeModelListExchange.Step.Waiting,
                exchange.accept(listLine(index + 1, initial)),
            )
        }
        assertEquals(
            ClaudeModelListExchange.Step.Done(initial),
            exchange.accept(listLine(ClaudeModels.LIST_MODELS_POLL_COUNT, initial)),
        )
    }

    @Test
    fun `a rejected list_models is done with the initialize list and a note`() {
        val exchange = exchange()

        exchange.accept(initializeLine())
        assertEquals(
            ClaudeModelListExchange.Step.Done(initial, note = "list_models: control_response subtype=error"),
            exchange.accept(
                """{"type":"control_response","response":{"subtype":"error","request_id":"list-1","error":"Unsupported control request subtype: list_models"}}""",
            ),
        )
    }

    @Test
    fun `fallback is the initialize list before and after it arrives`() {
        val exchange = exchange()
        assertNull(exchange.fallback())

        exchange.accept(initializeLine())
        assertEquals(initial, exchange.fallback())

        exchange.accept(listLine(1, late))
        assertEquals(initial, exchange.fallback())
    }

    @Test
    fun `driver returns late options as soon as a poll differs`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        val responder =
            cli.respond { request ->
                when (pollNumber(request)) {
                    1 -> cli.enqueue(listLine(1, initial))
                    2 -> cli.enqueue(listLine(2, late))
                }
            }
        try {
            val outcome = exchange(pollIntervalMillis = 100L).run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(late, outcome.models)
            assertNull(outcome.note)
            assertTrue(cli.sent.size >= 2)
            assertTrue(cli.sent.size < ClaudeModels.LIST_MODELS_POLL_COUNT)
        } finally {
            scope.cancel()
            responder.interrupt()
        }
    }

    @Test
    fun `driver sends no more polls once it has settled`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        val responder = cli.respond { request -> cli.enqueue(listLine(pollNumber(request), late)) }
        try {
            val outcome = exchange(pollIntervalMillis = 100L).run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models
            assertEquals(late, outcome.models)

            val sentWhenSettled = cli.sent.size
            Thread.sleep(450L)

            assertEquals(sentWhenSettled, cli.sent.size)
            assertEquals("the driver leaves closing stdin to the caller", 1L, cli.closed.count)
        } finally {
            scope.cancel()
            responder.interrupt()
        }
    }

    @Test
    fun `driver keeps the initialize list when every poll is identical`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        val responder = cli.respond { request -> cli.enqueue(listLine(pollNumber(request), initial)) }
        try {
            val outcome = exchange(graceMillis = 1_000L).run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(initial, outcome.models)
            assertNull(outcome.note)
            assertEquals(ClaudeModels.LIST_MODELS_POLL_COUNT, cli.sent.size)
        } finally {
            scope.cancel()
            responder.interrupt()
        }
    }

    @Test
    fun `driver stops polling at a rejected list_models`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        val responder =
            cli.respond { request ->
                val requestId = request.substringAfter("\"request_id\":\"").substringBefore('"')
                cli.enqueue(
                    """{"type":"control_response","response":{"subtype":"error","request_id":"$requestId","error":"Unsupported control request subtype: list_models"}}""",
                )
            }
        try {
            val outcome = exchange(pollIntervalMillis = 400L).run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(initial, outcome.models)
            assertEquals("list_models: control_response subtype=error", outcome.note)
            assertEquals(1, cli.sent.size)
        } finally {
            scope.cancel()
            responder.interrupt()
        }
    }

    @Test
    fun `driver closes stdin after the grace when no poll is answered`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        try {
            val outcome = exchange().run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(initial, outcome.models)
            assertEquals("ended before list_models settled", outcome.note)
            assertTrue("stdin was not closed", cli.closed.await(2, TimeUnit.SECONDS))
            assertEquals(ClaudeModels.LIST_MODELS_POLL_COUNT, cli.sent.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `driver reports a failed initialize and sends no polls`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(
            """{"type":"control_response","response":{"subtype":"error","request_id":"init-1","error":"not signed in"}}""",
        )
        try {
            val outcome = exchange().run(scope, cli::readLine, cli::send, cli::closeInput)

            assertEquals(ClaudeModelListExchange.Outcome.Failed("control_response subtype=error"), outcome)
            assertEquals(0, cli.sent.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `driver reports ended when the stream stops before any answer`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.endStream()
        try {
            val outcome = exchange().run(scope, cli::readLine, cli::send, cli::closeInput)

            assertEquals(ClaudeModelListExchange.Outcome.Ended, outcome)
            assertEquals(0, cli.sent.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `driver sends numbered polls in order`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.enqueue(initializeLine())
        val responder = cli.respond { request -> cli.enqueue(listLine(pollNumber(request), initial)) }
        try {
            val outcome = exchange().run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(
                (1..ClaudeModels.LIST_MODELS_POLL_COUNT).map { "list-$it" },
                cli.sent.map { request -> request.substringAfter("\"request_id\":\"").substringBefore('"') },
            )
        } finally {
            scope.cancel()
            responder.interrupt()
        }
    }

    @Test
    fun `driver stops polling when send throws`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val cli = FakeCli()
        cli.failSend = true
        cli.enqueue(initializeLine())
        try {
            val outcome = exchange(graceMillis = 20L).run(scope, cli::readLine, cli::send, cli::closeInput)
            outcome as ClaudeModelListExchange.Outcome.Models

            assertEquals(initial, outcome.models)
            assertEquals("ended before list_models settled", outcome.note)
            assertEquals(1, cli.sendAttempts.get())
            assertEquals(0, cli.sent.size)
            assertTrue("stdin was not closed", cli.closed.await(2, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    private fun initializeLine(models: List<ClaudeModelInfo> = initial): String = modelsLine("init-1", models)

    private fun listLine(
        poll: Int,
        models: List<ClaudeModelInfo>,
    ): String = modelsLine("list-$poll", models)

    private fun modelsLine(
        requestId: String,
        models: List<ClaudeModelInfo>,
    ): String {
        val entries =
            models.joinToString(",") { model ->
                """{"value":"${model.value}","displayName":"${model.displayName}"}"""
            }
        return """{"type":"control_response","response":{"subtype":"success","request_id":"$requestId","response":{"models":[$entries]}}}"""
    }

    private fun pollNumber(request: String): Int =
        request
            .substringAfter("\"request_id\":\"${ClaudeModels.LIST_MODELS_REQUEST_ID_PREFIX}")
            .substringBefore('"')
            .toInt()

    /**
     * A fake `claude` process: [enqueue]d lines are stdout, [sent] requests are stdin.
     *
     * A queue cannot hold null, so [EndOfStream] stands in for the end of stdout that
     * [readLine] turns back into null.
     */
    private class FakeCli {
        private object EndOfStream

        private val lines = LinkedBlockingQueue<Any>()
        private val requests = LinkedBlockingQueue<String>()

        val sent = CopyOnWriteArrayList<String>()
        val closed = CountDownLatch(1)
        val sendAttempts = AtomicInteger()

        @Volatile
        var failSend = false

        fun enqueue(line: String) {
            lines.put(line)
        }

        fun endStream() {
            lines.put(EndOfStream)
        }

        fun respond(handler: (String) -> Unit): Thread =
            thread(isDaemon = true, name = "fake-claude-cli") {
                try {
                    while (true) {
                        val request = requests.poll(5, TimeUnit.SECONDS) ?: continue
                        handler(request)
                    }
                } catch (_: InterruptedException) {
                    // The test is over.
                }
            }

        fun readLine(): String? {
            val value = lines.poll(5, TimeUnit.SECONDS) ?: error("fake CLI timed out waiting for stdout")
            return if (value === EndOfStream) null else value as String
        }

        fun send(request: String) {
            sendAttempts.incrementAndGet()
            if (failSend) throw IOException("stdin is closed")
            sent += request
            requests.put(request)
        }

        fun closeInput() {
            closed.countDown()
            lines.put(EndOfStream)
        }
    }
}
