package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.local.KeepAliveNeed.BetweenTurns
import com.yugahashimoto.andcode.runtime.local.KeepAliveNeed.None
import com.yugahashimoto.andcode.runtime.local.KeepAliveNeed.Turn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class KeepAliveNeedsTest {
    private fun needs(vararg inputs: KeepAliveInputs) = runBlocking { flowOf(*inputs).keepAliveNeeds().toList() }

    private fun at(
        busy: Boolean,
        keep: Boolean,
        stops: Int = 0,
        open: Boolean = false,
        usable: Boolean = true,
    ) = KeepAliveInputs(busy, keep, stops, open, usable)

    @Test
    fun `without keeping, the hold lasts as long as a turn`() {
        assertEquals(listOf(None, Turn, None), needs(at(false, false), at(true, false), at(false, false)))
    }

    @Test
    fun `with keeping on, the hold a turn took stays after it ends until keeping is turned off`() {
        assertEquals(
            listOf(None, Turn, BetweenTurns, None),
            needs(at(false, true), at(true, true), at(false, true), at(false, false)),
        )
    }

    @Test
    fun `turning keeping on before any turn takes no hold`() {
        assertEquals(listOf(None, None), needs(at(false, false), at(false, true)))
    }

    @Test
    fun `stop drops the kept hold, and only a new turn takes it again`() {
        assertEquals(
            listOf(Turn, BetweenTurns, None, None, None, Turn, BetweenTurns),
            needs(
                at(true, true),
                at(false, true),
                at(false, true, stops = 1),
                at(false, false, stops = 1),
                at(false, true, stops = 1),
                at(true, true, stops = 1),
                at(false, true, stops = 1),
            ),
        )
    }

    @Test
    fun `with keeping on, opening the app takes the hold until stop, and opening it again takes it back`() {
        assertEquals(
            listOf(None, BetweenTurns, BetweenTurns, None, None, BetweenTurns),
            needs(
                at(false, true),
                at(false, true, open = true),
                at(false, true, open = false),
                at(false, true, stops = 1, open = false),
                at(false, true, stops = 1, open = false),
                at(false, true, stops = 1, open = true),
            ),
        )
    }

    @Test
    fun `nothing is kept for a runtime that is not usable`() {
        assertEquals(
            listOf(None, Turn, None, BetweenTurns),
            needs(
                at(false, true, open = true, usable = false),
                at(true, true, open = true),
                at(false, true, open = true, usable = false),
                at(false, true, open = true),
            ),
        )
    }

    @Test
    fun `opening the app takes no hold with keeping off`() {
        assertEquals(listOf(None, None), needs(at(false, false, open = true), at(false, false, open = false)))
    }

    @Test
    fun `stop pressed during a turn gives that turn no hold back when it ends`() {
        assertEquals(
            listOf(Turn, None, None, Turn),
            needs(at(true, true), at(true, true, stops = 1), at(false, true, stops = 1), at(true, true, stops = 1)),
        )
    }
}
