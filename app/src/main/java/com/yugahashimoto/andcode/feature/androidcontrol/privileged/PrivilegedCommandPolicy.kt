package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import java.nio.charset.StandardCharsets

enum class DestructiveRootCategory {
    FILE_DELETION,
    FILE_MODIFICATION,
    OUTPUT_REDIRECTION,
    FILESYSTEM_MOUNT,
    PERMISSION_SELINUX,
    ANDROID_SYSTEM_MUTATION,
    LOW_LEVEL_CONTROL,
    DYNAMIC_EXECUTION,
}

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

    private data class DestructiveRootRule(
        val category: DestructiveRootCategory,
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

    private val DESTRUCTIVE_ROOT_RULES: List<DestructiveRootRule> =
        listOf(
            DestructiveRootRule(
                category = DestructiveRootCategory.FILE_DELETION,
                regex = Regex("""(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:rm|rmdir|unlink|shred|wipefs|truncate)(?=$|[\s;|&)`'"])"""),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.FILE_MODIFICATION,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:mv|cp|tee)(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:sed|perl)\s+-[A-Za-z]*i\b""",
                    ),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.OUTPUT_REDIRECTION,
                regex = Regex("""(?:^|[^>])>{1,2}\s*(?!&[0-9])(?!/dev/null(?=$|[\s;|&)`'"]))\S"""),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.FILESYSTEM_MOUNT,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:mount|umount|losetup|fsck|e2fsck|""" +
                                """resize2fs|tune2fs|fstrim|parted|fdisk|gdisk|sfdisk|sgdisk|dmsetup|blkdiscard)(?=$|[\s;|&)`'"])""",
                    ),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.PERMISSION_SELINUX,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:chmod|chown|chgrp|chattr|""" +
                                """setenforce|chcon|restorecon)(?=$|[\s;|&)`'"])""",
                    ),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.ANDROID_SYSTEM_MUTATION,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:setprop|resetprop|magisk|ksud)(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?pm\s+""" +
                                """(?:uninstall|clear|disable|disable-user|hide|suspend|grant|revoke)\b""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?cmd\s+package\s+(?:uninstall|clear|disable)\b""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?settings\s+(?:put|delete)\b""",
                    ),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.LOW_LEVEL_CONTROL,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?(?:dd|flash_image|fastboot|insmod|rmmod|modprobe|""" +
                                """iptables|ip6tables|nft|kill|killall|pkill|stop|start)(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?sysctl\s+-w\b""" +
                                """|(?:^|[\s;|&(`'"])(?:/[\w./-]*/)?ip\s+(?:link|addr|route)\s+(?:add|del|flush|set)\b""",
                    ),
            ),
            DestructiveRootRule(
                category = DestructiveRootCategory.DYNAMIC_EXECUTION,
                regex =
                    Regex(
                        pattern =
                            """(?:^|[\s;|&(`'"])eval(?=$|[\s;|&)`'"])""" +
                                """|(?:^|[\s;|&(`'"])base64\s+(?:-[A-Za-z]*d|--decode)\b""" +
                                """|(?:^|[\s;|&(`'"])xxd\s+-[A-Za-z]*r\b""",
                    ),
            ),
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
     * Returns the matching [DestructiveRootCategory] when a root command is destructive/mutating
     * and MUST always prompt the user for explicit per-call confirmation, even if `rootExecMode`
     * is `session` or `always`. Returns `null` for non-destructive / read-only root commands.
     */
    fun findDestructiveRootCategory(command: String): DestructiveRootCategory? {
        val normalized = command.replace('\r', '\n')
        return DESTRUCTIVE_ROOT_RULES.firstOrNull { it.regex.containsMatchIn(normalized) }?.category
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
        val end = minOf(bytes.size, maxBytes)
        return decodeUtf8TrimmingIncompleteTail(bytes, end)
    }

    /**
     * Decodes `bytes[0 until length]` as UTF-8, dropping any incomplete multi-byte character cut
     * off at the tail (e.g. when a streaming byte budget stops mid-character).
     */
    fun decodeUtf8TrimmingIncompleteTail(
        bytes: ByteArray,
        length: Int = bytes.size,
    ): String {
        val end = length.coerceIn(0, bytes.size)
        if (end == 0) return ""
        var leadIndex = end - 1
        while (leadIndex > 0 && (bytes[leadIndex].toInt() and UTF8_CONT_MASK) == UTF8_CONT_VALUE) {
            leadIndex--
        }
        val lead = bytes[leadIndex].toInt() and BYTE_MASK
        val expectedLength = utf8SequenceLength(lead)
        val actualLength = end - leadIndex
        val safeEnd = if (expectedLength > actualLength) leadIndex else end
        return String(bytes, 0, safeEnd, StandardCharsets.UTF_8)
    }

    private fun utf8SequenceLength(leadByte: Int): Int =
        when {
            leadByte < UTF8_TWO_BYTE_MIN -> 1
            leadByte and UTF8_TWO_BYTE_MASK == UTF8_TWO_BYTE_PREFIX -> 2
            leadByte and UTF8_THREE_BYTE_MASK == UTF8_THREE_BYTE_PREFIX -> 3
            leadByte and UTF8_FOUR_BYTE_MASK == UTF8_FOUR_BYTE_PREFIX -> 4
            else -> 1
        }

    private const val EXIT_CODE_EACCES = 13
    private const val BYTE_MASK = 0xFF
    private const val UTF8_CONT_MASK = 0xC0
    private const val UTF8_CONT_VALUE = 0x80
    private const val UTF8_TWO_BYTE_MIN = 0x80
    private const val UTF8_TWO_BYTE_MASK = 0xE0
    private const val UTF8_TWO_BYTE_PREFIX = 0xC0
    private const val UTF8_THREE_BYTE_MASK = 0xF0
    private const val UTF8_THREE_BYTE_PREFIX = 0xE0
    private const val UTF8_FOUR_BYTE_MASK = 0xF8
    private const val UTF8_FOUR_BYTE_PREFIX = 0xF0
}
