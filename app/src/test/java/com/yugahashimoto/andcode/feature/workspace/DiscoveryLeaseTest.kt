package com.yugahashimoto.andcode.feature.workspace

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DiscoveryLeaseTest {
    @Test
    fun `lease wraps collection and releases when discovery finishes`() =
        runTest {
            val events = mutableListOf<String>()
            val source =
                flow {
                    events += "discover"
                    emit(1)
                }.withDiscoveryLease {
                    events += "acquire"
                    val release: () -> Unit = { events += "release" }
                    release
                }
            assertEquals(emptyList<String>(), events)
            assertEquals(listOf(1), source.toList())
            assertEquals(listOf("acquire", "discover", "release"), events)
        }

    @Test
    fun `cancelling an active scan releases the lease`() =
        runTest {
            var acquired = 0
            var released = 0
            val source =
                flow<Int> { awaitCancellation() }.withDiscoveryLease {
                    acquired++
                    val release: () -> Unit = { released++ }
                    release
                }
            val collector = launch { source.collect {} }
            yield()
            assertEquals(1, acquired)
            assertEquals(0, released)
            collector.cancelAndJoin()
            assertEquals(1, released)
        }

    @Test
    fun `scan failure still releases the lease`() =
        runTest {
            val failure = IllegalStateException("discovery unavailable")
            var released = 0
            val source =
                flow<Int> { throw failure }.withDiscoveryLease {
                    val release: () -> Unit = { released++ }
                    release
                }
            assertSame(failure, runCatching { source.toList() }.exceptionOrNull())
            assertEquals(1, released)
        }

    @Test
    fun `platforms that manage multicast do not require a lease`() =
        runTest {
            assertEquals(listOf(1), flowOf(1).withDiscoveryLease { null }.toList())
        }
}
