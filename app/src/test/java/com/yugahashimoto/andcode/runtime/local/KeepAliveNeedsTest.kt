package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveNeedsTest {
    private fun needs(vararg pairs: Pair<Boolean, Boolean>) = runBlocking { flowOf(*pairs).keepAliveNeeds().toList() }

    @Test
    fun `without keeping, the hold lasts as long as a turn`() {
        assertEquals(listOf(false, true, false), needs(false to false, true to false, false to false))
    }

    @Test
    fun `with keeping on, the hold a turn took stays after it ends until keeping is turned off`() {
        assertEquals(
            listOf(false, true, true, false),
            needs(false to true, true to true, false to true, false to false),
        )
    }

    @Test
    fun `turning keeping on before any turn takes no hold`() {
        assertEquals(listOf(false, false), needs(false to false, false to true))
    }
}
