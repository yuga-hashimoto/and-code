package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeSessionLogTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a new run moves the last one aside and keeps only one earlier run`() {
        val log = RuntimeSessionLog(temporaryFolder.newFolder())

        log.startRun(listOf("AndCode 1"))
        log.append("first run")
        log.startRun(listOf("AndCode 2"))
        log.append("second run")
        log.startRun(listOf("AndCode 3"))
        log.append("third run")

        val previous = log.previousFile.readText()
        assertTrue(previous.contains("second run"))
        assertFalse(previous.contains("first run"))
        val current = log.currentFile.readText()
        assertTrue(current.contains("AndCode 3"))
        assertTrue(current.contains("third run"))
        assertFalse(current.contains("second run"))
    }

    @Test
    fun `read gives the previous run first, each under its heading`() {
        val log = RuntimeSessionLog(temporaryFolder.newFolder())
        assertEquals("", log.read())

        log.startRun(emptyList())
        log.append("before the crash")
        log.startRun(emptyList())
        log.append("after the restart")

        val text = log.read()
        val previousAt = text.indexOf(RuntimeSessionLog.PREVIOUS_HEADING)
        val currentAt = text.indexOf(RuntimeSessionLog.CURRENT_HEADING)
        assertTrue(previousAt in 0 until currentAt)
        assertTrue(text.indexOf("before the crash") in previousAt until currentAt)
        assertTrue(text.indexOf("after the restart") > currentAt)
    }

    @Test
    fun `past its cap the log drops the oldest entries but keeps the header`() {
        val log = RuntimeSessionLog(temporaryFolder.newFolder(), maxBytes = 2_000)

        val run = log.startRun(listOf("AndCode 9", "Android 17"))
        log.appendHeader(run, "OpenCode 1.19.6")
        repeat(200) { log.append("entry $it") }

        val lines = log.currentFile.readLines()
        assertTrue(log.currentFile.length() <= 2_000)
        assertTrue(lines[0].endsWith(RuntimeSessionLog.RUN_STARTED))
        assertTrue(lines[1].endsWith("AndCode 9"))
        assertTrue(lines[2].endsWith("Android 17"))
        assertTrue(lines[3].endsWith("OpenCode 1.19.6"))
        assertTrue(lines.any { it.endsWith(RuntimeSessionLog.ENTRIES_DROPPED) })
        assertTrue(lines.last().endsWith("entry 199"))
        assertFalse(lines.any { it.endsWith("entry 0") })
    }

    @Test
    fun `a late entry from the run before goes to that run and older ones are dropped`() {
        val log = RuntimeSessionLog(temporaryFolder.newFolder())

        val first = log.startRun(emptyList())
        val second = log.startRun(emptyList())
        log.append("process ended, exit code 137", first)
        log.startRun(emptyList())
        log.append("too late", first)
        log.append("second run's exit", second)

        val previous = log.previousFile.readText()
        assertTrue(previous.contains("second run's exit"))
        assertFalse(previous.contains("exit code 137"))
        assertFalse(log.read().contains("too late"))
    }

    @Test
    fun `a header line after the first entry is an ordinary entry`() {
        val log = RuntimeSessionLog(temporaryFolder.newFolder(), maxBytes = 1_000)

        val run = log.startRun(emptyList())
        log.append("busy")
        log.appendHeader(run, "OpenCode late")
        repeat(100) { log.append("entry $it") }

        assertFalse(log.currentFile.readText().contains("OpenCode late"))
    }

    @Test
    fun `keys in a message are redacted before it is written`() {
        val line = runLogLine("401 invalid key sk-ant-abcdefghijklmnop for request")
        assertFalse(line.contains("abcdefghijklmnop"))
        assertTrue(line.contains("sk-ant-<redacted>"))
    }

    @Test
    fun `an entry stays on one line and long messages are cut short`() {
        assertEquals("429 Too Many Requests retry later", runLogLine("429 Too Many\n  Requests\tretry later"))
        val long = runLogLine("x".repeat(1_000))
        assertEquals(RuntimeSessionLog.MAX_ENTRY_CHARS + 1, long.length)
        assertTrue(long.endsWith("…"))
    }
}
