package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.ConfiguredProvider
import com.yugahashimoto.andcode.core.api.McpAuthRemoval
import com.yugahashimoto.andcode.core.api.McpAuthStart
import com.yugahashimoto.andcode.core.api.McpAuthStatus
import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodePathInfo
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthAuthorization
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

enum class BackendKind {
    LOCAL,
    REMOTE,
}

enum class PermissionResponse(val apiValue: String) {
    ONCE("once"),
    ALWAYS("always"),
    REJECT("reject"),
}

/** Tokens in the session's current context and the size of its window, as the runtime reports them. */
data class ContextWindowUsage(
    val used: Long,
    val size: Long,
)

interface OpenCodeBackend {
    val id: String
    val displayName: String
    val kind: BackendKind

    suspend fun health(): OpenCodeHealth

    suspend fun listSessions(directory: String? = null): List<OpenCodeSession>

    /**
     * Sessions of the project rooted at [directory], with the chats started in its subfolders where the
     * runtime can list them (issue #458). The default is the exact-folder [listSessions].
     */
    suspend fun listProjectSessions(directory: String): List<OpenCodeSession> = listSessions(directory)

    suspend fun session(sessionId: String): OpenCodeSession =
        listSessions().firstOrNull { it.id == sessionId }
            ?: error("Session not found: $sessionId")

    suspend fun createSession(
        title: String? = null,
        directory: String? = null,
    ): OpenCodeSession

    /**
     * The user began to write a message, to the chat [sessionId] or to a new one in [directory]. An agent that needs
     * seconds to start can start now. [request] holds the settings chosen so far, and no text.
     */
    suspend fun prepareMessage(
        sessionId: String?,
        directory: String?,
        request: PromptRequest,
    ) = Unit

    /**
     * Forks [sessionId] into a new session branched at [messageId] (or the latest message if null).
     * See [RuntimeCapabilities.forkSessions] for which backends support this.
     */
    suspend fun forkSession(
        sessionId: String,
        messageId: String? = null,
    ): OpenCodeSession = unsupported("session fork")

    suspend fun listMessages(sessionId: String): List<OpenCodeMessage>

    /**
     * Deletes a message (and its parts) out of a session's transcript. See
     * [RuntimeCapabilities.editMessages] for which backends actually support this; the others fall
     * through to [unsupported].
     */
    suspend fun deleteMessage(
        sessionId: String,
        messageId: String,
    ): Boolean = unsupported("message delete")

    suspend fun listProviders(): ProviderCatalog

    suspend fun listAgents(): List<OpenCodeAgent>

    suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> = unsupported("provider auth methods")

    suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String> = emptyMap(),
    ): ProviderAuthAuthorization = unsupported("provider OAuth authorization")

    suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
        metadata: Map<String, String> = emptyMap(),
    ): Boolean = unsupported("provider API authentication")

    suspend fun removeProviderAuth(providerId: String): Boolean = unsupported("provider authentication removal")

    suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String?,
    ): Boolean = unsupported("provider OAuth callback")

    suspend fun listProjects(directory: String? = null): List<OpenCodeProject> = unsupported("projects")

    suspend fun currentProject(directory: String? = null): OpenCodeProject = unsupported("current project")

    suspend fun pathInfo(directory: String? = null): OpenCodePathInfo = unsupported("path info")

    suspend fun listFiles(
        directory: String,
        path: String = ".",
    ): List<OpenCodeFileNode> = unsupported("file list")

    suspend fun readFile(
        directory: String,
        path: String,
    ): OpenCodeFileContent = unsupported("file read")

    /**
     * The exact text of the file at [path] under [directory], as the editor should start from it.
     *
     * Unlike [readFile] this never trims or re-encodes anything, and it refuses what [writeFile]
     * could not save back (binary, not UTF-8, too large, read-only) by throwing [FileEditException].
     * Only backends with [RuntimeCapabilities.fileEditing] implement it.
     */
    suspend fun readFileForEditing(
        directory: String,
        path: String,
    ): String = unsupported("file edit")

    /**
     * Replaces the existing text file at [path] under [directory] with [content].
     *
     * OpenCode's server has no write endpoint, so this exists only for backends whose workspace is a
     * plain directory on this device - see [RuntimeCapabilities.fileEditing]; every other backend
     * falls through to [unsupported]. [directory] is the root the write must stay inside.
     *
     * [expectedContent] is what [readFileForEditing] returned. When it is given and the file no
     * longer holds exactly that, nothing is written. Refusals throw [FileEditException] carrying a
     * [FileEditFailure].
     */
    suspend fun writeFile(
        directory: String,
        path: String,
        content: String,
        expectedContent: String? = null,
    ) {
        unsupported("file write")
    }

    /**
     * The regular file at [path] under [directory] as a file on this device, so the explorer can share
     * it or save a copy to the phone's storage.
     *
     * Null for a backend whose workspace is not a directory on this device (a remote OpenCode server)
     * and for a path that is not a regular file inside [directory].
     */
    suspend fun localFile(
        directory: String,
        path: String,
    ): File? = null

    /** [directory] as a folder on this device, or null when its files are not here. */
    suspend fun localDirectory(directory: String): File? = null

    /**
     * Deletes the file at [path] under [directory]; folders are refused. Like [writeFile] this exists
     * only for backends with [RuntimeCapabilities.fileEditing]. Refusals throw [FileEditException].
     */
    suspend fun deleteFile(
        directory: String,
        path: String,
    ) {
        unsupported("file delete")
    }

    suspend fun fileStatus(directory: String): List<OpenCodeFileChange> = unsupported("file status")

    suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> = unsupported("text search")

    suspend fun findFiles(
        directory: String,
        query: String,
        includeDirectories: Boolean? = null,
        type: String? = null,
        limit: Int? = null,
    ): List<String> = unsupported("file search")

    suspend fun vcsInfo(directory: String): OpenCodeVcsInfo = unsupported("VCS info")

    suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> = unsupported("VCS status")

    suspend fun vcsDiff(
        directory: String,
        mode: String = "git",
        context: Int? = null,
    ): List<OpenCodeFileChange> = unsupported("VCS diff")

    suspend fun sessionDiff(
        sessionId: String,
        directory: String? = null,
        messageId: String? = null,
    ): List<OpenCodeFileChange> = unsupported("session diff")

    suspend fun sessionTodo(
        sessionId: String,
        directory: String? = null,
    ): List<OpenCodeTodo> = unsupported("session todo")

    suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    )

    suspend fun summarizeSession(
        sessionId: String,
        providerId: String,
        modelId: String,
    ): Boolean = unsupported("session summarization")

    /**
     * The context the runtime itself last reported for [sessionId], or null when it reports none.
     * Preferred over an estimate from message tokens, which can be far off either way (issue #819).
     */
    suspend fun contextWindowUsage(sessionId: String): ContextWindowUsage? = null

    suspend fun abortSession(sessionId: String): Boolean

    suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession = unsupported("session rename")

    suspend fun deleteSession(sessionId: String): Boolean = unsupported("session delete")

    suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean

    suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = unsupported("question answers")

    suspend fun respondToElicitation(
        requestId: String,
        decision: McpDecision,
        answers: List<List<String>>,
    ): Boolean = false

    suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean = unsupported("question rejection")

    suspend fun pendingQuestions(directory: String?): List<QuestionRequest> = emptyList()

    suspend fun archiveSession(sessionId: String): OpenCodeSession = unsupported("session archive")

    /**
     * Chats this backend has archived: every one when [directory] is null, else the archived
     * counterpart of [listProjectSessions]. A backend without an archive has none. The order is not
     * guaranteed, and [OpenCodeTime.archived] can be null (see there), so a caller that merges several
     * backends' lists sorts them itself.
     */
    suspend fun listArchivedSessions(directory: String? = null): List<OpenCodeSession> = emptyList()

    /**
     * Brings an archived chat back to the chat list. Throws [UnsupportedOperationException] where
     * the backend can archive but not restore (OpenCode's legacy API only accepts a timestamp, never
     * a clear), so callers can offer "delete forever" alone.
     */
    suspend fun unarchiveSession(sessionId: String): OpenCodeSession = unsupported("session unarchive")

    suspend fun mcpServers(): List<McpServer> = unsupported("MCP servers")

    suspend fun addMcpServer(body: JsonObject): McpServer = unsupported("MCP add server")

    suspend fun connectMcpServer(name: String): Boolean = unsupported("MCP connect")

    suspend fun disconnectMcpServer(name: String): Boolean = unsupported("MCP disconnect")

    suspend fun removeMcpAuth(name: String): McpAuthRemoval = unsupported("MCP remove auth")

    suspend fun mcpAuth(name: String): McpAuthStart = unsupported("MCP auth")

    suspend fun mcpAuthCallback(
        name: String,
        code: String,
    ): McpAuthStatus = unsupported("MCP auth callback")

    suspend fun config(): JsonElement = unsupported("config")

    suspend fun updateConfig(patch: JsonObject): JsonElement = unsupported("config update")

    suspend fun configProviders(): List<ConfiguredProvider> = unsupported("config providers")

    suspend fun commands(): List<OpenCodeCommand> = unsupported("commands")

    suspend fun skills(): List<OpenCodeSkill> = unsupported("skills")

    /**
     * Executes a slash command or skill by name in [sessionId].
     *
     * OpenCode expands the command's template server-side and runs it as a prompt. For runtimes
     * without a command endpoint (Claude Code, Antigravity) the name is sent as a message instead,
     * letting the CLI's own slash-command handling pick it up.
     */
    suspend fun executeCommand(
        sessionId: String,
        command: String,
        arguments: String,
    ) {
        sendMessage(sessionId, PromptRequest(text = "/$command${arguments.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}"))
    }

    fun events(): Flow<OpenCodeEvent>

    private fun unsupported(capability: String): Nothing =
        throw UnsupportedOperationException("OpenCode backend does not support $capability")
}
