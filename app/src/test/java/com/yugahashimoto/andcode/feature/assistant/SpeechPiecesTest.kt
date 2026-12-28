package com.yugahashimoto.andcode.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPiecesTest {
    @Test
    fun `a short answer is one piece`() {
        assertEquals(listOf("Done. It works."), speechPieces("  Done. It works.  "))
        assertTrue(speechPieces("   ").isEmpty())
    }

    @Test
    fun `a long answer is cut at sentence ends and nothing is lost`() {
        val sentence = "This sentence is about forty characters."
        val answer = List(50) { sentence }.joinToString(" ")

        val pieces = speechPieces(answer, maxChars = 200)

        assertTrue(pieces.size > 1)
        assertTrue(pieces.all { it.length <= 200 })
        assertTrue(pieces.all { it.endsWith(".") })
        assertEquals(answer.replace(" ", ""), pieces.joinToString("").replace(" ", ""))
    }

    @Test
    fun `full stops without a space split CJK text, and an overlong sentence is cut at a space`() {
        assertEquals(listOf("一文目。", "二文目。"), speechPieces("一文目。二文目。", maxChars = 5))

        val long = List(30) { "word" }.joinToString(" ")
        val pieces = speechPieces(long, maxChars = 50)
        assertTrue(pieces.all { it.length <= 50 })
        assertEquals(long, pieces.joinToString(" "))
    }

    @Test
    fun `a cut with no space never splits an emoji`() {
        val text = "ab\uD83D\uDE00cd"

        val pieces = speechPieces(text, maxChars = 3)

        assertEquals(listOf("ab", "\uD83D\uDE00c", "d"), pieces)
    }

    @Test
    fun `paragraphs stay apart within a piece`() {
        assertEquals(listOf("First.\n\nSecond."), speechPieces("First.\n\nSecond."))
    }
}
