package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Claude starts while a message is being written, so that it is ready when the message is sent. */
class ClaudeCodePreparedStartTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var log: File
    private lateinit var pids: File
    private lateinit var broken: File
    private lateinit var runtime: ClaudeCodeRuntime
    private lateinit var target: ClaudeCodeTarget
    private var beforeStart: () -> Unit = {}
    private var githubToken: String? = null

    @Before
    fun setUp() {
        log = folder.newFile()
        pids = folder.newFile()
        broken = File(folder.root, "broken")
        val installed = runtimeWithFakeClaude()
        runtime =
            ClaudeCodeRuntime(
                folder.root,
                {
                    beforeStart()
                    installed
                },
                githubToken = { githubToken },
            )
        target = ClaudeCodeTarget(runtime)
    }

    @After
    fun tearDown() = runtime.stopAll()

    @Test
    fun `a new chat gets the Claude that started while its first message was written`() =
        runBlocking {
            target.prepareMessage(null, "/workspace", sonnet)
            // The user goes on writing.
            target.prepareMessage(null, "/workspace", sonnet)

            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))

            awaitLog("start ${chat.id} sonnet", "message Hello")
        }

    @Test
    fun `only the chat that is written in last has a waiting Claude`() =
        runBlocking {
            target.prepareMessage(null, "/workspace/one", sonnet)
            awaitLog(1)
            target.prepareMessage(null, "/workspace/two", sonnet)
            awaitLog(2)
            assertEquals(listOf(false, true), running())

            val chat = target.createSession(null, "/workspace/two")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))

            awaitLog(3)
            val (one, two) = log.readLines()
            assertEquals(listOf("start ${chat.id} sonnet", "message Hello"), log.readLines().drop(1))
            assertNotEquals(one, two)
        }

    @Test
    fun `a chat that a schedule creates in another folder leaves the waiting Claude alone`() =
        runBlocking {
            target.prepareMessage(null, "/workspace/one", sonnet)
            awaitLog(1)

            val scheduled = target.createSession(null, "/workspace/two")
            val chat = target.createSession(null, "/workspace/one")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))

            awaitLog("start ${chat.id} sonnet", "message Hello")
            assertNotEquals(chat.id, scheduled.id)
        }

    @Test
    fun `a start that is called off while it waits for the Linux environment does not happen`() =
        runBlocking {
            val chat = target.createSession(null, "/workspace")
            val reasons =
                listOf(runtime::stopPrepared, runtime::restartForNewSignIn, runtime::stopAll, { runtime.deleteSessionData(chat.id) })
            for (callOff in reasons) {
                beforeStart = {
                    beforeStart = {}
                    callOff()
                }
                target.prepareMessage(chat.id, null, sonnet)
            }
            delay(300)
            assertEquals(emptyList<String>(), log.readLines())
        }

    @Test
    fun `writing in another chat calls off a start that is still to come`() =
        runBlocking {
            beforeStart = {
                beforeStart = {}
                runBlocking { target.prepareMessage(null, "/workspace/two", sonnet) }
            }
            target.prepareMessage(null, "/workspace/one", sonnet)

            val chat = target.createSession(null, "/workspace/two")
            awaitLog("start ${chat.id} sonnet")
        }

    @Test
    fun `writing on at the moment the time runs out keeps the waiting Claude`() =
        runBlocking {
            fun write() = runtime.prepare(null, "/workspace", ClaudePermissionMode.ACCEPT_EDITS, "sonnet", null, null)
            runtime.unusedProcessMillis = 200
            write()
            awaitLog(1)
            synchronized(runtime) {
                // The time runs out now, but whoever ends Claude needs this lock.
                Thread.sleep(500)
                runtime.unusedProcessMillis = 60_000
                write()
            }
            delay(300)
            assertEquals(listOf(true), running())
        }

    @Test
    fun `a sign-out ends the waiting Claude`() =
        runBlocking {
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)

            runtime.auth.signOut()

            assertEquals(listOf(false), running())
        }

    @Test
    fun `a model that is chosen later replaces the waiting Claude`() =
        runBlocking {
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)
            // Time for the session that the CLI names before it has a message, and which cannot be resumed.
            delay(100)

            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, opus.copy(text = "Hello"))

            awaitLog("start ${chat.id} sonnet", "start ${chat.id} opus", "message Hello")
        }

    @Test
    fun `a GitHub sign-in that comes later replaces the waiting Claude, but none that has had a message`() =
        runBlocking {
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)

            githubToken = "new"
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))
            awaitLog("start ${chat.id} sonnet", "start ${chat.id} sonnet", "message Hello")

            githubToken = "newer"
            target.sendMessage(chat.id, sonnet.copy(text = "Still there?"))
            awaitLog("start ${chat.id} sonnet", "start ${chat.id} sonnet", "message Hello", "message Still there?")
        }

    @Test
    fun `a change of the settings ends only a Claude that waits`() =
        runBlocking {
            val used = target.createSession(null, "/workspace")
            target.sendMessage(used.id, sonnet.copy(text = "Hello"))
            awaitLog(2)
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(3)

            runtime.stopPrepared()

            target.sendMessage(used.id, sonnet.copy(text = "Still there?"))
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hi"))
            awaitLog(6)
            assertEquals(listOf("message Still there?", "start ${chat.id} sonnet", "message Hi"), log.readLines().drop(3))
        }

    @Test
    fun `a Claude that gets no message ends, and no chat hears of it`() =
        runBlocking {
            runtime.unusedProcessMillis = 300
            val events = mutableListOf<OpenCodeEvent>()
            val listening = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events().collect(events::add) }

            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)
            delay(600)
            // A second start shows that the first one is gone.
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(2)

            assertTrue(target.listSessions(null).isEmpty())
            assertEquals(emptyList<OpenCodeEvent>(), events)
            listening.cancel()
        }

    @Test
    fun `a Claude that fails while it waits is no error, and sending starts another`() =
        runBlocking {
            val events = mutableListOf<OpenCodeEvent>()
            val listening = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events().collect(events::add) }
            broken.createNewFile()
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)
            delay(300)
            assertEquals(emptyList<OpenCodeEvent>(), events)
            assertFalse(runtime.needsForeground.value)
            listening.cancel()

            broken.delete()
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))

            awaitLog("start ${chat.id} sonnet", "start ${chat.id} sonnet", "message Hello")
        }

    @Test
    fun `a message that is sent while Claude is about to start goes through, and starts no second one`() {
        for (isNew in listOf(true, false)) {
            log.writeText("")
            var chat = if (isNew) null else runBlocking { target.createSession(null, "/workspace") }
            val preparing = CountDownLatch(1)
            val sent = CountDownLatch(1)
            // Only the first one waits, as it does for guest commands that run.
            beforeStart = {
                beforeStart = {}
                preparing.countDown()
                sent.await(5, TimeUnit.SECONDS)
            }
            val prepare = thread(isDaemon = true) { runBlocking { target.prepareMessage(chat?.id, "/workspace", sonnet) } }
            assertTrue(preparing.await(5, TimeUnit.SECONDS))
            val send =
                thread(isDaemon = true) {
                    runBlocking {
                        chat = chat ?: target.createSession(null, "/workspace")
                        target.sendMessage(chat!!.id, opus.copy(text = "Hello"))
                    }
                }
            send.join(5_000)
            assertFalse("sending waits for the start", send.isAlive)
            sent.countDown()
            prepare.join(5_000)

            assertFalse("preparing hangs", prepare.isAlive)
            runBlocking { awaitLog("start ${chat!!.id} opus", "message Hello") }
        }
    }

    @Test
    fun `a waiting Claude does not keep a chat from the terminal empty`() =
        runBlocking {
            val chat = target.createSession(null, "/workspace")
            val projects = File(folder.root, "environment/rootfs/root/.claude/projects/-workspace").apply { mkdirs() }
            File(projects, "${chat.id}.jsonl").apply {
                writeText(
                    """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"${chat.id}","timestamp":"2026-12-01T09:00:00Z",""" +
                        """"cwd":"/workspace","entrypoint":"cli","message":{"role":"user","content":"From the terminal"}}""",
                )
                setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
            }

            target.prepareMessage(chat.id, null, sonnet)
            awaitLog(1)

            assertEquals(1, target.listMessages(chat.id).size)
        }

    @Test
    fun `a Claude that has had a message is left alone`() =
        runBlocking {
            runtime.unusedProcessMillis = 300
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))

            target.prepareMessage(chat.id, null, opus)
            delay(600)
            target.sendMessage(chat.id, sonnet.copy(text = "Still there?"))

            awaitLog("start ${chat.id} sonnet", "message Hello", "message Still there?")
        }

    @Test
    fun `only a turn counts as running`() =
        runBlocking {
            target.prepareMessage(null, "/workspace", sonnet)
            awaitLog(1)
            assertEquals(false, runtime.hasTurnInFlight())

            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, sonnet.copy(text = "Hello"))
            assertEquals(true, runtime.hasTurnInFlight())
        }

    private val sonnet = PromptRequest(text = "", providerId = ClaudeModels.PROVIDER_ID, modelId = "sonnet")
    private val opus = sonnet.copy(modelId = "opus")

    private suspend fun awaitLog(vararg lines: String) {
        awaitLog(lines.size)
        delay(100)
        assertEquals(lines.toList(), log.readLines())
    }

    private suspend fun awaitLog(size: Int) = withTimeout(5_000) { while (log.readLines().size < size) delay(20) }

    /** Whether each Claude that has started still runs. */
    private suspend fun running(): List<Boolean> {
        delay(100)
        return pids.readLines().map { pid -> ProcessBuilder("kill", "-0", pid).start().waitFor() == 0 }
    }

    /** Stands in for PRoot, and so for the Claude in it. It logs the id and model it starts with, and each message. */
    private fun runtimeWithFakeClaude(): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = folder.newFolder()
        File(rootfs, "usr/bin/claude").apply { parentFile.mkdirs() }.createNewFile()
        val fake = File(rootfs, "fake.sh")
        fake.writeText(
            """
            #!/bin/sh
            PATH=/usr/bin:/bin
            case "$*" in *--input-format*) ;; *) exit 1 ;; esac
            echo ${'$'}${'$'} >> $pids
            echo "start $(echo "$*" | sed -E 's/.*--model ([a-z]+).*--session-id ([0-9a-f-]+).*/\2 \1/')" >> $log
            [ -e $broken ] && echo '{"type":"result","subtype":"error_during_execution","is_error":true,"errors":["Broken"]}' && exit 1
            echo '{"type":"system","subtype":"hook_started","session_id":"11111111-1111-4111-8111-111111111111"}'
            while read -r line; do echo "message $(echo "${'$'}line" | sed -E 's/.*"text":"([^"]*)".*/\1/')" >> $log; done
            """.trimIndent(),
        )
        fake.setExecutable(true)
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", installedAt = 0),
            commandSuite = EmbeddedCommandSuite.Paths(rootfs, rootfs, rootfs, proot = fake, loader = rootfs),
            rootfs = rootfs,
            openCode = null,
        )
    }
}
