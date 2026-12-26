package com.yugahashimoto.andcode.feature.androidcontrol.privileged

/**
 * Pure-JVM policy and result parsing for Termux RunCommand delegation:
 * - working directory allowlist validation (`/data/data/com.termux/files/home` and `/storage/emulated/0`)
 * - token-level heuristic detecting `su` / `sudo` / `tsu` inside Termux commands
 * - Termux `PendingIntent` result bundle parsing and 64 KiB truncation
 */
object TermuxPolicy {
    private val ROOT_TOKEN_PATTERN =
        Regex(
            pattern =
                """(?:^|[\s;|&(`'"=/\\])(?:(?:[A-Za-z0-9_./-]*/)?(?:su|sudo|tsu))(?=$|[\s;|&)`'"])""",
        )

    private val ALLOW_EXTERNAL_APPS_PATTERN =
        Regex("""allow-external-apps""", RegexOption.IGNORE_CASE)

    /**
     * Returns `true` if [command] appears to invoke `su`, `sudo`, or `tsu` as a command token
     * (including simple quote/backslash obfuscation such as `s''u` or `s\u`).
     */
    fun invokesRootInTermux(command: String): Boolean =
        ROOT_TOKEN_PATTERN.containsMatchIn(command) ||
            ROOT_TOKEN_PATTERN.containsMatchIn(PrivilegedCommandPolicy.normalizeShellObfuscation(command))

    /**
     * Validates an optional `workingDirectory` for Termux execution.
     *
     * Returns the normalized working directory (defaulting to [TermuxConstantsContract.DEFAULT_TERMUX_HOME]
     * when [raw] is null or blank), or `null` when the path violates the allowlist or contains
     * traversal / control characters.
     */
    fun validateWorkingDirectory(raw: String?): String? {
        if (raw == null || raw.isBlank()) {
            return TermuxConstantsContract.DEFAULT_TERMUX_HOME
        }
        val trimmed = raw.trim()
        val hasControlChars = trimmed.any { it.code < MIN_PRINTABLE_ASCII || it == '\u007F' }
        if (hasControlChars || !trimmed.startsWith("/")) {
            return null
        }
        val segments = trimmed.split('/').filter(String::isNotEmpty)
        if (segments.any { it == ".." || it == "." }) {
            return null
        }
        val normalized = "/" + segments.joinToString("/")
        val allowed =
            isWithinAllowedRoot(normalized, TermuxConstantsContract.DEFAULT_TERMUX_HOME) ||
                isWithinAllowedRoot(normalized, TermuxConstantsContract.SHARED_STORAGE_ROOT)
        return normalized.takeIf { allowed }
    }

    private fun isWithinAllowedRoot(
        normalizedPath: String,
        allowedRoot: String,
    ): Boolean = normalizedPath == allowedRoot || normalizedPath.startsWith("$allowedRoot/")

    /**
     * Parses raw extras from Termux's `"result"` Bundle into a [TermuxRunOutcome].
     */
    fun parseResult(
        raw: TermuxRawResult,
        durationMs: Long,
        maxOutputBytes: Int = PrivilegedCommandPolicy.DEFAULT_MAX_OUTPUT_BYTES,
    ): TermuxRunOutcome {
        val errCode = raw.errCode
        if (errCode != null && errCode != TermuxConstantsContract.ERRNO_SUCCESS) {
            val message = raw.errMsg?.trim().orEmpty().ifEmpty { "Termux RunCommand failed (err=$errCode)." }
            if (ALLOW_EXTERNAL_APPS_PATTERN.containsMatchIn(message)) {
                return TermuxRunOutcome.Error(
                    errorCode = PrivilegedErrorCodes.TERMUX_EXTERNAL_DISABLED,
                    message =
                        "Termux rejected the external command because allow-external-apps is not enabled. " +
                            TermuxConstantsContract.SETUP_NOTE,
                )
            }
            return TermuxRunOutcome.Error(
                errorCode = PrivilegedErrorCodes.TERMUX_ERROR,
                message = message,
            )
        }

        val rawStdout = raw.stdout.orEmpty()
        val rawStderr = raw.stderr.orEmpty()
        val termuxTruncated =
            (raw.stdoutOriginalLength != null && raw.stdoutOriginalLength > rawStdout.length) ||
                (raw.stderrOriginalLength != null && raw.stderrOriginalLength > rawStderr.length)
        val (cappedStdout, cappedStderr, localTruncated) =
            PrivilegedCommandPolicy.truncateCombinedOutput(rawStdout, rawStderr, maxOutputBytes)

        return TermuxRunOutcome.Completed(
            PrivilegedExecResult(
                source = PrivilegedExecSource.TERMUX,
                exitCode = raw.exitCode ?: -1,
                stdout = cappedStdout,
                stderr = cappedStderr,
                timedOut = false,
                truncated = termuxTruncated || localTruncated,
                durationMs = durationMs.coerceAtLeast(0L),
            ),
        )
    }

    private const val MIN_PRINTABLE_ASCII = 0x20
}

data class TermuxRawResult(
    val stdout: String?,
    val stdoutOriginalLength: Int?,
    val stderr: String?,
    val stderrOriginalLength: Int?,
    val exitCode: Int?,
    val errCode: Int?,
    val errMsg: String?,
)
