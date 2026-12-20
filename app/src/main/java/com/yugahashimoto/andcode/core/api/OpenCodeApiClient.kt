package com.yugahashimoto.andcode.core.api

import com.yugahashimoto.andcode.core.security.OpenCodeUrl
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.CertificatePinner
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class OpenCodeApiClient(
    private val profile: ConnectionProfile,
    private val httpClient: OkHttpClient = defaultHttpClient(profile),
    private val json: Json = defaultJson,
    private val eventParser: OpenCodeEventParser = OpenCodeEventParser(json),
) : OpenCodeApi {
    // Resolved lazily: constructing a client must never throw. Clients are built while assembling
    // the runtime target list, which happens on the main thread at app start and whenever a
    // connection is saved, so an endpoint the current rules reject has to surface as a failed
    // request rather than as an exception escaping into a UI callback.
    private val baseUrl: HttpUrl by lazy { OpenCodeUrl.normalize(profile.baseUrl).getOrThrow() }

    @Volatile
    private var eventPath: String = GLOBAL_EVENT_PATH

    private val providerAuthHttpClient: OkHttpClient =
        httpClient.newBuilder()
            .readTimeout(PROVIDER_AUTH_TIMEOUT_MINUTES, TimeUnit.MINUTES)
            .callTimeout(PROVIDER_AUTH_TIMEOUT_MINUTES, TimeUnit.MINUTES)
            .build()

    override suspend fun health(): OpenCodeHealth = get("global/health")

    /**
     * Active (non-archived) sessions matching [directory] exactly. The server keeps archived
     * sessions in `GET /session` forever — its only archive marker is `time.archived` on each
     * entry — so [activeSessions] filters them out for every chat list.
     */
    override suspend fun sessions(directory: String?): List<OpenCodeSession> =
        activeSessions(getList<OpenCodeSession>("session", query("directory" to directory)))

    /** Active sessions of the project rooted at [directory], including chats in its subfolders (issue #458). */
    override suspend fun projectSessions(directory: String): List<OpenCodeSession> = activeSessions(allProjectSessions(directory))

    /**
     * Archived sessions, read from the same lists as the active ones. There is deliberately no
     * `unarchiveSession` here: the legacy API's `time.archived` only accepts a finite number, so no
     * value clears it (the server lists a session as active only while it is null). The inherited
     * default throws [UnsupportedOperationException], which callers read as "delete only".
     */
    override suspend fun archivedSessions(directory: String?): List<OpenCodeSession> {
        val sessions =
            if (directory == null) {
                getList<OpenCodeSession>("session")
            } else {
                allProjectSessions(directory)
            }
        return sessions.filter { it.time.archived != null }
    }

    /** Every session of the project rooted at [directory], archived ones included. */
    private suspend fun allProjectSessions(directory: String): List<OpenCodeSession> =
        getList(
            "session",
            query(
                "directory" to directory,
                "scope" to "project",
                "limit" to PROJECT_SESSION_LIMIT,
            ),
        )

    private fun activeSessions(sessions: List<OpenCodeSession>): List<OpenCodeSession> = sessions.filter { it.time.archived == null }

    override suspend fun session(sessionId: String): OpenCodeSession = get("session/${encodePath(sessionId)}")

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        val body =
            buildJsonObject {
                title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
            }
        return post(
            "session",
            body,
            query("directory" to directory),
        )
    }

    override suspend fun forkSession(
        sessionId: String,
        messageId: String?,
    ): OpenCodeSession {
        val body =
            buildJsonObject {
                messageId?.takeIf { it.isNotBlank() }?.let { put("messageID", it) }
            }
        return post("session/${encodePath(sessionId)}/fork", body)
    }

    override suspend fun messages(sessionId: String): List<OpenCodeMessage> = getList("session/${encodePath(sessionId)}/message")

    /**
     * Permanently removes one message (and all of its parts) from a session, without reverting any
     * file changes it may have caused — the same trade-off OpenCode's own
     * `DELETE /session/:id/message/:messageId` route documents. The server refuses this while the
     * session is busy, so callers must only delete out of an idle session.
     */
    override suspend fun deleteMessage(
        sessionId: String,
        messageId: String,
    ): Boolean = delete("session/${encodePath(sessionId)}/message/${encodePath(messageId)}")

    override suspend fun providers(): ProviderCatalog = get("provider")

    override suspend fun agents(): List<OpenCodeAgent> = getList("agent")

    override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> =
        withContext(Dispatchers.IO) {
            execute(requestBuilder("provider/auth").get().build()) { body ->
                json.decodeFromString<Map<String, List<ProviderAuthMethod>>>(body)
            }
        }

    override suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String>,
    ): ProviderAuthAuthorization =
        post(
            "provider/${encodePath(providerId)}/oauth/authorize",
            buildJsonObject {
                put("method", methodIndex)
                if (inputs.isNotEmpty()) {
                    put(
                        "inputs",
                        buildJsonObject {
                            inputs.forEach { (key, value) -> put(key, value) }
                        },
                    )
                }
            },
        )

    override suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
        metadata: Map<String, String>,
    ): Boolean =
        put(
            "auth/${encodePath(providerId)}",
            buildJsonObject {
                put("type", "api")
                put("key", apiKey)
                if (metadata.isNotEmpty()) {
                    put(
                        "metadata",
                        buildJsonObject {
                            metadata.forEach { (key, value) -> put(key, value) }
                        },
                    )
                }
            },
        )

    override suspend fun removeProviderAuth(providerId: String): Boolean = delete("auth/${encodePath(providerId)}")

    override suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String?,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val body =
                buildJsonObject {
                    put("method", methodIndex)
                    code?.takeIf { it.isNotBlank() }?.let { put("code", it) }
                }
            val request =
                requestBuilder("provider/${encodePath(providerId)}/oauth/callback")
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            execute(request, providerAuthHttpClient) { responseBody ->
                json.decodeFromString<Boolean>(responseBody)
            }
        }

    override suspend fun projects(directory: String?): List<OpenCodeProject> = getList("project", query("directory" to directory))

    override suspend fun currentProject(directory: String?): OpenCodeProject = get("project/current", query("directory" to directory))

    override suspend fun pathInfo(directory: String?): OpenCodePathInfo = get("path", query("directory" to directory))

    override suspend fun files(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> = getList("file", query("directory" to directory, "path" to path))

    override suspend fun fileContent(
        directory: String,
        path: String,
    ): OpenCodeFileContent =
        get(
            "file/content",
            query("directory" to directory, "path" to path),
        )

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> = getList("file/status", query("directory" to directory))

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> = getList("find", query("directory" to directory, "pattern" to pattern))

    override suspend fun findFiles(
        directory: String,
        queryText: String,
        includeDirectories: Boolean?,
        type: String?,
        limit: Int?,
    ): List<String> =
        getList(
            "find/file",
            query(
                "directory" to directory,
                "query" to queryText,
                "dirs" to includeDirectories?.toString(),
                "type" to type,
                "limit" to limit?.toString(),
            ),
        )

    override suspend fun vcsInfo(directory: String): OpenCodeVcsInfo = get("vcs", query("directory" to directory))

    override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> = getList("vcs/status", query("directory" to directory))

    override suspend fun vcsDiff(
        directory: String,
        mode: String,
        context: Int?,
    ): List<OpenCodeFileChange> =
        getList(
            "vcs/diff",
            query("directory" to directory, "mode" to mode, "context" to context?.toString()),
        )

    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> =
        getList(
            "session/${encodePath(sessionId)}/diff",
            query("directory" to directory, "messageID" to messageId),
        )

    override suspend fun sessionTodo(
        sessionId: String,
        directory: String?,
    ): List<OpenCodeTodo> =
        getList(
            "session/${encodePath(sessionId)}/todo",
            query("directory" to directory),
        )

    override suspend fun promptAsync(
        sessionId: String,
        request: PromptRequest,
    ) {
        val body =
            buildJsonObject {
                request.agent?.takeIf { it.isNotBlank() }?.let { put("agent", it) }
                if (!request.providerId.isNullOrBlank() && !request.modelId.isNullOrBlank()) {
                    put(
                        "model",
                        buildJsonObject {
                            put("providerID", request.providerId)
                            put("modelID", request.modelId)
                        },
                    )
                }
                request.variant?.takeIf { it.isNotBlank() }?.let { put("variant", it) }
                if (request.noReply) put("noReply", true)
                put(
                    "parts",
                    buildJsonArray {
                        if (request.text.isNotBlank()) {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", request.text)
                                },
                            )
                        }
                        request.attachments.forEach { attachment ->
                            add(
                                buildJsonObject {
                                    put("type", "file")
                                    put("mime", attachment.mime)
                                    put("filename", attachment.filename)
                                    put("url", attachment.url)
                                },
                            )
                        }
                    },
                )
            }
        postWithoutResponse("session/${encodePath(sessionId)}/prompt_async", body)
    }

    override suspend fun summarizeSession(
        sessionId: String,
        providerId: String,
        modelId: String,
    ): Boolean {
        require(providerId.isNotBlank() && modelId.isNotBlank()) {
            "OpenCode V1 session summarization requires providerId and modelId"
        }
        return post(
            "session/${encodePath(sessionId)}/summarize",
            buildJsonObject {
                put("providerID", providerId)
                put("modelID", modelId)
            },
        )
    }

    override suspend fun abortSession(sessionId: String): Boolean = post("session/${encodePath(sessionId)}/abort", JsonObject(emptyMap()))

    override suspend fun renameSession(
        sessionId: String,
        title: String,
        directory: String?,
    ): OpenCodeSession {
        val body = buildJsonObject { put("title", title) }
        return patch(
            "session/${encodePath(sessionId)}",
            body,
            query("directory" to directory),
        )
    }

    override suspend fun deleteSession(
        sessionId: String,
        directory: String?,
    ): Boolean =
        delete(
            "session/${encodePath(sessionId)}",
            query("directory" to directory),
        )

    /**
     * Archives a session: `PATCH /session/{id}` takes `{"time": {"archived": <epoch ms>}}` per
     * the server's own schema. A bare `{"archive": true}` used to be sent here — the server
     * silently ignores that unknown key, so the call returned 200, archived nothing, and the
     * auto-archive settings never moved a single OpenCode chat out of the drawer.
     */
    override suspend fun archiveSession(
        sessionId: String,
        directory: String?,
    ): OpenCodeSession {
        val body =
            buildJsonObject {
                put("time", buildJsonObject { put("archived", System.currentTimeMillis()) })
            }
        return patch(
            "session/${encodePath(sessionId)}",
            body,
            query("directory" to directory),
        )
    }

    override suspend fun mcpServers(): List<McpServer> =
        withContext(Dispatchers.IO) {
            execute(requestBuilder("mcp").get().build()) { body ->
                val root = json.parseToJsonElement(body).jsonObject
                root.entries.map { (name, value) ->
                    val serverObj = value.jsonObject
                    val tools =
                        serverObj["tools"]?.let { toolsElement ->
                            when (toolsElement) {
                                is JsonArray ->
                                    toolsElement
                                        .mapNotNull { (it as? JsonPrimitive)?.content }
                                is JsonObject -> toolsElement.keys.toList()
                                else -> emptyList()
                            }
                        }.orEmpty()
                    val serverWithoutTools =
                        JsonObject(
                            serverObj.filterKeys { it != "tools" } + ("name" to JsonPrimitive(name)),
                        )
                    json.decodeFromJsonElement(McpServer.serializer(), serverWithoutTools).copy(tools = tools)
                }
            }
        }

    override suspend fun addMcpServer(body: JsonObject): McpServer {
        val statuses: Map<String, McpAuthStatus> = post("mcp", body)
        val name = (body["name"] as? JsonPrimitive)?.content ?: error("MCP server name is missing")
        val status = statuses[name]
        return McpServer(name = name, status = status?.status, error = status?.error)
    }

    override suspend fun connectMcpServer(name: String): Boolean = post("mcp/${encodePath(name)}/connect", JsonObject(emptyMap()))

    override suspend fun disconnectMcpServer(name: String): Boolean = post("mcp/${encodePath(name)}/disconnect", JsonObject(emptyMap()))

    override suspend fun removeMcpAuth(name: String): McpAuthRemoval = delete("mcp/${encodePath(name)}/auth")

    override suspend fun mcpAuth(name: String): McpAuthStart = post("mcp/${encodePath(name)}/auth", JsonObject(emptyMap()))

    override suspend fun mcpAuthCallback(
        name: String,
        code: String,
    ): McpAuthStatus {
        val body = buildJsonObject { put("code", code) }
        return post("mcp/${encodePath(name)}/auth/callback", body)
    }

    override suspend fun config(): JsonElement =
        withContext(Dispatchers.IO) {
            execute(requestBuilder("config").get().build()) { body ->
                json.parseToJsonElement(body)
            }
        }

    override suspend fun updateConfig(patch: JsonObject): JsonElement =
        withContext(Dispatchers.IO) {
            val request =
                requestBuilder("config")
                    .patch(patch.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            execute(request) { body ->
                json.parseToJsonElement(body)
            }
        }

    override suspend fun configProviders(): List<ConfiguredProvider> = getList("config/providers")

    override suspend fun commands(): List<OpenCodeCommand> = getList("command")

    override suspend fun skills(): List<OpenCodeSkill> = getList("skill")

    override suspend fun executeCommand(
        sessionId: String,
        command: String,
        arguments: String,
        agent: String?,
        model: String?,
        variant: String?,
    ) {
        val body =
            buildJsonObject {
                put("command", command)
                put("arguments", arguments)
                agent?.takeIf { it.isNotBlank() }?.let { put("agent", it) }
                model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
                variant?.takeIf { it.isNotBlank() }?.let { put("variant", it) }
            }
        postWithoutResponse("session/${encodePath(sessionId)}/command", body)
    }

    override suspend fun respondPermission(
        sessionId: String,
        permissionId: String,
        response: String,
        remember: Boolean,
    ): Boolean {
        val apiResponse = if (remember && response == "once") "always" else response
        val body =
            buildJsonObject {
                put("response", apiResponse)
            }
        postWithoutResponse(
            "session/${encodePath(sessionId)}/permissions/${encodePath(permissionId)}",
            body,
        )
        return true
    }

    /**
     * Questions are answered on the request itself, not through the session that asked. Like
     * `/event`, the question routes resolve to a single OpenCode instance — the one rooted at
     * [directory], defaulting to the server's own working directory — so a request raised in any
     * other workspace is invisible without it and the reply comes back as
     * `QuestionNotFoundError`. Pass the directory the question was asked in.
     */
    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean {
        val body =
            buildJsonObject {
                put(
                    "answers",
                    buildJsonArray {
                        answers.forEach { answerGroup ->
                            add(buildJsonArray { answerGroup.forEach { add(JsonPrimitive(it)) } })
                        }
                    },
                )
            }
        postWithoutResponse(
            "question/${encodePath(requestId)}/reply",
            body,
            query("directory" to directory),
        )
        return true
    }

    /** Declines a question outright, which fails the waiting tool call without killing the turn. */
    override suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean =
        post(
            "question/${encodePath(requestId)}/reject",
            JsonObject(emptyMap()),
            query("directory" to directory),
        )

    /**
     * Questions that are still waiting for an answer. They reach a client only through the event
     * stream, so anything asked while this client was away — a reconnect, a restart, a session
     * opened after the fact — has to be recovered here or the turn stays blocked with nothing on
     * screen to unblock it.
     */
    override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> =
        getList<QuestionRequest>("question", query("directory" to directory))
            .map { request -> request.copy(directory = request.directory ?: directory) }

    /**
     * `GET /event` is scoped to a single OpenCode instance: the one rooted at the request's
     * `directory` query parameter, which falls back to the server's own working directory. A
     * session created in any other workspace therefore emits nothing on that stream — no reply
     * text, no tool output, and no permission request, so a run that needs approval waits
     * forever on a request that never reaches the client. Subscribe to the cross-instance
     * `/global/event` stream instead, and fall back only for servers that predate it.
     */
    override fun events(): Flow<OpenCodeEvent> =
        flow { emitAll(singleEventStream(eventPath)) }.retryWhen { cause, attempt ->
            if (
                eventPath == GLOBAL_EVENT_PATH &&
                cause is OpenCodeApiException &&
                cause.statusCode in GLOBAL_EVENT_UNSUPPORTED_CODES
            ) {
                eventPath = INSTANCE_EVENT_PATH
                return@retryWhen true
            }

            val retryable = cause !is OpenCodeApiException || cause.statusCode >= 500
            if (!retryable) return@retryWhen false

            val backoffMillis =
                (500L * (1L shl attempt.toInt().coerceAtMost(5)))
                    .coerceAtMost(15_000L)
            delay(backoffMillis)
            true
        }

    private fun singleEventStream(path: String): Flow<OpenCodeEvent> =
        channelFlow {
            val eventClient =
                httpClient.newBuilder()
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .build()
            val request =
                requestBuilder(path)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
            val call = eventClient.newCall(request)
            val readerJob =
                launch(Dispatchers.IO) {
                    try {
                        call.execute().use { response ->
                            if (!response.isSuccessful) {
                                throw OpenCodeApiException(
                                    statusCode = response.code,
                                    message = "OpenCode event stream failed (HTTP ${response.code})",
                                )
                            }
                            val body = requireNotNull(response.body) { "OpenCode event stream had no body" }
                            body.source().use { source ->
                                val data = StringBuilder()
                                while (isActive) {
                                    val line = source.readUtf8Line() ?: break
                                    when {
                                        line.isEmpty() -> {
                                            if (data.isNotEmpty()) {
                                                send(eventParser.parse(data.toString()))
                                                data.setLength(0)
                                            }
                                        }
                                        line.startsWith("data:") -> {
                                            if (data.isNotEmpty()) data.append('\n')
                                            data.append(line.removePrefix("data:").removePrefix(" "))
                                        }
                                    }
                                }
                                if (data.isNotEmpty()) send(eventParser.parse(data.toString()))
                            }
                            throw IOException("OpenCode event stream closed")
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Throwable) {
                        close(error)
                    }
                }
            awaitClose {
                call.cancel()
                readerJob.cancel()
            }
        }.buffer(EVENT_BUFFER_CAPACITY)

    // Reads go through executeRead, so a caller's timeout or cancellation ends the HTTP call too.
    private suspend inline fun <reified T> get(
        path: String,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): T =
        withContext(Dispatchers.IO) {
            executeRead(requestBuilder(path, queryParameters).get().build()) { body -> json.decodeFromString<T>(body) }
        }

    private suspend inline fun <reified T> getList(
        path: String,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): List<T> =
        withContext(Dispatchers.IO) {
            executeRead(requestBuilder(path, queryParameters).get().build()) { body ->
                json.decodeFromString<List<T>>(body)
            }
        }

    private suspend inline fun <reified T> post(
        path: String,
        body: JsonObject,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): T =
        withContext(Dispatchers.IO) {
            val request =
                requestBuilder(path, queryParameters)
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            execute(request) { responseBody -> json.decodeFromString<T>(responseBody) }
        }

    private suspend inline fun <reified T> put(
        path: String,
        body: JsonObject,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): T =
        withContext(Dispatchers.IO) {
            val request =
                requestBuilder(path, queryParameters)
                    .put(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            execute(request) { responseBody -> json.decodeFromString<T>(responseBody) }
        }

    private suspend inline fun <reified T> patch(
        path: String,
        body: JsonObject,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): T =
        withContext(Dispatchers.IO) {
            val request =
                requestBuilder(path, queryParameters)
                    .patch(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            execute(request) { responseBody -> json.decodeFromString<T>(responseBody) }
        }

    private suspend inline fun <reified T> delete(
        path: String,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): T =
        withContext(Dispatchers.IO) {
            val request =
                requestBuilder(path, queryParameters)
                    .delete()
                    .build()
            execute(request) { responseBody -> json.decodeFromString<T>(responseBody) }
        }

    private suspend fun postWithoutResponse(
        path: String,
        body: JsonObject,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ) = withContext(Dispatchers.IO) {
        val request =
            requestBuilder(path, queryParameters)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
        execute(request) { Unit }
    }

    private fun <T> execute(
        request: Request,
        client: OkHttpClient = httpClient,
        parse: (String) -> T,
    ): T = client.newCall(request).execute().use { response -> parseResponse(request, response, parse) }

    /** [execute] for a read: cancelling the caller cancels the call; see [await]. */
    private suspend fun <T> executeRead(
        request: Request,
        client: OkHttpClient = httpClient,
        parse: (String) -> T,
    ): T = client.newCall(request).await().use { response -> parseResponse(request, response, parse) }

    private fun <T> parseResponse(
        request: Request,
        response: Response,
        parse: (String) -> T,
    ): T {
        val bodyText = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw OpenCodeApiException(
                statusCode = response.code,
                message =
                    formatHttpError(
                        statusCode = response.code,
                        body = bodyText,
                        sensitive = request.isProviderAuthRequest(),
                    ),
            )
        }
        return parse(bodyText)
    }

    private fun formatHttpError(
        statusCode: Int,
        body: String,
        sensitive: Boolean = false,
    ): String {
        if (sensitive || statusCode == 401 || statusCode == 403) {
            return "OpenCode request failed (HTTP $statusCode)"
        }
        val snippet =
            body
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(3)
                .joinToString(" ")
                .take(MAX_ERROR_BODY_CHARS)
        return if (snippet.isBlank()) {
            "OpenCode request failed (HTTP $statusCode)"
        } else {
            "OpenCode request failed (HTTP $statusCode): $snippet"
        }
    }

    private fun requestBuilder(
        path: String,
        queryParameters: List<Pair<String, String>> = emptyList(),
    ): Request.Builder {
        val resolved =
            baseUrl.resolve(path.removePrefix("/"))
                ?: throw IllegalArgumentException("Invalid OpenCode API path")
        val url =
            resolved.newBuilder().apply {
                queryParameters.forEach { (name, value) -> addQueryParameter(name, value) }
            }.build()
        return Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .apply {
                profile.password?.takeIf { it.isNotBlank() }?.let { password ->
                    header("Authorization", Credentials.basic(profile.username.ifBlank { "opencode" }, password))
                }
            }
    }

    private fun Request.isProviderAuthRequest(): Boolean {
        val path = url.encodedPath
        return path.startsWith("/auth/") ||
            path == "/provider/auth" ||
            path.contains("/oauth/")
    }

    private fun query(vararg parameters: Pair<String, String?>): List<Pair<String, String>> =
        parameters.mapNotNull { (name, value) ->
            value?.takeIf { it.isNotBlank() }?.let { name to it }
        }

    private fun encodePath(value: String): String = value.replace("/", "%2F").replace("?", "%3F").replace("#", "%23")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_ERROR_BODY_CHARS = 240
        private const val EVENT_BUFFER_CAPACITY = 512
        private const val PROVIDER_AUTH_TIMEOUT_MINUTES = 6L
        private const val GLOBAL_EVENT_PATH = "global/event"
        private const val INSTANCE_EVENT_PATH = "event"

        /**
         * The server returns only the newest 100 sessions by default. A project-wide request spends
         * that budget across every folder, subagent and archived session of the project, so chats
         * at the root would be pushed out; ask for ten times as many.
         */
        private const val PROJECT_SESSION_LIMIT = "1000"
        private val GLOBAL_EVENT_UNSUPPORTED_CODES = setOf(400, 404, 405, 501)

        val defaultJson: Json =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = true
            }

        fun defaultHttpClient(profile: ConnectionProfile? = null): OkHttpClient {
            val builder =
                OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(120, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    // Reads run through the dispatcher's queue (see [await]), which by default lets only
                    // five run at once per server. Blocking reads had no such limit, and several chats
                    // read together (search, the catalog, the inbox) would otherwise queue behind each
                    // other, the wait counting against a caller's own time limit.
                    .dispatcher(Dispatcher().apply { maxRequestsPerHost = maxRequests })
            val pin = profile?.pinSha256
            if (!pin.isNullOrBlank() && profile.baseUrl.startsWith("https://", ignoreCase = true)) {
                val host =
                    profile.baseUrl.toHttpUrlOrNull()?.host
                        ?: profile.baseUrl.removePrefix("https://").substringBefore("/")
                builder.certificatePinner(
                    CertificatePinner.Builder()
                        .add(host, "sha256/$pin")
                        .build(),
                )
            }
            return builder.build()
        }
    }
}
