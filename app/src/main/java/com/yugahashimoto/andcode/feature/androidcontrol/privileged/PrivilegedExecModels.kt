package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import org.json.JSONObject

/**
 * Execution policy for privileged host tools (`rootExecMode` and `termuxExecMode`):
 * - [DISABLED]: completely blocked (default).
 * - [ASK]: always prompt in AndCode before execution (never bypassed by `autoAcceptPermissions`).
 * - [SESSION]: prompt once per app process session, then allow subsequent non-destructive calls
 *   until the app restarts or the user changes the setting.
 * - [ALWAYS]: allow non-destructive calls without AndCode's confirmation dialog.
 *
 * Destructive root commands (including `su`/`sudo`/`tsu` inside Termux) ALWAYS require explicit
 * per-call confirmation in AndCode even when [SESSION] or [ALWAYS] is selected.
 */
enum class PrivilegedExecMode(val wire: String) {
    DISABLED("disabled"),
    ASK("ask"),
    SESSION("session"),
    ALWAYS("always"),
    ;

    companion object {
        val allWireValues: List<String> = entries.map { it.wire }

        fun fromWire(value: String?): PrivilegedExecMode =
            when (value?.trim()?.lowercase()) {
                ASK.wire -> ASK
                SESSION.wire -> SESSION
                ALWAYS.wire -> ALWAYS
                else -> DISABLED
            }
    }
}

enum class PrivilegedExecSource(val wire: String) {
    SU("su"),
    TERMUX("termux"),
}

data class PrivilegedExecResult(
    val source: PrivilegedExecSource,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
    val durationMs: Long,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("source", source.wire)
            .put("exitCode", exitCode)
            .put("stdout", stdout)
            .put("stderr", stderr)
            .put("timedOut", timedOut)
            .put("truncated", truncated)
            .put("durationMs", durationMs)
}

data class PrivilegedExecError(
    val errorCode: String,
    val message: String,
    val partialResult: PrivilegedExecResult? = null,
)

sealed interface PrivilegedExecOutcome {
    data class Success(
        val result: PrivilegedExecResult,
    ) : PrivilegedExecOutcome

    data class Failure(
        val error: PrivilegedExecError,
    ) : PrivilegedExecOutcome
}

data class SuBinaryStatus(
    val path: String,
    val exists: Boolean,
    val executable: Boolean,
)

object PrivilegedErrorCodes {
    const val ROOT_DISABLED = "ROOT_DISABLED"
    const val ROOT_DENIED = "ROOT_DENIED"
    const val POLICY_DENIED = "POLICY_DENIED"
    const val TIMEOUT = "TIMEOUT"
    const val EXEC_FAILED = "EXEC_FAILED"
    const val TERMUX_DISABLED = "TERMUX_DISABLED"
    const val TERMUX_DENIED = "TERMUX_DENIED"
    const val TERMUX_NOT_INSTALLED = "TERMUX_NOT_INSTALLED"
    const val TERMUX_EXTERNAL_DISABLED = "TERMUX_EXTERNAL_DISABLED"
    const val TERMUX_PERMISSION_DENIED = "TERMUX_PERMISSION_DENIED"
    const val TERMUX_ERROR = "TERMUX_ERROR"
}
