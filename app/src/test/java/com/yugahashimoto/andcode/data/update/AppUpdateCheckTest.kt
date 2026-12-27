package com.yugahashimoto.andcode.data.update

import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.TimeUnit

class AppUpdateCheckTest {
    private val page = AppUpdateCheck.RELEASES_PAGE + "tag/v1.2.95"
    private var now = TimeUnit.DAYS.toMillis(100)
    private var lookups = 0

    private fun check(
        store: InMemorySharedPreferences = InMemorySharedPreferences(),
        current: String = "1.2.91",
        latest: () -> LatestRelease? = { LatestRelease("v1.2.95", page, now) },
    ) = AppUpdateCheck(store, current, fetchLatest = {
        lookups++
        latest()
    }, now = { now })

    @Test
    fun `a newer release is offered with its page`() =
        runBlocking {
            assertEquals(AppUpdate("1.2.95", page), check().available())
        }

    @Test
    fun `the release in use or an older one offers nothing`() =
        runBlocking {
            assertNull(check(current = "1.2.95").available())
            assertNull(check(current = "1.3.0").available())
        }

    @Test
    fun `GitHub is asked at most once a day`() =
        runBlocking {
            val store = InMemorySharedPreferences()
            check(store).available()
            now += TimeUnit.HOURS.toMillis(23)
            check(store).available()
            assertEquals(1, lookups)
            now += TimeUnit.HOURS.toMillis(2)
            check(store).available()
            assertEquals(2, lookups)
        }

    @Test
    fun `a failed lookup falls back to the last answer, or to nothing`() =
        runBlocking {
            val store = InMemorySharedPreferences()
            assertNull(check(store) { error("offline") }.available())
            now += TimeUnit.HOURS.toMillis(2)
            check(store).available()
            now += TimeUnit.DAYS.toMillis(2)
            assertEquals(AppUpdate("1.2.95", page), check(store) { error("offline") }.available())
        }

    @Test
    fun `a failed lookup is not repeated on every visit`() =
        runBlocking {
            val store = InMemorySharedPreferences()
            repeat(3) { check(store) { null }.available() }
            assertEquals(1, lookups)
            now += TimeUnit.HOURS.toMillis(2)
            check(store).available()
            assertEquals(2, lookups)
        }

    @Test
    fun `a page outside this repository's releases is never offered`() =
        runBlocking {
            assertNull(check { LatestRelease("v9.9.9", "https://example.com/and-code", now) }.available())
        }
}
