package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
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
}
