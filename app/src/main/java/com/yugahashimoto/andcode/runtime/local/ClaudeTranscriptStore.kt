package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime

/** Metadata extracted from an on-disk Claude Code transcript without parsing its full history. */
internal data class DiscoveredClaudeSession(
    val sessionId: String,
    val directory: String,
    val title: String,
    val createdMillis: Long,
    val updatedMillis: Long,
    val entrypoint: String? = null,
)

/**
 * Discovers and reads Claude Code transcripts written under `/root/.claude/projects/<encoded cwd>/`.
 *
 * Kept in one place so explicit terminal session imports and on-demand history backfills share the
 * same transcript format handling and active-session guards.
 */
internal class ClaudeTranscriptStore(
    private val claudeHomeDir: File,
    private val json: Json,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isPidAlive: (Long) -> Boolean = ::defaultIsPidAlive,
    private val recentWriteWindowMillis: Long = DEFAULT_RECENT_WRITE_WINDOW_MILLIS,
) {
    /**
     * Lists unknown, non-forgotten, non-active Claude Code sessions for [directory], or across every
     * project folder under `projects/` when [directory] is null.
     *
     * Scanning all project folders when [directory] is null is necessary because the drawer shows
     * chats from every workspace and may be opened with no project selected.
     */
    fun discover(
        directory: String?,
        knownIds: Set<String>,
        forgottenIds: Set<String>,
    ): List<DiscoveredClaudeSession> {
        val folders: List<Pair<File, String?>> =
            if (directory != null) {
                val normalizedDir = normalizeDirectory(directory)
                val folder = projectDir(normalizedDir)
                if (folder.isDirectory) listOf(folder to normalizedDir) else emptyList()
            } else {
                val projectsRoot = File(claudeHomeDir, "projects")
                projectsRoot
                    .listFiles { file -> file.isDirectory }
                    .orEmpty()
                    .map { folder -> folder to null }
            }
        if (folders.isEmpty()) return emptyList()

        val activeIds = activeSessionIds()
        val now = clock()
        val seenIds = HashSet<String>()
        return folders
            .flatMap { (projectFolder, fallbackDir) ->
                val files = projectFolder.listFiles { file -> file.isFile && file.name.endsWith(".jsonl") }.orEmpty()
                files.mapNotNull { file ->
                    val filenameId = file.nameWithoutExtension
                    if (!isSafeSessionId(filenameId) ||
                        filenameId in knownIds ||
                        filenameId in forgottenIds ||
                        filenameId in activeIds
                    ) {
                        return@mapNotNull null
                    }
                    if (isRecentlyModified(file, now)) return@mapNotNull null
                    val discovered =
                        runCatching { readMetadata(file, fallbackDir, now) }
                            .onFailure { error -> Log.w(TAG, "Could not inspect Claude transcript ${file.name}", error) }
                            .getOrNull() ?: return@mapNotNull null
                    if (discovered.sessionId in knownIds ||
                        discovered.sessionId in forgottenIds ||
                        discovered.sessionId in activeIds ||
                        !seenIds.add(discovered.sessionId)
                    ) {
                        return@mapNotNull null
                    }
                    // The chat screen's own sessions are either still recorded or were deleted before
                    // deletions were remembered; adopting them would bring every old deleted chat back.
                    if (discovered.entrypoint == CHAT_SCREEN_ENTRYPOINT) return@mapNotNull null
                    discovered
                }
            }
            .sortedBy { it.updatedMillis }
    }

    /** True when a terminal `claude` process holds [sessionId] open or wrote its transcript moments ago. */
    fun isSessionActive(
        sessionId: String,
        directory: String,
    ): Boolean {
        if (!isSafeSessionId(sessionId)) return false
        if (sessionId in activeSessionIds()) return true
        val file = transcriptFile(directory, sessionId)
        return file.isFile && isRecentlyModified(file, clock())
    }

    /**
     * Parses the main conversation chain of [sessionId]'s transcript in [directory].
     *
     * Fails soft: unreadable, corrupt, unexpected or still-active transcripts log a warning without
     * message content and return an empty list so the caller keeps an empty history with title and time.
     */
    fun parseTranscript(
        sessionId: String,
        directory: String,
        includeActive: Boolean = false,
    ): List<OpenCodeMessage> {
        if (!isSafeSessionId(sessionId)) return emptyList()
        val file = transcriptFile(directory, directorySessionId = sessionId)
        if (!file.isFile) return emptyList()
        if (!includeActive && (sessionId in activeSessionIds() || isRecentlyModified(file, clock()))) return emptyList()
        return runCatching { parseTranscriptFile(sessionId, file) }
            .onFailure { error -> Log.w(TAG, "Could not parse Claude transcript for $sessionId", error) }
            .getOrDefault(emptyList())
    }

    /** True when Claude Code has already created a transcript file for [sessionId] in [directory]. */
    fun hasTranscriptFile(
        sessionId: String,
        directory: String,
    ): Boolean = isSafeSessionId(sessionId) && transcriptFile(directory, directorySessionId = sessionId).isFile

    /**
     * The `<task-notification>` user entries of a running chat's transcript. Claude Code reports a
     * finished background subagent only there, not on its stream-json output, so the runtime reads
     * them to settle the subagent's card. Lines are matched as text first, so only those few are
     * decoded.
     */
    fun readTaskNotifications(
        sessionId: String,
        directory: String,
    ): List<JsonObject> {
        if (!isSafeSessionId(sessionId)) return emptyList()
        val file = transcriptFile(directory, directorySessionId = sessionId)
        if (!file.isFile) return emptyList()
        return runCatching {
            file.useLines { lines ->
                lines
                    .filter { TASK_NOTIFICATION_MARKER in it }
                    .mapNotNull { line -> runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() }
                    .filter { it.string("type") == "user" }
                    .toList()
            }
        }.onFailure { error -> Log.w(TAG, "Could not read task notifications for $sessionId", error) }
            .getOrDefault(emptyList())
    }

    private fun parseTranscriptFile(
        sessionId: String,
        file: File,
    ): List<OpenCodeMessage> {
        val parentByUuid = mutableMapOf<String, String?>()
        val entriesByUuid = mutableMapOf<String, JsonObject>()
        val fallbackEntries = mutableListOf<JsonObject>()
        val inlineSidechainEntries = mutableListOf<JsonObject>()
        var lastMainUuid: String? = null

        file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            lines.forEach { rawLine ->
                if (rawLine.isBlank()) return@forEach
                val root = runCatching { json.parseToJsonElement(rawLine) as? JsonObject }.getOrNull() ?: return@forEach
                val uuid = root.string("uuid")?.takeIf(String::isNotBlank)
                if (uuid != null) {
                    parentByUuid[uuid] = root.string("parentUuid")?.takeIf(String::isNotBlank)
                }
                val type = root.string("type")
                if (type != "user" && type != "assistant") return@forEach
                val isSidechain = root.boolean("isSidechain")
                if (isSidechain) {
                    val hasParentToolUse =
                        !root.string("parent_tool_use_id").isNullOrBlank() ||
                            !root.string("parentToolUseId").isNullOrBlank()
                    if (hasParentToolUse && !root.boolean("isMeta") && !root.boolean("isCompactSummary")) {
                        inlineSidechainEntries += root
                    }
                    return@forEach
                }
                if (uuid != null) {
                    entriesByUuid[uuid] = root
                    lastMainUuid = uuid
                } else {
                    fallbackEntries += root
                }
            }
        }

        val mainChain =
            if (lastMainUuid != null) {
                val reversed = mutableListOf<JsonObject>()
                val visited = hashSetOf<String>()
                var current: String? = lastMainUuid
                while (current != null && visited.add(current)) {
                    entriesByUuid[current]?.let(reversed::add)
                    current = parentByUuid[current]
                }
                reversed.asReversed()
            } else {
                fallbackEntries
            }

        val parser = ClaudeStreamJsonParser(sessionId, json)
        val agentIdByToolUseId = linkedMapOf<String, String>()
        for (entry in mainChain) {
            if (entry.boolean("isSidechain") || entry.boolean("isMeta") || entry.boolean("isCompactSummary")) {
                continue
            }
            recordToolUseResultAgentIds(entry, agentIdByToolUseId)
            val timestamp = parseIsoTimestamp(entry.string("timestamp"))
            runCatching { parser.parseTranscriptLine(entry, timestamp) }
                .onFailure { error -> Log.w(TAG, "Skipping unexpected Claude transcript entry for $sessionId", error) }
        }
        // Inline sidechain entries (older or synthetic transcripts) carry `parent_tool_use_id`
        // directly in the main JSONL; feed them after the main chain so parent tool_use ids exist.
        for (entry in inlineSidechainEntries) {
            val timestamp = parseIsoTimestamp(entry.string("timestamp"))
            runCatching { parser.parseTranscriptLine(entry, timestamp) }
                .onFailure { error -> Log.w(TAG, "Skipping unexpected Claude sidechain entry for $sessionId", error) }
        }
        // Claude Code 2.1.x writes subagent transcripts under `<sessionId>/subagents/agent-<id>.jsonl`
        // (alongside `agent-<id>.meta.json` carrying `toolUseId`). Attach them to their parent
        // Task/Agent call so reopened chats match live streaming.
        attachDiskSubagentTranscripts(
            sessionId = sessionId,
            transcriptFile = file,
            agentIdByToolUseId = agentIdByToolUseId,
            parser = parser,
        )
        return parser.finishTranscriptMessages()
    }

    private fun recordToolUseResultAgentIds(
        entry: JsonObject,
        out: MutableMap<String, String>,
    ) {
        if (entry.string("type") != "user") return
        val toolUseResult = (entry["toolUseResult"] as? JsonObject) ?: (entry["tool_use_result"] as? JsonObject) ?: return
        val agentId = toolUseResult.string("agentId")?.takeIf(::isSafeSessionId) ?: return
        val content = (entry["message"] as? JsonObject)?.get("content") as? JsonArray ?: return
        val toolUseIds =
            content.mapNotNull { element ->
                val block = element as? JsonObject ?: return@mapNotNull null
                if (block.string("type") == "tool_result") block.string("tool_use_id")?.takeIf(String::isNotBlank) else null
            }
        val onlyToolUseId = toolUseIds.singleOrNull() ?: return
        out[onlyToolUseId] = agentId
    }

    private fun attachDiskSubagentTranscripts(
        sessionId: String,
        transcriptFile: File,
        agentIdByToolUseId: Map<String, String>,
        parser: ClaudeStreamJsonParser,
    ) {
        val projectFolder = transcriptFile.parentFile ?: return
        val subagentsDir = File(File(projectFolder, sessionId), "subagents")
        if (!subagentsDir.isDirectory) return

        val resolvedMapping = linkedMapOf<String, File>()
        // 1. Discover via `agent-*.meta.json` (`toolUseId` -> `agent-<id>.jsonl`).
        subagentsDir
            .listFiles { f -> f.isFile && f.name.endsWith(".meta.json") }
            .orEmpty()
            .forEach { metaFile ->
                runCatching {
                    val meta = json.parseToJsonElement(metaFile.readText()) as? JsonObject ?: return@runCatching
                    val toolUseId = meta.string("toolUseId")?.takeIf(String::isNotBlank) ?: return@runCatching
                    val stem = metaFile.name.removeSuffix(".meta.json")
                    if (!isSafeSessionId(stem)) return@runCatching
                    val jsonl = File(subagentsDir, "$stem.jsonl")
                    if (jsonl.isFile) resolvedMapping[toolUseId] = jsonl
                }
            }
        // 2. Supplement via `toolUseResult.agentId` from the main transcript.
        agentIdByToolUseId.forEach { (toolUseId, agentId) ->
            if (toolUseId !in resolvedMapping && isSafeSessionId(agentId)) {
                val jsonl = File(subagentsDir, "agent-$agentId.jsonl")
                if (jsonl.isFile) resolvedMapping[toolUseId] = jsonl
            }
        }
        resolvedMapping.forEach { (toolUseId, subagentFile) ->
            runCatching {
                readSubagentChain(subagentFile).forEach { entry ->
                    parser.parseSubagentTranscriptLine(toolUseId, entry)
                }
            }.onFailure { error ->
                Log.w(TAG, "Could not parse Claude subagent transcript ${subagentFile.name}", error)
            }
        }
    }

    /**
     * Reads one `<sessionId>/subagents/agent-<id>.jsonl` file in chronological order. Every line in
     * a subagent file carries `isSidechain: true`, so only `isMeta` and `isCompactSummary` are skipped.
     */
    private fun readSubagentChain(file: File): List<JsonObject> {
        val parentByUuid = mutableMapOf<String, String?>()
        val entriesByUuid = mutableMapOf<String, JsonObject>()
        val fallbackEntries = mutableListOf<JsonObject>()
        var lastUuid: String? = null

        file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            lines.forEach { rawLine ->
                if (rawLine.isBlank()) return@forEach
                val root = runCatching { json.parseToJsonElement(rawLine) as? JsonObject }.getOrNull() ?: return@forEach
                val uuid = root.string("uuid")?.takeIf(String::isNotBlank)
                if (uuid != null) {
                    parentByUuid[uuid] = root.string("parentUuid")?.takeIf(String::isNotBlank)
                }
                val type = root.string("type")
                if (type != "user" && type != "assistant") return@forEach
                if (root.boolean("isMeta") || root.boolean("isCompactSummary")) return@forEach
                if (uuid != null) {
                    entriesByUuid[uuid] = root
                    lastUuid = uuid
                } else {
                    fallbackEntries += root
                }
            }
        }

        return if (lastUuid != null) {
            val reversed = mutableListOf<JsonObject>()
            val visited = hashSetOf<String>()
            var current: String? = lastUuid
            while (current != null && visited.add(current)) {
                entriesByUuid[current]?.let(reversed::add)
                current = parentByUuid[current]
            }
            reversed.asReversed()
        } else {
            fallbackEntries
        }
    }

    private fun readMetadata(
        file: File,
        fallbackDirectory: String?,
        nowMillis: Long,
    ): DiscoveredClaudeSession? {
        var sawValidJson = false
        var sessionId: String? = null
        var cwd: String? = null
        var entrypoint: String? = null
        var firstTimestamp: Long? = null
        var lastTimestamp: Long? = null
        var firstUserPrompt: String? = null
        var latestTitle: String? = null
        var latestSummary: String? = null

        fun inspectLine(
            rawLine: String,
            recordOpeningFields: Boolean,
        ) {
            if (rawLine.isBlank()) return
            val root = runCatching { json.parseToJsonElement(rawLine) as? JsonObject }.getOrNull() ?: return
            sawValidJson = true

            val timestamp = parseIsoTimestamp(root.string("timestamp"))
            if (timestamp != null) {
                if (recordOpeningFields && firstTimestamp == null) firstTimestamp = timestamp
                lastTimestamp = maxOf(lastTimestamp ?: timestamp, timestamp)
            }

            // Terminal transcripts often open with metadata lines (`mode`, `permission-mode`,
            // `session-owner`, `summary`, `queue-operation`, `file-history-snapshot`) that omit
            // `cwd` or `entrypoint`, so keep filling missing identity fields even on tail lines.
            if (sessionId == null) sessionId = root.string("sessionId")?.takeIf(::isSafeSessionId)
            if (cwd == null) cwd = root.string("cwd")?.takeIf(String::isNotBlank)
            if (entrypoint == null) entrypoint = root.string("entrypoint")?.takeIf(String::isNotBlank)

            when (root.string("type")) {
                "custom-title" -> {
                    val candidate = (root.string("customTitle") ?: root.string("title"))?.trim()
                    if (!candidate.isNullOrEmpty()) latestTitle = candidate
                }
                "ai-title" -> {
                    val candidate = (root.string("aiTitle") ?: root.string("title"))?.trim()
                    if (!candidate.isNullOrEmpty()) latestTitle = candidate
                }
                "summary" -> {
                    val candidate = root.string("summary")?.trim()
                    if (!candidate.isNullOrEmpty()) latestSummary = candidate
                }
                "user" -> {
                    if (recordOpeningFields && firstUserPrompt == null) {
                        firstUserPrompt = extractRealUserPromptText(root)
                    }
                }
            }
        }

        // Stream opening lines up to HEAD_READ_BYTES normally, and keep scanning up to
        // MAX_METADATA_SCAN_BYTES if large opening metadata entries pushed the first `cwd` /
        // `entrypoint` / user prompt past the initial 64 KiB window.
        var headBytesRead = 0L
        file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (headBytesRead < MAX_METADATA_SCAN_BYTES) {
                val line = reader.readLine() ?: break
                headBytesRead += line.toByteArray(StandardCharsets.UTF_8).size + 1L
                inspectLine(line, recordOpeningFields = true)
                val foundCoreFields = cwd != null && entrypoint != null && firstUserPrompt != null
                if (headBytesRead >= HEAD_READ_BYTES && foundCoreFields) break
            }
        }
        if (file.length() > headBytesRead) {
            readTailLines(file).forEach { line -> inspectLine(line, recordOpeningFields = false) }
        }
        if (!sawValidJson) return null

        val resolvedId = sessionId ?: file.nameWithoutExtension.takeIf(::isSafeSessionId) ?: return null
        val resolvedDir = cwd?.let(::normalizeDirectory) ?: fallbackDirectory ?: DEFAULT_DIRECTORY
        val title =
            latestTitle
                ?: firstUserPrompt?.let(::titleFromPrompt)
                ?: latestSummary?.let(::titleFromPrompt)
                ?: DEFAULT_TITLE
        val fileModified = file.lastModified().takeIf { it > 0L }
        val created = firstTimestamp ?: lastTimestamp ?: fileModified ?: nowMillis
        val updated = maxOf(created, lastTimestamp ?: fileModified ?: created)
        return DiscoveredClaudeSession(
            sessionId = resolvedId,
            directory = resolvedDir,
            title = title,
            createdMillis = created,
            updatedMillis = updated,
            entrypoint = entrypoint,
        )
    }

    private fun activeSessionIds(): Set<String> {
        val sessionsDir = File(claudeHomeDir, "sessions")
        if (!sessionsDir.isDirectory) return emptySet()
        val files = sessionsDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        if (files.isEmpty()) return emptySet()
        val active = hashSetOf<String>()
        for (file in files) {
            runCatching {
                val root = json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching
                val sessionId = root.string("sessionId")?.takeIf(::isSafeSessionId) ?: return@runCatching
                val pid = root["pid"]?.jsonPrimitive?.longOrNull ?: file.nameWithoutExtension.toLongOrNull() ?: return@runCatching
                if (pid > 0L && isPidAlive(pid)) {
                    active += sessionId
                }
            }
        }
        return active
    }

    private fun isRecentlyModified(
        file: File,
        nowMillis: Long,
    ): Boolean {
        val modified = file.lastModified()
        if (modified <= 0L) return true
        return (nowMillis - modified) < recentWriteWindowMillis
    }

    private fun projectDir(directory: String): File = File(claudeHomeDir, "projects/${encodeProjectDirectory(directory)}")

    private fun transcriptFile(
        directory: String,
        directorySessionId: String,
    ): File = File(projectDir(directory), "$directorySessionId.jsonl")

    private fun readTailLines(file: File): List<String> {
        val length = file.length()
        if (length <= 0L) return emptyList()
        val start = maxOf(0L, length - TAIL_READ_BYTES)
        val size = (length - start).toInt()
        val bytes = ByteArray(size)
        val read =
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                var total = 0
                while (total < size) {
                    val chunk = raf.read(bytes, total, size - total)
                    if (chunk <= 0) break
                    total += chunk
                }
                total
            }
        if (read <= 0) return emptyList()
        val text = String(bytes, 0, read, StandardCharsets.UTF_8)
        val lines = text.split('\n')
        return if (start > 0L && lines.size > 1) lines.drop(1) else lines
    }

    companion object {
        private const val TAG = "ClaudeTranscriptStore"
        private const val TASK_NOTIFICATION_MARKER = "<task-notification>"
        private const val DEFAULT_TITLE = "Claude Code"
        private const val DEFAULT_DIRECTORY = "/workspace"
        private const val TITLE_LENGTH = 40
        private const val HEAD_READ_BYTES = 64 * 1024L
        private const val MAX_METADATA_SCAN_BYTES = 512 * 1024L
        private const val TAIL_READ_BYTES = 64 * 1024L
        internal const val DEFAULT_RECENT_WRITE_WINDOW_MILLIS = 30_000L

        /** What Claude Code records as `entrypoint` for sessions started by this app's chat screen. */
        internal const val CHAT_SCREEN_ENTRYPOINT = "sdk-cli"
        private val NON_ALNUM = Regex("[^A-Za-z0-9]")
        private const val LOCAL_COMMAND_CAVEAT_PREFIX = "Caveat: The messages below were generated"
        private val COMMAND_TAGS =
            listOf(
                "<command-name>",
                "<command-message>",
                "<command-args>",
                "<local-command-stdout>",
                "<local-command-stderr>",
            )

        internal fun normalizeDirectory(directory: String): String = directory.trimEnd('/').ifEmpty { "/" }

        /** Rejects path separators and traversal segments so transcript ids cannot escape the project folder. */
        internal fun isSafeSessionId(sessionId: String): Boolean =
            sessionId.isNotBlank() &&
                '/' !in sessionId &&
                '\\' !in sessionId &&
                ".." !in sessionId

        /** Claude Code encodes a project cwd by replacing every non-alphanumeric character with `-`. */
        internal fun encodeProjectDirectory(directory: String): String = normalizeDirectory(directory).replace(NON_ALNUM, "-")

        private fun isCommandOrCaveatText(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return true
            if (trimmed.startsWith(LOCAL_COMMAND_CAVEAT_PREFIX)) return true
            return COMMAND_TAGS.any { tag -> trimmed.contains(tag) }
        }

        private fun extractRealUserPromptText(root: JsonObject): String? {
            if (root.boolean("isSidechain") || root.boolean("isMeta") || root.boolean("isCompactSummary")) return null
            val content = (root["message"] as? JsonObject)?.get("content") ?: return null
            return when (content) {
                is JsonPrimitive -> content.contentOrNull?.takeUnless(::isCommandOrCaveatText)
                is JsonArray ->
                    content
                        .mapNotNull { element ->
                            val block = element as? JsonObject ?: return@mapNotNull null
                            if (block.string("type") == "text") block.string("text") else null
                        }
                        .firstOrNull { text -> !isCommandOrCaveatText(text) }
                else -> null
            }
        }

        private fun titleFromPrompt(prompt: String): String? {
            val firstLine = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
            return if (firstLine.length <= TITLE_LENGTH) firstLine else firstLine.take(TITLE_LENGTH).trimEnd() + "…"
        }

        internal fun parseIsoTimestamp(raw: String?): Long? {
            val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return runCatching { Instant.parse(value).toEpochMilli() }
                .recoverCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
                .getOrNull()
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.boolean(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    }
}

/** Checks `/proc/<pid>` so terminal `claude` sessions still running under this app's UID are skipped. */
internal fun defaultIsPidAlive(pid: Long): Boolean {
    if (pid <= 0L) return false
    val procDir = File("/proc/$pid")
    if (!procDir.isDirectory) return false
    // A zombie still has a /proc/<pid> directory until reaped, so ignore state 'Z'.
    val stat = runCatching { File(procDir, "stat").readText() }.getOrNull() ?: return true
    val stateIndex = stat.lastIndexOf(')')
    if (stateIndex < 0 || stateIndex + 2 >= stat.length) return true
    return stat[stateIndex + 2] != 'Z'
}
