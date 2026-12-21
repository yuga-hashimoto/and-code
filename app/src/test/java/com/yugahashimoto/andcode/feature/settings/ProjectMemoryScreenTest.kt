package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.feature.chat.FreeAssistMemory
import com.yugahashimoto.andcode.feature.chat.MemoryTask
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectMemoryScreenTest {
    @Test
    fun `linesOf trims and drops blank lines`() {
        assertEquals(listOf("a", "b"), linesOf(" a \n\n  \nb\n"))
    }

    @Test
    fun `form keeps tasks and replaces the edited fields`() {
        val base = FreeAssistMemory(summary = "old", tasks = listOf(MemoryTask("t")))
        val result = memoryFromForm(base, " now ", " sum ", "x\ny", "d")
        assertEquals("now", result.currentTask)
        assertEquals("sum", result.summary)
        assertEquals(listOf("x", "y"), result.nextSteps)
        assertEquals(listOf("d"), result.decisions)
        assertEquals(base.tasks, result.tasks)
    }
}
