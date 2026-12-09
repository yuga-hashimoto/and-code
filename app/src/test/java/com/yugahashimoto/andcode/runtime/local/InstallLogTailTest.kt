package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class InstallLogTailTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun logOf(text: String): File = temp.newFile("log").apply { writeText(text) }

    @Test
    fun returnsOnlyTheLastLines() {
        val file = logOf((1..500).joinToString("\n") { "line $it" } + "\n")
        val lines = InstallLogTail.read(file, maxLines = 200).lines()
        assertEquals(200, lines.size)
        assertEquals("line 301", lines.first())
        assertEquals("line 500", lines.last())
    }

    @Test
    fun shorterFileIsReturnedWhole() {
        assertEquals("a\nb\nc", InstallLogTail.read(logOf("a\nb\nc\n"), maxLines = 200))
    }

    @Test
    fun missingOrNullFileGivesEmptyText() {
        assertEquals("", InstallLogTail.read(File(temp.root, "nope.log")))
        assertEquals("", InstallLogTail.read(null))
    }

    @Test
    fun stripsAnsiEscapeCodes() {
        val raw = "\u001B[1;32mOK\u001B[0m done\n\u001B[2K\u001B[1Gnext\n"
        assertEquals("OK done\nnext", InstallLogTail.clean(raw))
    }

    @Test
    fun keepsOnlyTheLastCarriageReturnFrame() {
        val raw = "  10%\r  55%\r 100%\nfinished\r\n"
        assertEquals(" 100%\nfinished", InstallLogTail.clean(raw))
    }
}
