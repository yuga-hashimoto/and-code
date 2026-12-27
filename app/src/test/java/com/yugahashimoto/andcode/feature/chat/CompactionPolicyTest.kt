package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionPolicyTest {
    @Test
    fun `the chat is nearly full from the threshold upwards`() {
        val policy = CompactionPolicy(thresholdPercent = 70)

        assertFalse(policy.isNearlyFull(used = 699, limit = 1_000))
        assertTrue(policy.isNearlyFull(used = 700, limit = 1_000))
    }

    @Test
    fun `the chat is nearly full where the runtime would compact, even below the threshold`() {
        val policy = CompactionPolicy(CompactionMode.ASK, thresholdPercent = 90)

        // 128k with a 32k answer: OpenCode compacts past 96k, three quarters of the window (#935).
        assertFalse(policy.isNearlyFull(used = 95_999, limit = 128_000, outputLimit = 32_000))
        assertTrue(policy.isNearlyFull(used = 96_000, limit = 128_000, outputLimit = 32_000))
        // With a smaller answer that point lies past the threshold, so the threshold decides.
        assertFalse(policy.isNearlyFull(used = 115_199, limit = 128_000, outputLimit = 8_000))
        assertTrue(policy.isNearlyFull(used = 115_200, limit = 128_000, outputLimit = 8_000))
    }

    @Test
    fun `an unknown output limit reserves as much as OpenCode does`() {
        val policy = CompactionPolicy(thresholdPercent = 95)

        assertFalse(policy.isNearlyFull(used = 167_999, limit = 200_000))
        assertTrue(policy.isNearlyFull(used = 168_000, limit = 200_000))
    }

    @Test
    fun `a window hardly larger than an answer goes by the threshold alone`() {
        val policy = CompactionPolicy(thresholdPercent = 90)

        assertFalse(policy.isNearlyFull(used = 10_000, limit = 48_000, outputLimit = 32_000))
        assertTrue(policy.isNearlyFull(used = 43_200, limit = 48_000, outputLimit = 32_000))
    }

    @Test
    fun `an unknown window is never full`() {
        assertFalse(CompactionPolicy().isNearlyFull(used = 5_000, limit = 0))
    }

    @Test
    fun `the default keeps compacting automatically at ninety percent`() {
        assertEquals(CompactionPolicy(CompactionMode.AUTOMATIC, 90), CompactionPolicy())
        assertEquals(CompactionMode.AUTOMATIC, CompactionMode.fromKey("unknown"))
        assertEquals(CompactionMode.ASK, CompactionMode.fromKey("ask"))
    }
}
