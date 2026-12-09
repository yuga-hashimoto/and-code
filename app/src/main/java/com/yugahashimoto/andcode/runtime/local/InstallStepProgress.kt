package com.yugahashimoto.andcode.runtime.local

import java.util.Locale

/**
 * A step's own progress, measured from its log rather than guessed.
 *
 * [index] is the package currently being worked on out of [total], [fraction] is how far the whole
 * step is (null when [total] is unknown, so the UI shows an indeterminate bar instead of a stuck
 * number) and [name] is the package named by the latest log line.
 */
data class PackageProgress(
    val index: Int,
    val total: Int?,
    val fraction: Float?,
    val name: String?,
)

/** Reads package counts out of apt/dpkg and apk output. */
object PackageProgressParser {
    private val NEWLY_INSTALLED = Regex("(\\d+) newly installed")
    private val UNPACKING = Regex("^Unpacking (\\S+)")
    private val SETTING_UP = Regex("^Setting up (\\S+)")
    private val APK = Regex("^\\((\\d+)/(\\d+)\\) (?:Installing|Upgrading|Purging|Reinstalling) (\\S+)")

    /** Null while the log shows no package activity yet. */
    fun parse(log: String): PackageProgress? {
        if (log.isEmpty()) return null
        val lines = InstallLogTail.clean(log, Int.MAX_VALUE).lineSequence().toList()
        return parseApk(lines) ?: parseApt(lines)
    }

    private fun parseApk(lines: List<String>): PackageProgress? {
        val match = lines.asReversed().firstNotNullOfOrNull { APK.find(it) } ?: return null
        val index = match.groupValues[1].toInt()
        val total = match.groupValues[2].toInt()
        return PackageProgress(index, total, fraction(index, total), match.groupValues[3])
    }

    private fun parseApt(lines: List<String>): PackageProgress? {
        var unpacked = 0
        var configured = 0
        var total: Int? = null
        var name: String? = null
        for (line in lines) {
            val unpack = UNPACKING.find(line)
            val setup = SETTING_UP.find(line)
            when {
                unpack != null -> {
                    unpacked++
                    name = unpack.groupValues[1]
                }
                setup != null -> {
                    configured++
                    name = setup.groupValues[1]
                }
                total == null -> total = NEWLY_INSTALLED.find(line)?.groupValues?.get(1)?.toIntOrNull()
            }
        }
        if (unpacked == 0 && configured == 0) return null
        // apt does two passes over the same packages - unpack all, then configure all - so the
        // package number stays monotonic while the bar uses both passes as its denominator.
        val index = maxOf(unpacked, configured)
        val fraction = total?.takeIf { it > 0 }?.let { ((unpacked + configured).toFloat() / (2 * it)).coerceIn(0f, 1f) }
        return PackageProgress(index, total, fraction, name)
    }

    private fun fraction(
        index: Int,
        total: Int,
    ): Float? = if (total > 0) (index.toFloat() / total).coerceIn(0f, 1f) else null
}

/** Bytes received for a download, with the current speed. [total] is null when the size is unknown. */
data class DownloadProgress(
    val done: Long,
    val total: Long?,
    val bytesPerSecond: Long,
) {
    val fraction: Float? get() = total?.takeIf { it > 0 }?.let { (done.toFloat() / it).coerceIn(0f, 1f) }

    /**
     * `12.3 MB / 85.0 MB · 1.4 MB/s`, built from localized templates so the separator and word order
     * follow the language. [withTotal] takes done, total, speed; [withoutTotal] takes done, speed.
     */
    fun format(
        withTotal: String,
        withoutTotal: String,
    ): String {
        val speed = formatBytes(bytesPerSecond)
        return if (total != null && total > 0) {
            String.format(Locale.ROOT, withTotal, formatBytes(done), formatBytes(total), speed)
        } else {
            String.format(Locale.ROOT, withoutTotal, formatBytes(done), speed)
        }
    }

    companion object {
        /** Decimal units, matching the sizes the release pages and Android's download UI show. */
        fun formatBytes(bytes: Long): String =
            when {
                bytes >= 1_000_000_000L -> String.format(Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0)
                bytes >= 1_000_000L -> String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)
                bytes >= 1_000L -> String.format(Locale.ROOT, "%.1f kB", bytes / 1_000.0)
                else -> "$bytes B"
            }
    }
}

/**
 * Turns byte counts into a speed.
 *
 * The rate is measured over windows of at least [windowMillis] rather than per read: reads arrive in
 * 64 KiB bursts, so a per-read rate swings wildly and unreadably. The clock is a parameter to keep
 * this deterministic in tests.
 */
class DownloadSpeedMeter(private val windowMillis: Long = 2_000L) {
    private var windowStartMillis = -1L
    private var windowStartBytes = 0L
    private var lastRate = 0L

    fun record(
        bytes: Long,
        nowMillis: Long,
    ): Long {
        if (windowStartMillis < 0L || bytes < windowStartBytes) {
            // First sample, or a restarted download: bytes already on disk from an earlier attempt
            // are not part of this speed.
            windowStartMillis = nowMillis
            windowStartBytes = bytes
            lastRate = 0L
            return lastRate
        }
        val elapsed = nowMillis - windowStartMillis
        if (elapsed >= windowMillis) {
            lastRate = (bytes - windowStartBytes) * 1000L / elapsed
            windowStartMillis = nowMillis
            windowStartBytes = bytes
        }
        return lastRate
    }
}
