package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the end of an installer log for display.
 *
 * apk, apt and the Claude Code package script write straight to a file the installer owns, so the
 * UI can follow along without the installer having to forward every line. Kept free of Android types
 * so it can be unit tested on the JVM.
 */
object InstallLogTail {
    const val DEFAULT_MAX_LINES = 200

    /**
     * Reading the whole file every second would be wasteful for a chatty log, and a progress line
     * that is older than this is not interesting any more. Package counting also works on this
     * window, which is far larger than any apt/apk run on a phone produces.
     */
    private const val MAX_BYTES = 1L * 1024 * 1024

    private val ANSI = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|[@-Z\\\\-_])")

    /** The cleaned last [maxLines] lines of [file], or an empty string when it is missing or unreadable. */
    fun read(
        file: File?,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): String = clean(readRaw(file), maxLines)

    /** The raw tail window of [file] with no cleaning, used for progress parsing. */
    fun readRaw(file: File?): String {
        if (file == null || !file.isFile) return ""
        return runCatching {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                val start = (length - MAX_BYTES).coerceAtLeast(0L)
                input.seek(start)
                val bytes = ByteArray((length - start).toInt())
                input.readFully(bytes)
                String(bytes, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    /**
     * Removes terminal escape codes and collapses carriage-return progress output.
     *
     * Tools that redraw one line (curl, apk, apt's progress) emit `\r` between frames. A log viewer
     * would show every frame concatenated, so only the final frame of each line is kept - which is
     * what a terminal would have displayed.
     */
    fun clean(
        raw: String,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): String {
        if (raw.isEmpty() || maxLines <= 0) return ""
        val lines =
            ANSI.replace(raw, "")
                .split('\n')
                .map { line -> line.trimEnd('\r').substringAfterLast('\r') }
        // A trailing newline leaves one empty element that is not a line.
        val withoutTrailing = if (lines.last().isEmpty()) lines.dropLast(1) else lines
        return withoutTrailing.takeLast(maxLines).joinToString("\n")
    }
}
