package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import org.json.JSONObject
import java.io.File
import java.time.Instant

enum class PrivilegedAuditDecision(val wire: String) {
    APPROVED("approved"),
    APPROVED_SESSION("approved_session"),
    APPROVED_ALWAYS("approved_always"),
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
}

object NoOpPrivilegedAuditLogger : PrivilegedAuditLogger {
    override fun record(entry: PrivilegedAuditEntry) = Unit
}

/**
 * Append-only NDJSON audit log stored inside AndCode's private app directory
 * (e.g. `<filesDir>/audit/privileged-exec.jsonl`).
 */
class FilePrivilegedAuditLogger(
    private val file: File,
    private val maxBytes: Long = DEFAULT_MAX_LOG_BYTES,
) : PrivilegedAuditLogger {
    private val lock = Any()

    override fun record(entry: PrivilegedAuditEntry) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                if (file.isFile && file.length() > maxBytes) {
                    val backup = File(file.parentFile, "${file.name}.prev")
                    backup.delete()
                    file.renameTo(backup)
                }
                file.appendText(entry.toJsonLine() + "\n")
            }
        }
    }

    companion object {
        const val DEFAULT_RELATIVE_PATH = "audit/privileged-exec.jsonl"
        private const val DEFAULT_MAX_LOG_BYTES = 2L * 1024L * 1024L
    }
}
