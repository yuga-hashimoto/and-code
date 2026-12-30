package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.security.SecretRedaction
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A short plain-text log of one local runtime run (#1051): when the runtime started and stopped,
 * the app, OpenCode, device and Android versions, the provider and model of each turn, retries,
 * errors, stalls and how the child process ended.
 *
 * It holds no prompt or reply text, and keys in error messages are redacted. It stays in app storage, so it survives a crash;
 * the next start moves it to [previousFile], so the run before that is still there to share.
 * Each file is capped at [maxBytes]: past that, the oldest entries after the header go first.
 */
class RuntimeSessionLog(
    private val directory: File,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** How many lines at the top of the current file are the run's header, kept when trimming. */
    private var headerLines = 0

    /** Whether only header lines have been written to the current run so far. */
    private var headerOpen = false

    /** Counts runs, so a late entry from an ended run goes to that run's file or nowhere. */
    private var run = 0

    val currentFile: File get() = File(directory, CURRENT_NAME)
    val previousFile: File get() = File(directory, PREVIOUS_NAME)

    /**
     * Starts a new run's log, moving the last run's out to [previousFile], and returns the run's
     * number for [append] and [appendHeader].
     */
    fun startRun(details: List<String>): Int =
        synchronized(lock) {
            run++
            runCatching {
                directory.mkdirs()
                val current = currentFile
                if (current.isFile && current.length() > 0L) {
                    previousFile.delete()
                    if (!current.renameTo(previousFile)) current.delete()
                }
                current.writeText("")
                headerLines = 0
                write(RUN_STARTED)
                details.forEach(::write)
                headerLines = 1 + details.size
                headerOpen = true
            }
            run
        }

    /**
     * Adds a line to the run's header, which trimming keeps, while nothing else has been written
     * to the run yet; after that it is an ordinary entry.
     */
    fun appendHeader(
        runNumber: Int,
        entry: String,
    ) {
        synchronized(lock) {
            if (runNumber != run || !headerOpen) return@synchronized appendLocked(runNumber, entry)
            runCatching {
                write(entry)
                headerLines++
            }
        }
    }

    /**
     * Writes an entry to the run [runNumber] (the current one when null). An entry from the run
     * before goes to [previousFile], so a child's exit that lands after the next launch stays with
     * its own run; anything older is dropped.
     */
    fun append(
        entry: String,
        runNumber: Int? = null,
    ) {
        synchronized(lock) { appendLocked(runNumber ?: run, entry) }
    }

    private fun appendLocked(
        runNumber: Int,
        entry: String,
    ) {
        runCatching {
            when (runNumber) {
                run -> {
                    headerOpen = false
                    write(entry)
                }
                run - 1 -> {
                    val previous = previousFile
                    if (previous.isFile && previous.length() < maxBytes) previous.appendText(line(entry))
                }
            }
        }
    }

    /** Both runs' entries, previous first, or an empty string when nothing was logged yet. */
    fun read(): String =
        synchronized(lock) {
            val previous = previousFile.readOrNull()
            val current = currentFile.readOrNull()
            buildString {
                if (previous != null) append(PREVIOUS_HEADING).append('\n').append(previous)
                if (current != null) {
                    if (isNotEmpty()) append('\n')
                    append(CURRENT_HEADING).append('\n').append(current)
                }
            }
        }

    private fun write(entry: String) {
        directory.mkdirs()
        val file = currentFile
        file.appendText(line(entry))
        if (file.length() > maxBytes) trim(file)
    }

    private fun trim(file: File) {
        val lines = file.readLines()
        val header = lines.take(headerLines)
        val budget = maxBytes / 2
        val kept = ArrayDeque<String>()
        var size = 0
        for (entry in lines.drop(headerLines).asReversed()) {
            val bytes = entry.toByteArray().size + 1
            if (size + bytes > budget) break
            kept.addFirst(entry)
            size += bytes
        }
        file.writeText(
            buildString {
                header.forEach { append(it).append('\n') }
                append("${timestamp(nowMillis())} $ENTRIES_DROPPED\n")
                kept.forEach { append(it).append('\n') }
            },
        )
    }

    private fun line(entry: String): String = "${timestamp(nowMillis())} ${runLogLine(entry)}\n"

    private fun File.readOrNull(): String? = takeIf(File::isFile)?.readText()?.takeIf(String::isNotBlank)

    private fun timestamp(millis: Long): String = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).format(Date(millis))

    companion object {
        const val DEFAULT_MAX_BYTES = 64 * 1024
        const val MAX_ENTRY_CHARS = 400
        const val CURRENT_NAME = "runtime-session.log"
        const val PREVIOUS_NAME = "runtime-session.previous.log"
        const val RUN_STARTED = "runtime started"
        const val ENTRIES_DROPPED = "(earlier entries dropped)"
        const val PREVIOUS_HEADING = "# Previous run"
        const val CURRENT_HEADING = "# Current run"
        private const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS Z"
    }
}

/**
 * One log line: keys and tokens redacted, whitespace folded so an entry never spans lines, and
 * long messages cut short.
 */
internal fun runLogLine(
    text: String,
    limit: Int = RuntimeSessionLog.MAX_ENTRY_CHARS,
): String {
    val flat = SecretRedaction.redact(text).replace(Regex("\\s+"), " ").trim()
    return if (flat.length > limit) flat.take(limit) + "…" else flat
}
