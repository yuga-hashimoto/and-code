package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.QuestionPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplySectionsTest {
    private val paragraph = "The quick brown fox jumps over the lazy dog. ".repeat(8).trim()

    /** Every kind of block that MarkdownLite knows, with blank lines in the places that must not be cut. */
    private val reply =
        (1..12).joinToString("\n\n") { part ->
            """
            |## Part $part
            |$paragraph
            |
            |- one
            |- two with `code`
            |
            |```kotlin
            |val first = 1
            |
            |${"val next = first + 1\n\n".repeat(20)}
            |```
            |
            |````text
            |a
            |
            |b
            |````
            |
            |  ```
            |  $$
            |
            |  c
            |  ```
            |
            |$$ x
            |
            |---
            |
            |$$
            |x < y
            |
            |z
            |$$
            |
            || a | b |
            ||---|---|
            || 1 | 2 |
            |```sh | x
            |
            |```
            |
            |> quoted
            |
            |1. first
            |2. second
            |
            |$$
            |E = mc^2
            |$$
            |
            |\[
            |\begin{pmatrix}
            |1 & 2 \\
            |3 & 4
            |\end{pmatrix}
            |\]
            |
            |$$\frac{1}{2}$$
            """.trimMargin()
        }

    private fun body(
        text: String,
        id: String = "body:p1",
        questions: List<QuestionPrompt> = emptyList(),
    ) = TimelineEntry.Body(id, "m1", ChatPart.Text("p1", text, questions))

    @Test
    fun `a short reply stays whole`() {
        assertEquals(listOf(paragraph), replySections(paragraph))
        assertEquals(listOf(""), replySections(""))
    }

    @Test
    fun `the sections of a long reply look like the whole reply`() {
        val sections = replySections(reply)

        assertTrue(sections.size > 5)
        assertEquals(MarkdownLite.parse(reply), sections.flatMap(MarkdownLite::parse))
    }

    @Test
    fun `no cut falls inside a block, wherever the text begins`() {
        for (shift in 0..MIN_SECTION_CHARS step 5) {
            val text = "a".repeat(shift) + "\n\n" + reply

            val sections = replySections(text)

            assertEquals(MarkdownLite.parse(text), sections.flatMap(MarkdownLite::parse))
            assertTrue(sections.dropLast(1).all { it.length >= MIN_SECTION_CHARS })
        }
    }

    @Test
    fun `text added at the end moves no earlier cut`() {
        val whole = replySections(reply)

        for (length in 0..reply.length step 7) {
            val soFar = replySections(reply.take(length))
            assertEquals(whole.take(soFar.size - 1), soFar.dropLast(1))
        }
    }

    @Test
    fun `an unfinished code block is not cut`() {
        val code = "```\n" + "line\n\n".repeat(500)

        assertEquals(listOf(code), replySections(code))
    }

    @Test
    fun `blank lines at the end are no section of their own`() {
        val text = paragraph.repeat(4) + "\n\n \n\n"

        assertEquals(listOf(text), replySections(text))
    }

    @Test
    fun `each section becomes a row that still knows the whole reply`() {
        val user = TimelineEntry.UserMessage("user:m0", ChatMessage(id = "m0", isUser = true, timestamp = 0L))

        val rows = ReplySections().cut(listOf(user, body(reply)))

        val sections = rows.drop(1).map { it as TimelineEntry.Body }
        assertSame(user, rows.first())
        assertEquals(replySections(reply), sections.map { it.section })
        assertEquals("body:p1", sections.first().id)
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertEquals(listOf(false) + List(sections.size - 1) { true }, sections.map { it.continued })
        assertTrue(sections.all { it.part.text == reply && it.messageId == "m1" })
    }

    @Test
    fun `a question for the user stays one row`() {
        val question = body(reply, questions = listOf(QuestionPrompt(question = "Which one?")))

        assertEquals(listOf(question), ReplySections().cut(listOf(question)))
    }

    @Test
    fun `rows of an unchanged reply keep their text while another one grows`() {
        val sections = ReplySections()
        val finished = body(reply)

        val before = sections.cut(listOf(finished, body("a", id = "body:p2")))
        val after = sections.cut(listOf(finished, body("ab", id = "body:p2")))

        before.dropLast(1).zip(after).forEach { (old, new) ->
            assertSame((old as TimelineEntry.Body).section, (new as TimelineEntry.Body).section)
        }
    }
}
