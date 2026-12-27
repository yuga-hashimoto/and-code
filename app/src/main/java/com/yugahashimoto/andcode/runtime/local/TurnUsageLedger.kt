package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpPromptUsage
import com.yugahashimoto.andcode.core.api.OpenCodeCacheTokens
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File

/** What one finished assistant turn used, as the agent reported it when the turn ended. */
@Serializable
internal data class RecordedTurnUsage(
    val time: Long,
    /** `provider/model`, or null when the turn named none. */
    val model: String? = null,
    val tokens: OpenCodeSessionTokens = OpenCodeSessionTokens(),
)

@Serializable
private data class RecordedTurns(
    val turns: Map<String, RecordedTurnUsage> = emptyMap(),
)

/**
 * One small file per chat with the usage of each turn, by the reply's message ID, kept apart from the
 * transcript: a history replay brings back replies without their counts, and a compaction drops the old
 * turns from the transcript altogether, but the use they made happened all the same (#967, #922).
 */
internal class TurnUsageLedger(private val directory: File) {
    @Synchronized
    fun record(
        session: String,
        message: String,
        usage: RecordedTurnUsage,
    ) {
        // An unreadable ledger must neither end the turn nor be overwritten.
        runCatching {
            val file = file(session)
            val recorded = read(file)
            directory.mkdirs()
            val temporary = File(directory, "${file.name}.tmp")
            temporary.writeText(defaultCodexJson.encodeToString(RecordedTurns(recorded.turns + (message to usage))))
            if (!temporary.renameTo(file)) temporary.delete()
        }
    }

    /** The recorded turns by reply message ID; empty when none were recorded or the file is unreadable. */
    @Synchronized
    fun read(session: String): Map<String, RecordedTurnUsage> = runCatching { read(file(session)).turns }.getOrDefault(emptyMap())

    @Synchronized
    fun remove(session: String) {
        runCatching { file(session).delete() }
    }

    private fun read(file: File): RecordedTurns =
        if (file.exists()) defaultCodexJson.decodeFromString<RecordedTurns>(file.readText()) else RecordedTurns()

    private fun file(session: String): File {
        require(session.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
        return File(directory, "$session.json")
    }
}

/**
 * The turn's use in separate buckets, as OpenCode keeps them in its own messages. When the parts add up to more
 * than the reported total, the agent counted the cached input inside the input (and the reasoning inside the
 * output), so those are taken out rather than counted twice.
 */
internal fun AcpPromptUsage.toSessionTokens(): OpenCodeSessionTokens {
    val cached = cachedReadTokens + cachedWriteTokens
    val exceeds = { input: Long, output: Long -> totalTokens > 0 && input + output + thoughtTokens + cached > totalTokens }
    val input = if (exceeds(inputTokens, outputTokens)) (inputTokens - cached).coerceAtLeast(0) else inputTokens
    val output = if (exceeds(input, outputTokens)) (outputTokens - thoughtTokens).coerceAtLeast(0) else outputTokens
    return OpenCodeSessionTokens(
        input = input,
        output = output,
        reasoning = thoughtTokens,
        cache = if (cached > 0) OpenCodeCacheTokens(read = cachedReadTokens, write = cachedWriteTokens) else null,
    )
}
