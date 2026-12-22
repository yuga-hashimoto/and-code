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
