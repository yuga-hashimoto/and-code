package com.yugahashimoto.andcode.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakableTextTest {
    @Test
    fun `emphasis and inline code markers are dropped`() {
        assertEquals("4 bildirim, hepsi yazarın cevabı", speakableText("**4 bildirim**, hepsi *yazarın* cevabı"))
        assertEquals("Run npm test in __tests__ first", speakableText("Run `npm test` in `__tests__` first"))
        assertEquals("snake_case_name stays", speakableText("snake_case_name stays"))
        assertEquals("gone", speakableText("~~gone~~"))
    }

    @Test
    fun `fenced code is not read`() {
        val reply = "Run this:\n\n```bash\necho hi\n```\n\nThen check the output."
        assertEquals("Run this:\n\nThen check the output.", speakableText(reply))
        assertEquals("", speakableText("```kotlin\nfun main() {}\n```"))
        assertEquals("Before", speakableText("Before\n~~~~\nnot closed by ```\n~~~~"))
    }

    @Test
    fun `headings and list items end as sentences`() {
        assertEquals("Summary.\nFirst point.\nSecond point!", speakableText("## Summary\n- First point\n2. Second point!"))
        assertEquals("Done.", speakableText("- [x] Done"))
        assertEquals("Quoted words", speakableText("> > Quoted words"))
    }

    @Test
    fun `links are read as their labels and addresses are left out`() {
        assertEquals("See the release notes.", speakableText("See [the release notes](https://example.com/r)."))
        assertEquals("Open now", speakableText("Open https://example.com/x now"))
        assertEquals("A logo", speakableText("A ![logo](a.png)"))
    }

    @Test
    fun `tables are read row by row and rules are skipped`() {
        val table = "| Name | Value |\n|---|:--:|\n| a | 1 |\n\n---\n\nEnd"
        assertEquals("Name, Value.\na, 1.\n\nEnd", speakableText(table))
    }

    @Test
    fun `markup around inline code is dropped too`() {
        assertEquals("Run npm test", speakableText("**Run `npm test`**"))
        assertEquals("README.md", speakableText("[`README.md`](README.md)"))
    }

    @Test
    fun `a table without outer pipes is read row by row`() {
        assertEquals("Name, Value.\na, 1.", speakableText("Name | Value\n--- | ---\na | 1"))
        assertEquals("x | y is a pipe", speakableText("x | y is a pipe"))
    }

    @Test
    fun `placeholders and type names in angle brackets are read, tags are not`() {
        assertEquals("Replace <project-name> before continuing", speakableText("Replace <project-name> before continuing"))
        assertEquals("Use List<T>", speakableText("Use List<T>"))
        assertEquals("a b", speakableText("a<br>b"))
    }
}
