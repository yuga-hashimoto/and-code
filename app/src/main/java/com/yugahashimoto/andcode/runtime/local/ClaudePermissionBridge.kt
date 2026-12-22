package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionOption
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * File bridge between Claude Code's PermissionRequest hook (guest) and the Android approval UI.
 *
 * The hook writes a request under [hostRoot]/pending], the app surfaces it as a
 * [PermissionRequest]/[QuestionRequest], and [respond]/[answerQuestion] writes the matching
 * response the hook is polling for.
 */
class ClaudePermissionBridge(
    hostRoot: File,
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        },
) {
    enum class Kind {
        PERMISSION,
        QUESTION,
        ELICITATION,
    }

    data class Request(
        val requestId: String,
        val androidSessionId: String,
        val kind: Kind,
        val toolName: String,
        val toolInputJson: String,
        val permissionLabel: String,
        val claudeSessionId: String? = null,
    )

    @Serializable
    data class StoredRequest(
        val v: Int = 1,
        val kind: String,
        val requestId: String,
        val androidSessionId: String,
        val claudeSessionId: String? = null,
        val toolName: String,
        val toolInput: JsonElement = JsonObject(emptyMap()),
        val permissionLabel: String = "",
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class StoredResponse(
        val v: Int = 1,
        val decision: String,
        val remember: Boolean = false,
        val message: String? = null,
        val updatedInput: JsonElement? = null,
        val answers: JsonElement? = null,
    ) {
        val answersJson: String?
            get() = answers?.toString()
    }

    @Serializable
    private data class AlwaysRule(
        val toolName: String,
        val commandPrefix: String? = null,
    )

    @Serializable
    private data class AlwaysRulesFile(
        val rules: List<AlwaysRule> = emptyList(),
    )

    private val root = hostRoot.apply { mkdirs() }
    private val pendingDir = File(root, "pending").apply { mkdirs() }
    private val responsesDir = File(root, "responses").apply { mkdirs() }
    private val alwaysFile = File(root, "always-rules.json")
    private val emitted = ConcurrentHashMap.newKeySet<String>()

    fun writeGuestRequest(request: Request) {
        val toolInput =
            runCatching { json.parseToJsonElement(request.toolInputJson) }
                .getOrDefault(JsonObject(emptyMap()))
        val stored =
            StoredRequest(
                kind = request.kind.name.lowercase(),
                requestId = request.requestId,
                androidSessionId = request.androidSessionId,
                claudeSessionId = request.claudeSessionId,
                toolName = request.toolName,
                toolInput = toolInput,
                permissionLabel = request.permissionLabel.ifBlank { request.toolName },
            )
        val file = File(pendingDir, "${request.requestId}.json")
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(stored))
    }

    fun pollPending(): List<Request> {
        val out = mutableListOf<Request>()
        for (stored in readPendingFiles()) {
            if (!emitted.add(stored.requestId)) continue
            out += toRequest(stored)
        }
        return out
    }

    /**
     * Everything still waiting on disk, regardless of whether it was already reported as an event.
     *
     * Recovery needs this: a request whose event was missed — the app showed another chat, or was
     * restarted — is only findable through its pending file. Unlike [pollPending] it does not mark
     * requests as emitted, so the watcher still emits them as events afterwards.
     */
    fun pendingRequests(): List<Request> = readPendingFiles().map(::toRequest)

    private fun readPendingFiles(now: Long = System.currentTimeMillis()): List<StoredRequest> =
        pendingDir
            .listFiles().orEmpty()
            .filter { it.extension == "json" }
            .filterNot { file -> isAbandoned(file, now) }
            .sortedBy { it.name }
            .mapNotNull { file -> runCatching { json.decodeFromString<StoredRequest>(file.readText()) }.getOrNull() }

    /**
     * A request older than the longest wait the hook allows has no hook left to read its answer, so
     * it would come back on every start (#852); it is removed instead. The file's own time is used
     * because the hook without jq records no creation time.
     */
    private fun isAbandoned(
        file: File,
        now: Long,
    ): Boolean {
        val modified = file.lastModified()
        if (modified == 0L || now - modified < ABANDONED_AFTER_MS) return false
        discard(file.nameWithoutExtension)
        return true
    }

    /**
     * Drops the requests [androidSessionId] left waiting. Its process has been stopped or the chat
     * deleted, so the hook that would have read an answer and removed them is gone (#852).
     */
    fun discardSession(androidSessionId: String) {
        readPendingFiles()
            .filter { it.androidSessionId == androidSessionId }
            .forEach { discard(it.requestId) }
    }

    private fun discard(requestId: String) {
        File(pendingDir, "$requestId.json").delete()
        File(responsesDir, "$requestId.json").delete()
        emitted.remove(requestId)
    }

    private fun toRequest(stored: StoredRequest): Request =
        Request(
            requestId = stored.requestId,
            androidSessionId = stored.androidSessionId,
            kind =
                when (stored.kind.lowercase()) {
                    "question" -> Kind.QUESTION
                    "elicitation" -> Kind.ELICITATION
                    else -> Kind.PERMISSION
                },
            toolName = stored.toolName,
            toolInputJson = stored.toolInput.toString(),
            permissionLabel = stored.permissionLabel.ifBlank { stored.toolName },
            claudeSessionId = stored.claudeSessionId,
        )

    fun respond(
        requestId: String,
        response: PermissionResponse,
        remember: Boolean,
        message: String? = null,
    ): Boolean {
        val pending = File(pendingDir, "$requestId.json")
        if (!pending.isFile && !File(responsesDir, "$requestId.json").isFile) {
            // Still allow writing if the guest already cleaned pending but we know the id.
            if (!emitted.contains(requestId) && !pending.isFile) return false
        }
        val storedRequest =
            pending.takeIf { it.isFile }?.let {
                runCatching { json.decodeFromString<StoredRequest>(it.readText()) }.getOrNull()
            }
        val decision =
            when (response) {
                PermissionResponse.REJECT -> "deny"
                PermissionResponse.ONCE, PermissionResponse.ALWAYS -> "allow"
            }
        val rememberFlag = remember || response == PermissionResponse.ALWAYS
        if (rememberFlag && storedRequest != null) {
            rememberRule(storedRequest)
        }
        writeResponse(
            requestId,
            StoredResponse(
                decision = decision,
                remember = rememberFlag,
                message = message ?: if (decision == "deny") "User rejected this action" else null,
            ),
        )
        return true
    }

    fun answerQuestion(
        requestId: String,
        questionsJson: String,
        answers: Map<String, String>,
    ): Boolean {
        val questions =
            runCatching { json.parseToJsonElement(questionsJson) }
                .getOrDefault(JsonArray(emptyList()))
        val answersElement =
            buildJsonObject {
                answers.forEach { (key, value) -> put(key, value) }
            }
        writeResponse(
            requestId,
            StoredResponse(
                decision = "allow",
                updatedInput =
                    buildJsonObject {
                        put("questions", questions)
                        put("answers", answersElement)
                    },
                answers = answersElement,
            ),
        )
        return true
    }

    fun readResponse(requestId: String): StoredResponse? {
        val file = File(responsesDir, "$requestId.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString<StoredResponse>(file.readText()) }.getOrNull()
    }

    fun readPending(requestId: String): Request? {
        val file = File(pendingDir, "$requestId.json")
        if (!file.isFile) return null
        val stored = runCatching { json.decodeFromString<StoredRequest>(file.readText()) }.getOrNull() ?: return null
        return Request(
            requestId = stored.requestId,
            androidSessionId = stored.androidSessionId,
            kind =
                when (stored.kind.lowercase()) {
                    "question" -> Kind.QUESTION
                    "elicitation" -> Kind.ELICITATION
                    else -> Kind.PERMISSION
                },
            toolName = stored.toolName,
            toolInputJson = stored.toolInput.toString(),
            permissionLabel = stored.permissionLabel.ifBlank { stored.toolName },
            claudeSessionId = stored.claudeSessionId,
        )
    }

    fun isAlwaysAllowed(
        toolName: String,
        toolInputJson: String,
    ): Boolean {
        // Input that is not an object has no command, as the hook reads it.
        val element = runCatching { json.parseToJsonElement(toolInputJson).jsonObject["command"] }.getOrNull()
        // A command that is not text has no rule that can cover it, and must not fall back to a
        // tool-wide one.
        if (element != null && element !is JsonNull && (element !is JsonPrimitive || !element.isString)) return false
        val command = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        // A tool-wide rule covers calls without a command; a call with one needs a rule naming its
        // first words, matched by ShellCommandRules so `git status; rm -rf ~` is not `git status`.
        // The hook matches the same way.
        return loadAlwaysRules().any { rule -> rule.toolName == toolName && coversCommand(rule.commandPrefix, command) }
    }

    fun toPermissionRequest(request: Request): PermissionRequest =
        PermissionRequest(
            id = request.requestId,
            sessionId = request.androidSessionId,
            permission = request.permissionLabel.ifBlank { request.toolName },
            patterns = listOf(request.toolName),
            canAlwaysAllow = canRemember(request.toolInputJson),
            metadata =
                mapOf(
                    "toolName" to JsonPrimitive(request.toolName),
                    "toolInput" to runCatching { json.parseToJsonElement(request.toolInputJson) }.getOrDefault(JsonObject(emptyMap())),
                    "kind" to JsonPrimitive(request.kind.name.lowercase()),
                ),
        )

    fun toQuestionRequest(request: Request): QuestionRequest? {
        if (request.kind != Kind.QUESTION) return null
        val root = runCatching { json.parseToJsonElement(request.toolInputJson).jsonObject }.getOrNull() ?: return null
        val questions =
            root["questions"]?.jsonArray?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val question = obj["question"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val options =
                    obj["options"]?.jsonArray?.mapNotNull { opt ->
                        val o = opt as? JsonObject ?: return@mapNotNull null
                        val label = o["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        QuestionOption(label = label, description = o["description"]?.jsonPrimitive?.contentOrNull)
                    }.orEmpty()
                QuestionPrompt(
                    question = question,
                    header = obj["header"]?.jsonPrimitive?.contentOrNull,
                    options = options,
                    multiple = obj["multiSelect"]?.jsonPrimitive?.contentOrNull == "true",
                    custom = true,
                )
            }.orEmpty()
        if (questions.isEmpty()) return null
        return QuestionRequest(id = request.requestId, sessionId = request.androidSessionId, questions = questions)
    }

    private fun writeResponse(
        requestId: String,
        response: StoredResponse,
    ) {
        responsesDir.mkdirs()
        val file = File(responsesDir, "$requestId.json")
        val tmp = File(responsesDir, "$requestId.json.tmp")
        tmp.writeText(json.encodeToString(response))
        if (!tmp.renameTo(file)) {
            file.writeText(json.encodeToString(response))
            tmp.delete()
        }
    }

    /**
     * Whether "Always allow" can keep anything for a call with [toolInputJson]: a call with no
     * command becomes a tool-wide rule, and a command only has a rule to keep when it is one program
     * with its arguments ([ShellCommandRules.ruleFor]). One that chains, pipes, substitutes, redirects
     * or runs other code is approved once whatever the user taps, so the button is not offered.
     */
    private fun canRemember(toolInputJson: String): Boolean {
        val input = runCatching { json.parseToJsonElement(toolInputJson) }.getOrNull() as? JsonObject ?: return true
        return when (val element = input["command"]) {
            null, is JsonNull -> true
            is JsonPrimitive -> element.isString && ShellCommandRules.ruleFor(element.content) != null
            else -> false
        }
    }

    private fun rememberRule(stored: StoredRequest) {
        val element = (stored.toolInput as? JsonObject)?.get("command")?.takeUnless { it is JsonNull }
        // A command that is not text is approved once and never remembered: reading it as text used
        // to throw before the answer was written, and leaving it out would make a tool-wide rule.
        if (element != null && (element !is JsonPrimitive || !element.isString)) return
        val command = (element as? JsonPrimitive)?.content
        // A command that chains, pipes or redirects is approved once but never remembered: there is
        // no safe rule to keep for it, and an empty or partial one would cover other commands.
        val prefix = if (command == null) null else ShellCommandRules.ruleFor(command) ?: return
        val existing = loadAlwaysRules().toMutableList()
        val rule = AlwaysRule(toolName = stored.toolName, commandPrefix = prefix)
        if (existing.none { it.toolName == rule.toolName && it.commandPrefix == rule.commandPrefix }) {
            existing += rule
            alwaysFile.writeText(json.encodeToString(AlwaysRulesFile(existing)))
        }
    }

    /**
     * Whether a rule naming [prefix] covers a call with [command]. A call without a command needs a
     * tool-wide rule; a command needs a rule naming its first words, so an empty prefix (which older
     * versions saved for an empty command) covers no command at all.
     */
    private fun coversCommand(
        prefix: String?,
        command: String?,
    ): Boolean = if (command == null) ShellCommandRules.isToolWide(prefix) else prefix != null && ShellCommandRules.matches(prefix, command)

    private fun loadAlwaysRules(): List<AlwaysRule> {
        if (!alwaysFile.isFile) return emptyList()
        return runCatching { json.decodeFromString<AlwaysRulesFile>(alwaysFile.readText()).rules }
            .getOrDefault(emptyList())
    }

    companion object {
        const val GUEST_BRIDGE_PATH = "/root/.andcode/claude-bridge"
        const val HOST_DIR_NAME = "claude-bridge"

        /** Past the hook's longest wait (a question's, just under an hour), with room to spare. */
        private const val ABANDONED_AFTER_MS = 2L * 60 * 60 * 1000
    }
}
