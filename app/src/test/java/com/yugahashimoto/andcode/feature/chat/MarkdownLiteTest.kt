package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.text.style.BaselineShift
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownLiteTest {
    @Test
    fun `display math separates a paragraph from a following table`() {
        val blocks = MarkdownLite.parse("MDP\n\\[\nM=(S,A,P,R,\\gamma)\n\\]\n| symbol | meaning |\n| --- | --- |\n| γ | discount |")
        assertTrue(blocks.first() is MarkdownBlock.Paragraph)
        assertEquals("M=(S,A,P,R,γ)", (blocks[1] as MarkdownBlock.DisplayMath).formula.text)
        assertTrue(blocks[2] is MarkdownBlock.Table)
    }

    @Test
    fun `return formula preserves script ranges and ellipsis`() {
        val source = "\\[\nG_t=R_{t+1}+\\gamma R_{t+2}+\\gamma^2R_{t+3}+\\cdots\n\\]"
        val math = (MarkdownLite.parse(source).single() as MarkdownBlock.DisplayMath).formula
        assertEquals("Gt=Rt+1+γ Rt+2+γ2Rt+3+⋯", math.text)
        assertEquals(listOf("t", "t+1", "t+2", "2", "t+3"), math.spanStyles.map { math.text.substring(it.start, it.end) })
        math.spanStyles.forEachIndexed { index, range ->
            assertEquals(if (index == 3) BaselineShift.Superscript else BaselineShift.Subscript, range.item.baselineShift)
        }
    }

    @Test
    fun `oversized math uses the bounded paragraph path without losing the full message`() {
        val body = "x".repeat(MAX_CHAT_DISPLAY_CHARS - 2) + "_1"
        assertTrue(MarkdownLite.parse("\\[\n$body\n\\]").single() is MarkdownBlock.DisplayMath)
        val source = "\\[\n${body}x\n\\]"
        val paragraph = MarkdownLite.parse(source).single() as MarkdownBlock.Paragraph
        val text = paragraph.inlines.single().text
        assertEquals(source, text)
        assertTrue(boundTextForDisplay(text).shortened)
    }

    @Test
    fun `verbatim math fallback counts whitespace delimiters and line breaks against the display limit`() {
        for (source in listOf("$$ \\frac{a}{ $$", "\\[\n\\frac{a}{b}\n\\]")) {
            val exact = source.padEnd(MAX_CHAT_DISPLAY_CHARS)
            assertEquals(exact, (MarkdownLite.parse(exact).single() as MarkdownBlock.ComplexMath).source)
            val tooLong = " $exact"
            val paragraph = MarkdownLite.parse(tooLong).single() as MarkdownBlock.Paragraph
            assertEquals(tooLong, paragraph.inlines.single().text)
            assertTrue(boundTextForDisplay(tooLong).shortened)
        }
        val padded = "$$" + " ".repeat(MAX_CHAT_DISPLAY_CHARS) + "\\frac{a}{b}$$"
        assertTrue(MarkdownLite.parse(padded).single() is MarkdownBlock.Paragraph)
    }

    @Test
    fun `escaped brackets shell and prices remain literal`() {
        for (source in listOf(
            """\[a-z\]""",
            """\[0-9\]""",
            """\[src/main\]""",
            "$$ echo $$",
            "echo $$",
            "Cost $5 and $10",
            "$$\nhello-world\n$$",
            "\\$5 and \\$10",
            "\\$$ x_i^2 \\$$",
            "\\\\[x^2\\\\]",
            "\\(x_i^2\\)",
            "\$x_i^2\$",
            "see $$ x_i^2 $$",
            "\\[x_i^2\\] here",
            "$$ x^2 $$ and $$ y^3 $$",
        )) {
            assertEquals(MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(source))), MarkdownLite.parse(source).single())
        }
    }

    @Test
    fun `single line displays prefer native math and preserve exact complex source`() {
        for ((open, close) in listOf("$$" to "$$", "\\[" to "\\]")) {
            val simple = MarkdownLite.parse("${open}x^2$close").single() as MarkdownBlock.DisplayMath
            assertEquals("x2", simple.formula.text)
            val tex = "\\frac{a}{b}"
            val source = "  $open $tex $close  "
            assertEquals(MarkdownBlock.ComplexMath(tex, source), MarkdownLite.parse(source).single())
            for (body in listOf("x+y", "1 + 2", "1/2", "x < y")) {
                val expression = "$open$body$close"
                assertEquals(MarkdownBlock.ComplexMath(body, expression), MarkdownLite.parse(expression).single())
            }
        }
    }

    @Test
    fun `multiline matrix preserves CRLF and stops before the following block`() {
        val tex = "\\begin{pmatrix}\r\n1 & 2 \\\\\r\n3 & 4\r\n\\end{pmatrix}"
        val source = "  \\[\r\n$tex\r\n  \\]\r"
        val blocks = MarkdownLite.parse("Before\n$source\n$$ x^2 $$\n# After")
        assertTrue(blocks[0] is MarkdownBlock.Paragraph)
        assertEquals(MarkdownBlock.ComplexMath(tex, source), blocks[1])
        assertTrue(blocks[2] is MarkdownBlock.DisplayMath)
        assertTrue(blocks[3] is MarkdownBlock.Heading)
    }

    @Test
    fun `code spans and fences protect math and leave the next display alone`() {
        val display = "$$\n\\frac{1}{2}\n$$"
        val code = "`\\[x_i^2\\]`\n`sample\n$display\nend`"
        val blocks = MarkdownLite.parse("$code\n```tex\n$display\n```\n$display")
        val paragraph = blocks[0] as MarkdownBlock.Paragraph
        val spans = paragraph.inlines.filterIsInstance<MarkdownInline.Code>()
        assertEquals(listOf("\\[x_i^2\\]", "sample\n$display\nend"), spans.map { it.text })
        assertEquals(MarkdownBlock.CodeBlock(display, "tex"), blocks[1])
        assertEquals(MarkdownBlock.ComplexMath("\\frac{1}{2}", display), blocks[2])
    }

    @Test
    fun `an unmatched backtick cannot hide a display before the next paragraph or block`() {
        val prefix = "See `sample\n\\[\nx^2\n\\]"
        val endings = listOf("", "\n\nend`", "\n```\nend`\n```", "\n# end`", "\n| end` | b |\n| --- | --- |")
        for (ending in endings) {
            val blocks = MarkdownLite.parse(prefix + ending)
            assertEquals("x2", blocks.filterIsInstance<MarkdownBlock.DisplayMath>().single().formula.text)
        }
        val closed = MarkdownLite.parse("$prefix\nend`").single() as MarkdownBlock.Paragraph
        assertEquals("sample\n\\[\nx^2\n\\]\nend", closed.inlines.filterIsInstance<MarkdownInline.Code>().single().text)
    }

    @Test
    fun `complex math waits for the whole block and does not eat adjacent Markdown`() {
        for (source in listOf("$$\n\\frac{a}{b}\n$$", "\\[\\sqrt{x}\\]")) {
            for (end in 1 until source.length) {
                assertTrue(MarkdownLite.parse(source.take(end)).single() is MarkdownBlock.Paragraph)
            }
            assertTrue(MarkdownLite.parse(source).single() is MarkdownBlock.ComplexMath)
        }
        val blocks = MarkdownLite.parse("\\[\n\\frac{a}{b}\n```\n\\]\n```\n\\[\nx_i^2\n\\]")
        assertTrue(blocks[0] is MarkdownBlock.Paragraph)
        assertTrue(blocks[1] is MarkdownBlock.CodeBlock)
        assertEquals(MarkdownBlock.ComplexMath("x_i^2", "\\[\nx_i^2\n\\]"), blocks[2])
    }

    @Test
    fun `expressions beyond the native subset keep the whole source for fallback`() {
        for (body in listOf("""\frac{a}{b}""", "x_{2", "x_i^2", "x^{a_b}", """\gamma+\unknown""", "x^2!")) {
            val source = "\\[\n$body\n\\]"
            assertEquals(MarkdownBlock.ComplexMath(body, source), MarkdownLite.parse(source).single())
        }
    }

    @Test
    fun `a closing dollar delimiter cannot pair with the next opening delimiter after fallback`() {
        val prose = "where x_1 is the input"
        for (body in listOf("hello-world", "a\nb")) {
            val prefix = "$$\n$body\n$$\n$prose"
            val blocks = MarkdownLite.parse("$prefix\n$$\ny_2\n$$")
            assertEquals(2, blocks.size)
            assertEquals(MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(prefix))), blocks.first())
            assertEquals("y2", (blocks.last() as MarkdownBlock.DisplayMath).formula.text)
        }
        val blocks = MarkdownLite.parse("$$\nx_i^2\n$$\n$prose\n$$\ny_2\n$$")
        assertTrue(blocks[0] is MarkdownBlock.ComplexMath)
        assertEquals(MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(prose))), blocks[1])
        assertEquals("y2", (blocks[2] as MarkdownBlock.DisplayMath).formula.text)
    }

    @Test
    fun `fenced dollars do not change pairing and Markdown still works inside fallback`() {
        val blocks = MarkdownLite.parse("```\n$$\n```\n$$\n- x_1\n$$\nwhere x_1 is the input\n$$\ny_2\n$$\n$$\nz^3\n$$")
        assertEquals(MarkdownBlock.CodeBlock("$$"), blocks.first())
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        assertEquals(listOf("y2", "z3"), blocks.filterIsInstance<MarkdownBlock.DisplayMath>().map { it.formula.text })
    }

    @Test
    fun `unmatched dollar does not suppress independent bracket math`() {
        val blocks = MarkdownLite.parse("$$\n\n\\[\nx^2\n\\]")
        assertTrue(blocks.last() is MarkdownBlock.DisplayMath)
    }

    @Test
    fun `partial output stays plain until the closing delimiter is complete`() {
        val source = "\\[\nx_1\n\\]"
        for (end in 1 until source.length) {
            assertTrue(MarkdownLite.parse(source.take(end)).none { it is MarkdownBlock.DisplayMath })
        }
        assertTrue(MarkdownLite.parse(source).single() is MarkdownBlock.DisplayMath)
        assertTrue(MarkdownLite.parse("  $$\r\nx^2\r\n  $$").single() is MarkdownBlock.DisplayMath)
        assertEquals(MarkdownBlock.CodeBlock(source), MarkdownLite.parse("```\n$source\n```").single())
    }

    @Test
    fun `unmatched delimiters do not consume adjacent markdown`() {
        val blocks = MarkdownLite.parse("\\[\n# Heading\n- x_1\n| a | b |\n| --- | --- |\n| 1 | 2 |\n\\]")
        assertTrue(blocks[1] is MarkdownBlock.Heading)
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        assertTrue(blocks[3] is MarkdownBlock.Table)
        assertTrue(blocks.last() is MarkdownBlock.Paragraph)
        assertTrue(MarkdownLite.parse("$$\n- x_1\n$$")[1] is MarkdownBlock.BulletList)
        assertTrue(MarkdownLite.parse("$$\n> x_1\n$$")[1] is MarkdownBlock.Blockquote)
        assertTrue(MarkdownLite.parse("$$\n1. x_1\n$$")[1] is MarkdownBlock.OrderedList)
    }

    @Test
    fun `plain paragraph becomes a single paragraph block`() {
        val blocks = MarkdownLite.parse("Just plain text.")
        assertEquals(1, blocks.size)
        val paragraph = blocks.single() as MarkdownBlock.Paragraph
        assertEquals(listOf(MarkdownInline.Plain("Just plain text.")), paragraph.inlines)
    }

    @Test
    fun `fenced code block is parsed with language`() {
        val blocks =
            MarkdownLite.parse(
                """
                ```kotlin
                val x = 1
                println(x)
                ```
                """.trimIndent(),
            )
        val code = blocks.single() as MarkdownBlock.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1\nprintln(x)", code.code)
    }

    @Test
    fun `fenced code block without language`() {
        val blocks = MarkdownLite.parse("```\necho hi\n```")
        val code = blocks.single() as MarkdownBlock.CodeBlock
        assertEquals(null, code.language)
        assertEquals("echo hi", code.code)
    }

    @Test
    fun `inline code is extracted`() {
        val blocks = MarkdownLite.parse("Run `ls -la` to list files")
        val paragraph = blocks.single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Run "),
                MarkdownInline.Code("ls -la"),
                MarkdownInline.Plain(" to list files"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `bare https url becomes a link`() {
        val paragraph = MarkdownLite.parse("Open https://example.com/docs?q=1.").single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Open "),
                MarkdownInline.Link("https://example.com/docs?q=1", "https://example.com/docs?q=1"),
                MarkdownInline.Plain("."),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `bold text is extracted`() {
        val blocks = MarkdownLite.parse("This is **important** text")
        val paragraph = blocks.single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("This is "),
                MarkdownInline.Bold(listOf(MarkdownInline.Plain("important"))),
                MarkdownInline.Plain(" text"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `a bare url inside bold stays a link`() {
        val paragraph =
            MarkdownLite.parse("Open **http://localhost:4200** now")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Open "),
                MarkdownInline.Bold(
                    listOf(MarkdownInline.Link("http://localhost:4200", "http://localhost:4200")),
                ),
                MarkdownInline.Plain(" now"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `a url inside italic stays a link`() {
        val paragraph =
            MarkdownLite.parse("See *https://example.com* please")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("See "),
                MarkdownInline.Italic(
                    listOf(MarkdownInline.Link("https://example.com", "https://example.com")),
                ),
                MarkdownInline.Plain(" please"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `a url inside strikethrough stays a link`() {
        val paragraph =
            MarkdownLite.parse("~~https://example.com~~")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Strikethrough(
                    listOf(MarkdownInline.Link("https://example.com", "https://example.com")),
                ),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `emphasis keeps surrounding text while linking the url inside it`() {
        val paragraph =
            MarkdownLite.parse("**see https://example.com now**")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Bold(
                    listOf(
                        MarkdownInline.Plain("see "),
                        MarkdownInline.Link("https://example.com", "https://example.com"),
                        MarkdownInline.Plain(" now"),
                    ),
                ),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `leading PR numbers and hashtags stay in the paragraph`() {
        val text = "#710 和 #711 的检查已通过。\n#712 还在构建。\n#tag\n####### text"
        val paragraph = MarkdownLite.parse(text).single() as MarkdownBlock.Paragraph
        assertEquals(listOf(MarkdownInline.Plain(text)), paragraph.inlines)
    }

    @Test
    fun `heading markers allow tabs and empty headings`() {
        val blocks = MarkdownLite.parse("######\tTitle\n##")
        assertEquals(MarkdownBlock.Heading(6, listOf(MarkdownInline.Plain("Title"))), blocks.first())
        assertEquals(MarkdownBlock.Heading(2, listOf(MarkdownInline.Plain(""))), blocks.last())
    }

    @Test
    fun `headings at different levels are parsed`() {
        val blocks = MarkdownLite.parse("# Title\n## Subtitle\n### Detail")
        assertEquals(3, blocks.size)
        assertEquals(1, (blocks[0] as MarkdownBlock.Heading).level)
        assertEquals(2, (blocks[1] as MarkdownBlock.Heading).level)
        assertEquals(3, (blocks[2] as MarkdownBlock.Heading).level)
        assertEquals(
            listOf(MarkdownInline.Plain("Title")),
            (blocks[0] as MarkdownBlock.Heading).inlines,
        )
    }

    @Test
    fun `bullet list with dash and star markers`() {
        val blocks = MarkdownLite.parse("- first\n- second\n* third")
        val list = blocks.single() as MarkdownBlock.BulletList
        assertEquals(3, list.items.size)
        assertEquals(listOf(MarkdownInline.Plain("first")), list.items[0])
        assertEquals(listOf(MarkdownInline.Plain("second")), list.items[1])
        assertEquals(listOf(MarkdownInline.Plain("third")), list.items[2])
    }

    @Test
    fun `mixed content keeps block order`() {
        val blocks =
            MarkdownLite.parse(
                """
                # Heading
                Some paragraph text.
                - item one
                - item two
                ```
                code here
                ```
                Trailing paragraph.
                """.trimIndent(),
            )
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertTrue(blocks[1] is MarkdownBlock.Paragraph)
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        assertTrue(blocks[3] is MarkdownBlock.CodeBlock)
        assertTrue(blocks[4] is MarkdownBlock.Paragraph)
    }

    @Test
    fun `bare url with balanced parentheses is preserved`() {
        val paragraph =
            MarkdownLite.parse("See https://en.wikipedia.org/wiki/Foo_(bar) for details")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("See "),
                MarkdownInline.Link(
                    "https://en.wikipedia.org/wiki/Foo_(bar)",
                    "https://en.wikipedia.org/wiki/Foo_(bar)",
                ),
                MarkdownInline.Plain(" for details"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `bare url wrapped in parentheses trims closing paren`() {
        val paragraph =
            MarkdownLite.parse("(https://example.com)")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("("),
                MarkdownInline.Link("https://example.com", "https://example.com"),
                MarkdownInline.Plain(")"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `bare url with trailing comma is trimmed`() {
        val paragraph =
            MarkdownLite.parse("Visit https://example.com, then continue")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Visit "),
                MarkdownInline.Link("https://example.com", "https://example.com"),
                MarkdownInline.Plain(","),
                MarkdownInline.Plain(" then continue"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `markdown link is parsed`() {
        val paragraph =
            MarkdownLite.parse("See [docs](https://example.com/docs) for info")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("See "),
                MarkdownInline.Link("docs", "https://example.com/docs"),
                MarkdownInline.Plain(" for info"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `multiple bare urls are all linked`() {
        val paragraph =
            MarkdownLite.parse("Go to https://a.com and https://b.com today")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Go to "),
                MarkdownInline.Link("https://a.com", "https://a.com"),
                MarkdownInline.Plain(" and "),
                MarkdownInline.Link("https://b.com", "https://b.com"),
                MarkdownInline.Plain(" today"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `dotted numbers stay plain text`() {
        val paragraph =
            MarkdownLite.parse("versionName 1.2.2, 19.5 MB, v1.2.2")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(MarkdownInline.Plain("versionName 1.2.2, 19.5 MB, v1.2.2")),
            paragraph.inlines,
        )
    }

    @Test
    fun `markdown image is parsed`() {
        val paragraph =
            MarkdownLite.parse("Look at ![rabbit](/path/to/rabbit.png) image")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Plain("Look at "),
                MarkdownInline.Image("rabbit", "/path/to/rabbit.png"),
                MarkdownInline.Plain(" image"),
            ),
            paragraph.inlines,
        )
    }

    /**
     * Every inline alternative, with no separator between them. A scanner that loses its cursor
     * between matches either swallows the next alternative or emits a plain gap that is not in the
     * source, so this pins the exact output for adjacent matches.
     */
    @Test
    fun `adjacent inline alternatives are all recognised`() {
        val paragraph =
            MarkdownLite.parse("`code`**bold**~~strike~~![alt](image.png)[link](https://a.com)*italic*https://b.com")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Code("code"),
                MarkdownInline.Bold(listOf(MarkdownInline.Plain("bold"))),
                MarkdownInline.Strikethrough(listOf(MarkdownInline.Plain("strike"))),
                MarkdownInline.Image("alt", "image.png"),
                MarkdownInline.Link("link", "https://a.com"),
                MarkdownInline.Italic(listOf(MarkdownInline.Plain("italic"))),
                MarkdownInline.Link("https://b.com", "https://b.com"),
            ),
            paragraph.inlines,
        )
    }

    @Test
    fun `repeated adjacent matches of the same alternative are all recognised`() {
        val paragraph =
            MarkdownLite.parse("`a``b`**c****d**~~e~~~~f~~")
                .single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline.Code("a"),
                MarkdownInline.Code("b"),
                MarkdownInline.Bold(listOf(MarkdownInline.Plain("c"))),
                MarkdownInline.Bold(listOf(MarkdownInline.Plain("d"))),
                MarkdownInline.Strikethrough(listOf(MarkdownInline.Plain("e"))),
                MarkdownInline.Strikethrough(listOf(MarkdownInline.Plain("f"))),
            ),
            paragraph.inlines,
        )
    }
}
