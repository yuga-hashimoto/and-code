package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SnapshotGrowthTest {
    @Test
    fun `a growing text snapshot adds only its new text`() {
        assertEquals(" world", snapshotGrowth(ChatPart.Text("p", "hello"), ChatPart.Text("p", "hello world")))
    }

    @Test
    fun `a growing reasoning snapshot adds only its new text`() {
        assertEquals("ing", snapshotGrowth(ChatPart.Reasoning("p", "think"), ChatPart.Reasoning("p", "thinking")))
    }

    @Test
    fun `a snapshot that repeats what deltas delivered adds nothing`() {
        assertNull(snapshotGrowth(ChatPart.Text("p", "hello"), ChatPart.Text("p", "hello")))
    }

    @Test
    fun `the first snapshot of a part adds nothing`() {
        assertNull(snapshotGrowth(null, ChatPart.Text("p", "everything so far")))
    }

    @Test
    fun `a snapshot that rewrites the text adds nothing`() {
        assertNull(snapshotGrowth(ChatPart.Text("p", "draft one"), ChatPart.Text("p", "another longer text")))
    }
}
