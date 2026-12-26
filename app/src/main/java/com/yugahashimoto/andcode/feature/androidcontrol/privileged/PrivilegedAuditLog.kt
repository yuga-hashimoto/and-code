package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import org.json.JSONObject
import java.io.File
import java.time.Instant

enum class PrivilegedAuditDecision(val wire: String) {
    APPROVED("approved"),
    APPROVED_SESSION("approved_session"),
    DENIED("denied"),
    REJECTED_DISABLED("rejected_disabled"),
    REJECTED_POLICY("rejected_policy"),
}

data class PrivilegedAuditEntry(
    val timestampMs: Long,
    val source: PrivilegedExecSource,
    val command: String,
    val workingDirectory: String?,
    val decision: PrivilegedAuditDecision,
    val exitCode: Int?,
    val errorCode: String?,
    val durationMs: Long,
) {
    fun toJsonLine(): String =
        JSONObject()
            .put("timestampMs", timestampMs)
            .put("timestampIso", Instant.ofEpochMilli(timestampMs).toString())
            .put("source", source.wire)
            .put("command", command)
            .put("workingDirectory", workingDirectory ?: JSONObject.NULL)
            .put("decision", decision.wire)
            .put("exitCode", exitCode ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("durationMs", durationMs)
            .toString()
}

interface PrivilegedAuditLogger {
    fun record(entry: PrivilegedAuditEntry)

    fun clear() = Unit
}

object NoOpPrivilegedAuditLogger : PrivilegedAuditLogger {
    override fun record(entry: PrivilegedAuditEntry) = Unit
}

/**
 * Bounded NDJSON audit log stored inside AndCode's private app directory
 * (e.g. `<filesDir>/audit/privileged-exec.jsonl`). Retains at most [maxEntries] recent entries
 * so the file never grows unboundedly, and can be cleared by the user from Settings.
 */
class FilePrivilegedAuditLogger(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : PrivilegedAuditLogger {
    private val lock = Any()

    override fun record(entry: PrivilegedAuditEntry) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                val existing = if (file.isFile) file.readLines().filter(String::isNotBlank) else emptyList()
                val limit = maxEntries.coerceAtLeast(1)
                val updated = (existing + entry.toJsonLine()).takeLast(limit)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(updated.joinToString("\n", postfix = "\n"))
                if (!tmp.renameTo(file)) {
                    file.writeText(updated.joinToString("\n", postfix = "\n"))
                    tmp.delete()
                }
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            runCatching {
                file.delete()
                File(file.parentFile, "${file.name}.prev").delete()
                File(file.parentFile, "${file.name}.tmp").delete()
            }
        }
    }

    companion object {
        const val DEFAULT_RELATIVE_PATH = "audit/privileged-exec.jsonl"
        const val DEFAULT_MAX_ENTRIES = 200
    }
}
