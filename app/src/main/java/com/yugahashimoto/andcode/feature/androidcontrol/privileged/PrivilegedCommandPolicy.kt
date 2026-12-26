package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import java.nio.charset.StandardCharsets

/**
 * Static safety checks, denial heuristics, and output truncation helpers shared by native root
 * execution and (in Stage 2) Termux delegation.
 */
object PrivilegedCommandPolicy {
    const val DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024

    private data class CatastrophicRule(
        val reason: String,
        val regex: Regex,
    )

    private val CATASTROPHIC_RULES: List<CatastrophicRule> =
        listOf(
            CatastrophicRule(
                reason = "recursive force-delete of root filesystem (rm -rf /)",
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?rm\s+""" +
                                """(?:(?:-[A-Za-z]*[rR][A-Za-z]*f[A-Za-z]*|-[A-Za-z]*f[A-Za-z]*[rR][A-Za-z]*|""" +
                                """--recursive|--force|--no-preserve-root|-r|-R|-f)\s+)+""" +
                                """(?:--\s+)?/(?:\*+)?(?=$|[\s;|&)`'"])""",
                    ),
            ),
            CatastrophicRule(
                reason = "filesystem formatting command (mkfs/mke2fs)",
                regex = Regex("""(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:mkfs(?:\.[A-Za-z0-9_+-]+)?|mke2fs)(?=$|[\s;|&)`'"])"""),
            ),
            CatastrophicRule(
                reason = "raw block-device write via dd",
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?dd\b[^\n;|&]*\bof=/dev/""" +
                                """(?:block/|sd[a-z]|mmcblk|nvme|vd[a-z]|hd[a-z]|dm-|loop|mtd|zram|by-name/)""",
                        option = RegexOption.IGNORE_CASE,
                    ),
            ),
            CatastrophicRule(
                reason = "direct shell redirection to a block device",
                regex =
                    Regex(
                        pattern = """>\s*/dev/(?:block/|sd[a-z]|mmcblk|nvme|vd[a-z]|hd[a-z]|dm-|loop|mtd|zram|by-name/)""",
                        option = RegexOption.IGNORE_CASE,
                    ),
            ),
            CatastrophicRule(
                reason = "device power/reboot control command",
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:reboot|poweroff|shutdown|halt)(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?svc\s+power\s+(?:reboot|shutdown)(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?setprop\s+sys\.powerctl\b""",
                    ),
            ),
            CatastrophicRule(
                reason = "disabling SELinux enforcement (setenforce 0)",
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?setenforce\s+(?:0|permissive)(?=$|[\s;|&)`'"])""" +
                                """|\becho\s+['"]?0['"]?\s*>\s*/sys/fs/selinux/enforce(?=$|[\s;|&)`'"])""",
                        option = RegexOption.IGNORE_CASE,
                    ),
            ),
        )

    private val SU_DENIED_STDERR_PATTERN =
        Regex(
            pattern =
                """permission denied|access denied|root.*denied|su:.*denied|""" +
                    """not allowed|operation not permitted|request denied|refused""",
            option = RegexOption.IGNORE_CASE,
        )

    // KernelSU / ReSukiSU hides /system/bin/su from ungranted or denied UIDs, causing execve to
    // fail with ENOENT (error=2) rather than EACCES (error=13).
    private val SU_LAUNCH_DENIED_PATTERN =
        Regex(
            pattern = """error=2\b|no such file or directory|error=13\b|permission denied|eacces|enoent""",
            option = RegexOption.IGNORE_CASE,
        )

    /**
     * Returns a human-readable refusal reason if [command] matches a hard-blocked catastrophic
     * pattern, or `null` if it passes static screening.
     */
    fun findCatastrophicPattern(command: String): String? {
        if (command.isBlank()) return "command must not be blank"
        val normalized = command.replace('\r', '\n')
        return CATASTROPHIC_RULES.firstOrNull { it.regex.containsMatchIn(normalized) }?.reason
    }

    /**
     * Heuristic for distinguishing a root-manager refusal (e.g. ReSukiSU "Deny") from a normal
     * non-zero exit code returned by a command that ran as root.
     */
    fun isSuPermissionDenied(
        exitCode: Int,
        stdout: String,
        stderr: String,
    ): Boolean {
        if (exitCode == 0) return false
        if (exitCode == EXIT_CODE_EACCES) return true
        if (stdout.isNotBlank()) return false
        return SU_DENIED_STDERR_PATTERN.containsMatchIn(stderr)
    }

    /**
     * Returns `true` when launching `/system/bin/su` fails with `ENOENT` (`error=2`, KernelSU /
     * ReSukiSU hiding `su` from denied UIDs) or `EACCES` (`error=13`).
     */
    fun isSuLaunchDenied(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        return SU_LAUNCH_DENIED_PATTERN.containsMatchIn(message)
    }

    /**
     * Truncates combined UTF-8 byte length of [stdout] and [stderr] to at most [maxBytes].
     *
     * Allocates budget to [stdout] first and uses the remaining bytes for [stderr]. Returns
     * `(stdout, stderr, truncated)`.
     */
    fun truncateCombinedOutput(
        stdout: String,
        stderr: String,
        maxBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    ): Triple<String, String, Boolean> {
        val limit = maxBytes.coerceAtLeast(0)
        val stdoutBytes = stdout.toByteArray(StandardCharsets.UTF_8)
        val stderrBytes = stderr.toByteArray(StandardCharsets.UTF_8)
        if (stdoutBytes.size + stderrBytes.size <= limit) {
            return Triple(stdout, stderr, false)
        }
        val cappedStdout = truncateUtf8Bytes(stdoutBytes, limit)
        val remaining = (limit - cappedStdout.toByteArray(StandardCharsets.UTF_8).size).coerceAtLeast(0)
        val cappedStderr = truncateUtf8Bytes(stderrBytes, remaining)
        return Triple(cappedStdout, cappedStderr, true)
    }

    /** Trims a UTF-8 byte array to at most [maxBytes] without splitting a multi-byte sequence. */
    fun truncateUtf8Bytes(
        bytes: ByteArray,
        maxBytes: Int,
    ): String {
        if (maxBytes <= 0 || bytes.isEmpty()) return ""
        if (bytes.size <= maxBytes) return String(bytes, StandardCharsets.UTF_8)
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and UTF8_CONT_MASK) == UTF8_CONT_VALUE) {
            end--
        }
        return String(bytes, 0, end, StandardCharsets.UTF_8)
    }

    private const val EXIT_CODE_EACCES = 13
    private const val UTF8_CONT_MASK = 0xC0
    private const val UTF8_CONT_VALUE = 0x80
}
