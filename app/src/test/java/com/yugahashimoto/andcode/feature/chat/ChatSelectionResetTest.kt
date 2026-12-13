package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatSelectionResetTest {
    @Test
    fun `starts at generation zero`() {
        assertEquals(0, ChatSelectionReset().generation)
    }

    @Test
    fun `each reset increments the generation by exactly one`() {
        val reset = ChatSelectionReset()

        reset.reset()
        assertEquals(1, reset.generation)

        reset.reset()
        assertEquals(2, reset.generation)

        reset.reset()
        assertEquals(3, reset.generation)
    }

    @Test
    fun `instances are independent`() {
        val first = ChatSelectionReset()
        val second = ChatSelectionReset()

        first.reset()
        first.reset()

        assertEquals(2, first.generation)
        assertEquals(0, second.generation)
    }

    @Test
    fun `generation is not publicly settable`() {
        assertThrows(NoSuchMethodException::class.java) {
            ChatSelectionReset::class.java.getMethod("setGeneration", Int::class.javaPrimitiveType)
        }
    }
}
