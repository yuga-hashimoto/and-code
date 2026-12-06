package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ClaudeAuthCoordinatorTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `begin returns without waiting for the runtime lookup`() {
        val lookupEntered = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        val beginReturned = CountDownLatch(1)
        val coordinator =
            ClaudeAuthCoordinator(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = {
                    lookupEntered.countDown()
                    releaseLookup.await(5, TimeUnit.SECONDS)
                    null
                },
            )

        val caller =
            thread(start = true, name = "main-thread-caller") {
                coordinator.begin()
                beginReturned.countDown()
            }

        try {
            assertTrue("the lookup should start off the caller's thread", lookupEntered.await(2, TimeUnit.SECONDS))
            assertTrue("begin() waited for the runtime lookup", beginReturned.await(2, TimeUnit.SECONDS))
            assertEquals(ClaudeAuthCoordinator.State.Starting, coordinator.state.value)

            val cancelStartedAt = System.nanoTime()
            coordinator.cancel()
            assertTrue(
                "cancel() waited for the runtime lookup",
                (System.nanoTime() - cancelStartedAt) < TimeUnit.SECONDS.toNanos(2),
            )
        } finally {
            releaseLookup.countDown()
            caller.join(2_000)
        }

        Thread.sleep(200)
        assertEquals(ClaudeAuthCoordinator.State.Starting, coordinator.state.value)

        coordinator.reset()
        assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)
    }

    @Test
    fun `reset while a lookup is pending lets a newer begin win without the stale lookup changing state`() {
        val firstLookupEntered = CountDownLatch(1)
        val releaseFirstLookup = CountDownLatch(1)
        var calls = 0
        val coordinator =
            ClaudeAuthCoordinator(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = {
                    if (calls++ == 0) {
                        firstLookupEntered.countDown()
                        releaseFirstLookup.await(5, TimeUnit.SECONDS)
                        null
                    } else {
                        null
                    }
                },
            )

        val caller =
            thread(start = true, name = "first-sign-in") {
                coordinator.begin()
            }
        try {
            assertTrue(firstLookupEntered.await(2, TimeUnit.SECONDS))
            coordinator.reset()
            assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)

            coordinator.begin()
            val failed = awaitState<ClaudeAuthCoordinator.State.Failed>(coordinator)
            assertEquals(ClaudeMessages.Default.runtimeMissing, failed.message)
        } finally {
            releaseFirstLookup.countDown()
            caller.join(2_000)
        }

        Thread.sleep(200)
        assertTrue(coordinator.state.value is ClaudeAuthCoordinator.State.Failed)
    }

    @Test
    fun `a missing runtime becomes a failed state`() {
        val coordinator = ClaudeAuthCoordinator(folder.root, installedRuntimeProvider = { null })

        coordinator.begin()

        val failed = awaitState<ClaudeAuthCoordinator.State.Failed>(coordinator)
        assertEquals(ClaudeMessages.Default.runtimeMissing, failed.message)
    }

    @Test
    fun `an exception from the runtime provider becomes a failed state`() {
        val coordinator =
            ClaudeAuthCoordinator(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = { error("lookup exploded") },
            )

        coordinator.begin()

        val failed = awaitState<ClaudeAuthCoordinator.State.Failed>(coordinator)
        assertTrue(failed.message.contains("lookup exploded"))
    }

    @Test
    fun `sign out publishes idle and reports the signed-out callback`() {
        var signedOut = 0
        val coordinator =
            ClaudeAuthCoordinator(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = { null },
                onSignedOut = { signedOut += 1 },
            )

        coordinator.signOut()

        assertEquals(1, signedOut)
        assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)
    }

    private inline fun <reified T : ClaudeAuthCoordinator.State> awaitState(coordinator: ClaudeAuthCoordinator): T =
        runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it is T } as T
            }
        }

    @Test
    fun `a code the CLI rejects ends verifying with its reply and stops the CLI`() {
        val (coordinator, started) =
            scriptedSignIn(
                "echo 'Open https://claude.ai/oauth/authorize?code=true'; printf 'Paste code here > '; " +
                    "read code; echo; echo 'OAuth error: Invalid code'; printf 'Paste code here > '; read again; sleep 30",
            )

        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }
        coordinator.submitCode("secret-code-123")
        val failed = awaitState(coordinator) { it is ClaudeAuthCoordinator.State.Failed } as ClaudeAuthCoordinator.State.Failed

        assertEquals(ClaudeMessages.codeRejected, failed.message)
        assertTrue(failed.transcript, failed.transcript.contains("Invalid code"))
        assertFalse("the echoed code must not be shown", failed.transcript.contains("secret-code-123"))
        assertTrue("the CLI should be stopped", started.single().waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun `verifying that never hears back times out and stops the CLI`() {
        val (coordinator, started) =
            scriptedSignIn(
                "echo 'Open https://claude.ai/oauth/authorize?code=true'; read code; echo 'Exchanging code'; sleep 30",
                verifyTimeoutMillis = 300,
            )

        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }
        coordinator.submitCode("abc")
        val verifying =
            awaitState(coordinator) {
                it is ClaudeAuthCoordinator.State.Verifying && it.transcript.isNotEmpty()
            } as ClaudeAuthCoordinator.State.Verifying
        assertTrue(verifying.transcript, verifying.transcript.contains("Exchanging code"))

        val failed = awaitState(coordinator) { it is ClaudeAuthCoordinator.State.Failed } as ClaudeAuthCoordinator.State.Failed
        assertEquals(ClaudeMessages.verifyTimedOut, failed.message)
        assertTrue("the CLI should be stopped", started.single().waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun `cancelling while verifying returns to idle and stops the CLI`() {
        val (coordinator, started) =
            scriptedSignIn("echo 'Open https://claude.ai/oauth/authorize?code=true'; read code; sleep 30")

        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }
        coordinator.submitCode("abc")
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.Verifying }
        coordinator.reset()

        assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)
        assertTrue("the CLI should be stopped", started.single().waitFor(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)
    }

    @Test
    fun `a harmless line mentioning an error does not fail the sign-in`() {
        val (coordinator, started) =
            scriptedSignIn("echo 'Open https://claude.ai/oauth/authorize?code=true'; read code; echo 'Retrying after error'; sleep 30")

        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }
        coordinator.submitCode("abc")
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.Verifying && it.transcript.contains("Retrying") }
        Thread.sleep(300)

        assertTrue("${coordinator.state.value}", coordinator.state.value is ClaudeAuthCoordinator.State.Verifying)
        assertTrue("the CLI must keep running", started.single().isAlive)
        coordinator.reset()
    }

    @Test
    fun `a timeout reports signed in when auth status says the login went through`() {
        val (coordinator, started) =
            scriptedSignIn(
                "echo 'Open https://claude.ai/oauth/authorize?code=true'; read code; echo 'Press Enter to continue'; sleep 30",
                verifyTimeoutMillis = 300,
                account = "me@example.com",
            )

        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }
        coordinator.submitCode("abc")

        assertEquals(
            ClaudeAuthCoordinator.State.SignedIn("me@example.com"),
            awaitState(coordinator) { it is ClaudeAuthCoordinator.State.SignedIn || it is ClaudeAuthCoordinator.State.Failed },
        )
        assertTrue("the CLI should be stopped", started.single().waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a stale signed-in state is forgotten but a sign-in in progress is kept`() {
        val (coordinator, _) =
            scriptedSignIn(
                "echo 'Open https://claude.ai/oauth/authorize?code=true'; read code; echo 'Press Enter to continue'; sleep 30",
                verifyTimeoutMillis = 300,
                account = "me@example.com",
            )
        coordinator.begin()
        awaitState(coordinator) { it is ClaudeAuthCoordinator.State.AwaitingBrowser }

        coordinator.forgetStaleSignIn(coordinator.state.value)
        assertTrue(coordinator.state.value is ClaudeAuthCoordinator.State.AwaitingBrowser)

        // A check that started before the sign-in completed must not undo it.
        val beforeSignIn = coordinator.state.value
        coordinator.submitCode("abc")
        val signedIn = awaitState(coordinator) { it is ClaudeAuthCoordinator.State.SignedIn }
        coordinator.forgetStaleSignIn(beforeSignIn)
        assertEquals(signedIn, coordinator.state.value)

        coordinator.forgetStaleSignIn(signedIn)
        assertEquals(ClaudeAuthCoordinator.State.Idle, coordinator.state.value)
    }

    private fun scriptedSignIn(
        script: String,
        verifyTimeoutMillis: Long = 60_000,
        account: String? = null,
    ): Pair<ClaudeAuthCoordinator, MutableList<Process>> {
        val started = mutableListOf<Process>()
        val unused = folder.newFolder()
        val runtime =
            LocalRuntimeInstaller.InstalledRuntime(
                metadata = LocalRuntimeMetadata(version = "test", port = 0, installedAt = 0),
                commandSuite = EmbeddedCommandSuite.Paths(unused, unused, unused, unused, unused, unused),
                rootfs = unused,
                openCode = null,
            )
        val coordinator =
            ClaudeAuthCoordinator(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = { runtime },
                verifyTimeoutMillis = verifyTimeoutMillis,
                accountLookup = { account },
                loginProcessFactory = {
                    ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start().also { started += it }
                },
            )
        return coordinator to started
    }

    private fun awaitState(
        coordinator: ClaudeAuthCoordinator,
        predicate: (ClaudeAuthCoordinator.State) -> Boolean,
    ): ClaudeAuthCoordinator.State = runBlocking { withTimeout(10_000) { coordinator.state.first(predicate) } }
}
