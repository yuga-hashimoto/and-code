package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClaudeModelCatalogTest {
    @get:Rule val folder = TemporaryFolder()

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    private val fetched =
        listOf(
            ClaudeModelInfo(value = "opus", displayName = "Opus", resolvedModel = "claude-opus-5-5"),
            ClaudeModelInfo(value = "sonnet", displayName = "Sonnet 5.5"),
        )

    private fun catalog(
        scope: CoroutineScope,
        fetch: suspend () -> List<ClaudeModelInfo>?,
        file: File = File(folder.root, "claude-models.json"),
        credentialsStamp: () -> Long? = { null },
        clock: () -> Long = { NOW },
        ttlMillis: Long = ClaudeModelCatalog.DEFAULT_TTL_MILLIS,
    ) = ClaudeModelCatalog(
        file = file,
        json = json,
        scope = scope,
        fetch = fetch,
        credentialsStamp = credentialsStamp,
        clock = clock,
        ttlMillis = ttlMillis,
    )

    @Test
    fun `cached list turns stale when the credentials file changes`() =
        runTest {
            var stamp: Long? = 100L
            var fetches = 0
            val catalog =
                catalog(scope = this, fetch = {
                    fetches++
                    fetched
                }, credentialsStamp = { stamp })

            catalog.refresh(force = true)
            advanceUntilIdle()

            assertEquals(1, fetches)
            assertTrue(catalog.isFresh())
            assertEquals(fetched, catalog.models.value)

            stamp = 200L
            assertFalse(catalog.isFresh())

            stamp = 100L
            assertTrue(catalog.isFresh())
        }

    @Test
    fun `a missing credentials file is its own state`() =
        runTest {
            var stamp: Long? = null
            val catalog = catalog(scope = this, fetch = { fetched }, credentialsStamp = { stamp })

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(catalog.isFresh())

            stamp = 100L
            assertFalse(catalog.isFresh())

            stamp = null
            assertTrue(catalog.isFresh())
        }

    @Test
    fun `a sign-in while the fetch is running leaves the saved list stale`() =
        runTest {
            var stamp: Long? = 100L
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val catalog =
                catalog(
                    scope = this,
                    credentialsStamp = { stamp },
                    fetch = {
                        started.complete(Unit)
                        release.await()
                        fetched
                    },
                )

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(started.isCompleted)

            // The credentials file changed while the CLI was being asked for the list.
            stamp = 200L
            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(fetched, catalog.models.value)
            assertFalse(catalog.isFresh())
        }

    @Test
    fun `a saved cache reloads with the credentials stamp it was fetched under`() =
        runTest {
            var stamp: Long? = 100L
            val file = File(folder.root, "claude-models.json")
            catalog(scope = this, file = file, fetch = { fetched }, credentialsStamp = { stamp })
                .also { it.refresh(force = true) }
            advanceUntilIdle()

            val sameStamp =
                catalog(
                    scope = this,
                    file = file,
                    fetch = { error("a fresh reloaded cache must not fetch") },
                    credentialsStamp = { stamp },
                )
            assertEquals(fetched, sameStamp.models.value)
            assertTrue(sameStamp.isFresh())

            stamp = 200L
            val changedStamp =
                catalog(
                    scope = this,
                    file = file,
                    fetch = { error("a stale reloaded cache must not fetch on construction") },
                    credentialsStamp = { stamp },
                )
            assertEquals(fetched, changedStamp.models.value)
            assertFalse(changedStamp.isFresh())
        }

    @Test
    fun `a cache file written without a credentials field still loads`() =
        runTest {
            val file = File(folder.root, "claude-models.json")
            file.writeText(
                """{"fetchedAtMillis":$NOW,"models":[{"value":"opus","displayName":"Opus 5.5"}]}""",
            )

            val catalog =
                catalog(
                    scope = this,
                    file = file,
                    fetch = { error("a loaded cache must not fetch") },
                    credentialsStamp = { null },
                )

            assertEquals(listOf(ClaudeModelInfo("opus", "Opus 5.5")), catalog.models.value)
            // The old cache has no stamp to compare, so it cannot be proven fresh.
            assertFalse(catalog.isFresh())
        }

    @Test
    fun `a corrupt cache is ignored`() =
        runTest {
            val file = File(folder.root, "claude-models.json")
            file.writeText("{not valid json")

            val catalog = catalog(scope = this, file = file, fetch = { null })

            assertTrue(catalog.models.value.isEmpty())
            assertFalse(catalog.isFresh())
        }

    @Test
    fun `clear deletes the cache and publishes an empty list`() =
        runTest {
            val file = File(folder.root, "claude-models.json")
            val catalog = catalog(scope = this, file = file, fetch = { fetched })

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertEquals(fetched, catalog.models.value)
            assertTrue(file.isFile)

            catalog.clear()

            assertTrue(catalog.models.value.isEmpty())
            assertFalse(file.exists())
            assertFalse(catalog.isFresh())
        }

    @Test
    fun `a fetch already running when the user signs out cannot restore the old list`() =
        runTest {
            val file = File(folder.root, "claude-models.json")
            var fetches = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val catalog =
                catalog(
                    scope = this,
                    file = file,
                    fetch = {
                        fetches += 1
                        if (fetches > 1) {
                            started.complete(Unit)
                            release.await()
                        }
                        fetched
                    },
                )

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertEquals(fetched, catalog.models.value)

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(started.isCompleted)

            catalog.clear()
            assertTrue(catalog.models.value.isEmpty())
            assertFalse(file.exists())

            release.complete(Unit)
            advanceUntilIdle()

            assertTrue(catalog.models.value.isEmpty())
            assertFalse(file.exists())
        }

    @Test
    fun `a forced refresh during a running fetch runs exactly one more fetch`() =
        runTest {
            var fetches = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val catalog =
                catalog(
                    scope = this,
                    fetch = {
                        fetches += 1
                        if (fetches == 1) {
                            started.complete(Unit)
                            release.await()
                        }
                        fetched
                    },
                )

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(started.isCompleted)

            catalog.refresh(force = true)
            catalog.refresh(force = true)
            assertEquals(1, fetches)

            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(2, fetches)
            assertEquals(fetched, catalog.models.value)
        }

    @Test
    fun `a non-forced refresh during a running fetch queues nothing`() =
        runTest {
            var fetches = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val catalog =
                catalog(
                    scope = this,
                    fetch = {
                        fetches += 1
                        if (fetches == 1) {
                            started.complete(Unit)
                            release.await()
                        }
                        fetched
                    },
                )

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(started.isCompleted)

            catalog.refresh(force = false)
            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(1, fetches)
            assertEquals(fetched, catalog.models.value)
        }

    @Test
    fun `a forced refresh that arrives as the fetch finishes still runs`() =
        runTest {
            var fetches = 0
            lateinit var catalog: ClaudeModelCatalog
            catalog =
                catalog(
                    scope = this,
                    fetch = {
                        fetches += 1
                        // The request lands after the fetch produced its result but before the
                        // scheduling coroutine has finished.
                        if (fetches == 1) catalog.refresh(force = true)
                        fetched
                    },
                )

            catalog.refresh(force = true)
            advanceUntilIdle()

            assertEquals(2, fetches)
        }

    @Test
    fun `non-forced refreshes respect the failure cooldown`() =
        runTest {
            var now = NOW
            var fetches = 0
            val catalog =
                catalog(scope = this, fetch = {
                    fetches++
                    null
                }, clock = { now })

            catalog.refresh(force = false)
            advanceUntilIdle()
            assertEquals(1, fetches)

            now += ClaudeModelCatalog.FAILURE_COOLDOWN_MILLIS - 1L
            catalog.refresh(force = false)
            advanceUntilIdle()
            assertEquals(1, fetches)

            now += 1L
            catalog.refresh(force = false)
            advanceUntilIdle()
            assertEquals(2, fetches)
        }

    @Test
    fun `a forced refresh bypasses the failure cooldown`() =
        runTest {
            var fetches = 0
            val catalog =
                catalog(scope = this, fetch = {
                    fetches++
                    null
                })

            catalog.refresh(force = false)
            advanceUntilIdle()
            assertEquals(1, fetches)

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertEquals(2, fetches)
        }

    @Test
    fun `a cached list turns stale after the ttl`() =
        runTest {
            var now = NOW
            val catalog = catalog(scope = this, fetch = { fetched }, clock = { now })

            catalog.refresh(force = true)
            advanceUntilIdle()
            assertTrue(catalog.isFresh())

            now += ClaudeModelCatalog.DEFAULT_TTL_MILLIS - 1L
            assertTrue(catalog.isFresh())

            now += 1L
            assertFalse(catalog.isFresh())
        }

    private companion object {
        const val NOW = 1_000_000L
    }
}
