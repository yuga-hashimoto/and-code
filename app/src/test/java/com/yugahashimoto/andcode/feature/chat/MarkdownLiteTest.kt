package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownLiteTest {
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
