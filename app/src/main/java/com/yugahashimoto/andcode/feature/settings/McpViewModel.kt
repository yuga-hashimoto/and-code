package com.yugahashimoto.andcode.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.AgentMcpConfig
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeTarget
import com.yugahashimoto.andcode.runtime.local.SavedMcpServers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class McpUiState(
    val servers: List<McpServer> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val showAddDialog: Boolean = false,
    val addName: String = "",
    val addCommand: String = "",
    val addUrl: String = "",
    /** Request headers for a remote OpenCode server, one `Name: value` per line. */
    val addHeaders: String = "",
    /** The server being edited, or null when the dialog adds a new one. */
    val editingName: String? = null,
    /** Environment of a local OpenCode server, one `NAME=value` per line. */
    val addEnvironment: String = "",
    /**
     * The saved environment of the server being edited. While [addEnvironment] still reads as it
     * was filled in, this is saved back as is, so a value with a line break or edge spaces survives.
     */
    val editingEnvironment: Map<String, String> = emptyMap(),
    val isAdding: Boolean = false,
    /** Whether a remote server can carry request headers (OpenCode only). */
    val supportsHeaders: Boolean = false,
    /** Servers the app saved, which can be edited and removed. */
    val savedServers: Set<String> = emptySet(),
    val supportsOAuth: Boolean = false,
    val oauthServerName: String? = null,
    val oauthCode: String = "",
    val isAuthenticating: Boolean = false,
    /**
     * Whether connecting and disconnecting a configured server means anything here.
     *
     * Claude Code and Antigravity both connect to every server they know about, so they offer
     * removal instead of a live toggle.
     */
    val supportsConnectToggle: Boolean = true,
)

/**
 * MCP servers for one agent.
 *
 * Each agent keeps its own server list, so this deliberately does not follow the chat's selected
 * runtime: the screen is reached from that agent's settings and must configure that agent.
 */
class McpViewModel(
    private val backendProvider: (LocalAgent) -> OpenCodeBackend?,
    private val agent: LocalAgent = LocalAgent.OPEN_CODE,
    private val authNotRemovedMessage: String = "Authentication was not removed",
    private val authFailedTemplate: String = "Authentication failed: %1\$s",
    private val invalidHeaderTemplate: String = "Each header needs a name and a value, like Authorization: Bearer abc123. Check: %1\$s",
    private val invalidEnvironmentTemplate: String = "Each variable needs a name, like API_KEY=abc123. Check: %1\$s",
) : ViewModel() {
    constructor(
        registry: RuntimeRegistry,
        agent: LocalAgent = LocalAgent.OPEN_CODE,
        authNotRemovedMessage: String = "Authentication was not removed",
        authFailedTemplate: String = "Authentication failed: %1\$s",
        invalidHeaderTemplate: String = "Each header needs a name and a value, like Authorization: Bearer abc123. Check: %1\$s",
        invalidEnvironmentTemplate: String = "Each variable needs a name, like API_KEY=abc123. Check: %1\$s",
    ) : this(registry::targetFor, agent, authNotRemovedMessage, authFailedTemplate, invalidHeaderTemplate, invalidEnvironmentTemplate)

    private val _state =
        MutableStateFlow(
            McpUiState(
                supportsConnectToggle = agent !in setOf(LocalAgent.CLAUDE_CODE, LocalAgent.ANTIGRAVITY, LocalAgent.CODEX),
                supportsOAuth = agent == LocalAgent.OPEN_CODE,
                supportsHeaders = agent == LocalAgent.OPEN_CODE,
            ),
        )
    val state: StateFlow<McpUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val backend = backendProvider(agent) ?: return
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            runCatching { backend.mcpServers() }
                .onSuccess { servers ->
                    // Read after the list call: that call is what lets a remote target detect its
                    // protocol, and an OpenCode V2 server has no MCP OAuth endpoints to offer.
                    val oauthOffered = (backend as? RuntimeTarget)?.capabilities?.mcpOAuth != false
                    val saved = savedServerNames(backend, servers)
                    _state.update {
                        it.copy(
                            servers = servers,
                            savedServers = saved,
                            isLoading = false,
                            supportsOAuth = agent == LocalAgent.OPEN_CODE && oauthOffered,
                        )
                    }
                }
                .onFailure { e ->
                    _state.update { it.copy(error = e.message, isLoading = false) }
                }
        }
    }

    fun connect(name: String) {
        val backend = backendProvider(agent) ?: return
        viewModelScope.launch {
            runCatching { backend.connectMcpServer(name) }
                .onSuccess { refresh() }
                .onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    /** Disconnects an OpenCode server, or deletes a Claude Code one — see [McpUiState.supportsConnectToggle]. */
    fun disconnect(name: String) {
        val backend = backendProvider(agent) ?: return
        viewModelScope.launch {
            runCatching {
                (backend as? ClaudeCodeTarget)?.removeMcpServer(name) ?: backend.disconnectMcpServer(name)
            }
                .onSuccess { refresh() }
                .onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    /** Deletes a server the app saved, so it does not come back after a restart. */
    fun remove(name: String) {
        val saved = savedStore(backendProvider(agent) ?: return) ?: return
        viewModelScope.launch {
            runCatching { saved.removeMcpServer(name) }
                .onSuccess { refresh() }
                .onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    /** Opens the dialog prefilled with the saved definition of [name]. */
    fun startEdit(name: String) {
        val saved = savedStore(backendProvider(agent) ?: return) ?: return
        viewModelScope.launch {
            runCatching { saved.savedMcpServer(name) }
                .onSuccess { spec ->
                    if (spec == null) {
                        refresh()
                        return@onSuccess
                    }
                    _state.update {
                        it.copy(
                            showAddDialog = true,
                            editingName = spec.name,
                            addEnvironment = environmentText(spec.env),
                            editingEnvironment = spec.env,
                            addName = spec.name,
                            addUrl = spec.url.orEmpty(),
                            addCommand = spec.command?.let(::joinCommand).orEmpty(),
                            addHeaders = spec.headers.entries.joinToString("\n") { (key, value) -> "$key: $value" },
                        )
                    }
                }
                .onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    fun removeAuth(name: String) {
        val backend = backendProvider(agent) ?: return
        if (!_state.value.supportsOAuth || _state.value.isAuthenticating) return
        _state.update { it.copy(isAuthenticating = true, error = null) }
        viewModelScope.launch {
            runCatching { backend.removeMcpAuth(name) }
                .onSuccess { result ->
                    _state.update { it.copy(isAuthenticating = false) }
                    if (result.success) refresh() else _state.update { it.copy(error = authNotRemovedMessage) }
                }
                .onFailure { e -> _state.update { it.copy(error = e.message, isAuthenticating = false) } }
        }
    }

    fun startAuth(
        name: String,
        onAuthorizationUrl: (String) -> Unit,
    ) {
        val backend = backendProvider(agent) ?: return
        if (!_state.value.supportsOAuth || _state.value.isAuthenticating) return
        _state.update { it.copy(isAuthenticating = true, error = null) }
        viewModelScope.launch {
            runCatching { backend.mcpAuth(name) }
                .onSuccess { auth ->
                    runCatching { onAuthorizationUrl(auth.authorizationUrl) }
                        .onSuccess {
                            _state.update {
                                it.copy(
                                    oauthServerName = name,
                                    oauthCode = "",
                                    isAuthenticating = false,
                                )
                            }
                        }.onFailure { error ->
                            _state.update { it.copy(error = error.message, isAuthenticating = false) }
                        }
                }.onFailure { error ->
                    _state.update { it.copy(error = error.message, isAuthenticating = false) }
                }
        }
    }

    fun updateOAuthCode(value: String) {
        _state.update { it.copy(oauthCode = value) }
    }

    fun completeAuth() {
        val backend = backendProvider(agent) ?: return
        val current = _state.value
        val name = current.oauthServerName ?: return
        val code = current.oauthCode.trim()
        if (code.isEmpty() || current.isAuthenticating) return
        _state.update { it.copy(isAuthenticating = true, error = null) }
        viewModelScope.launch {
            runCatching { backend.mcpAuthCallback(name, code) }
                .onSuccess { status ->
                    if (status.status == "connected") {
                        _state.update {
                            it.copy(
                                oauthServerName = null,
                                oauthCode = "",
                                isAuthenticating = false,
                            )
                        }
                        refresh()
                    } else {
                        _state.update {
                            it.copy(
                                error = status.error ?: authFailedTemplate.format(status.status),
                                isAuthenticating = false,
                            )
                        }
                    }
                }.onFailure { error ->
                    _state.update { it.copy(error = error.message, isAuthenticating = false) }
                }
        }
    }

    fun dismissAuth() {
        if (_state.value.isAuthenticating) return
        _state.update { it.copy(oauthServerName = null, oauthCode = "") }
    }

    fun showAddDialog() {
        _state.update {
            it.copy(
                showAddDialog = true,
                editingName = null,
                addEnvironment = "",
                editingEnvironment = emptyMap(),
                addName = "",
                addCommand = "",
                addUrl = "",
                addHeaders = "",
            )
        }
    }

    fun dismissAddDialog() {
        _state.update { it.copy(showAddDialog = false, editingName = null, addEnvironment = "", editingEnvironment = emptyMap()) }
    }

    fun updateAddHeaders(value: String) {
        _state.update { it.copy(addHeaders = value) }
    }

    fun updateAddEnvironment(value: String) {
        _state.update { it.copy(addEnvironment = value) }
    }

    fun updateAddName(value: String) {
        _state.update { it.copy(addName = value) }
    }

    fun updateAddCommand(value: String) {
        _state.update { it.copy(addCommand = value) }
    }

    fun updateAddUrl(value: String) {
        _state.update { it.copy(addUrl = value) }
    }

    fun addServer() {
        val backend = backendProvider(agent) ?: return
        val current = _state.value
        if (current.addName.isBlank() || (current.addCommand.isBlank() && current.addUrl.isBlank())) return
        val headers =
            if (current.supportsHeaders && current.addUrl.isNotBlank()) {
                parseEntries(current.addHeaders, ':').getOrElse { e ->
                    _state.update { it.copy(error = invalidHeaderTemplate.format(e.message)) }
                    return
                }
            } else {
                emptyMap()
            }
        val environment =
            if (current.supportsHeaders && current.addUrl.isBlank()) {
                parseEnvironment(current.addEnvironment, current.editingEnvironment).getOrElse { e ->
                    _state.update { it.copy(error = invalidEnvironmentTemplate.format(e.message)) }
                    return
                }
            } else {
                emptyMap()
            }
        viewModelScope.launch {
            _state.update { it.copy(isAdding = true) }
            val config =
                buildJsonObject {
                    if (current.addUrl.isNotBlank()) {
                        put("type", "remote")
                        put("url", current.addUrl.trim())
                        if (headers.isNotEmpty()) put("headers", buildJsonObject { headers.forEach { (key, value) -> put(key, value) } })
                    } else if (current.addCommand.isNotBlank()) {
                        put("type", "local")
                        put("command", buildJsonArray { commandParts(current.addCommand).forEach(::add) })
                        if (environment.isNotEmpty()) {
                            put("environment", buildJsonObject { environment.forEach { (key, value) -> put(key, value) } })
                        }
                    }
                }
            val body =
                if (agent == LocalAgent.OPEN_CODE) {
                    buildJsonObject {
                        put("name", current.addName.trim())
                        put("config", config)
                    }
                } else {
                    buildJsonObject {
                        put("name", current.addName.trim())
                        if (current.addUrl.isNotBlank()) {
                            put("type", "remote")
                            put("url", current.addUrl.trim())
                        } else if (current.addCommand.isNotBlank()) {
                            put("type", "local")
                            put("command", current.addCommand.trim())
                        }
                    }
                }
            runCatching { backend.addMcpServer(body) }
                .onSuccess {
                    _state.update {
                        it.copy(
                            showAddDialog = false,
                            isAdding = false,
                            editingName = null,
                            addEnvironment = "",
                            editingEnvironment = emptyMap(),
                        )
                    }
                    refresh()
                }
                .onFailure { e ->
                    _state.update { it.copy(error = e.message, isAdding = false) }
                }
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    private fun savedStore(backend: OpenCodeBackend): SavedMcpServers? =
        (backend as? SavedMcpServers)?.takeIf { agent == LocalAgent.OPEN_CODE && it.savesMcpServers }

    private suspend fun savedServerNames(
        backend: OpenCodeBackend,
        servers: List<McpServer>,
    ): Set<String> {
        val saved = savedStore(backend) ?: return emptySet()
        return servers
            .map(McpServer::name)
            .filter { it !in AgentMcpConfig.BUILT_IN }
            .filterTo(mutableSetOf()) { name -> runCatching { saved.savedMcpServer(name) }.getOrNull() != null }
    }

    /** The inverse of [commandParts]: quotes only the arguments that need it. */
    private fun joinCommand(parts: List<String>): String =
        parts.joinToString(" ") { part ->
            if (part.isNotEmpty() && part.none { it.isWhitespace() || it in SHELL_QUOTES }) {
                part
            } else {
                "'" + part.replace("'", "'\"'\"'") + "'"
            }
        }

    private fun commandParts(command: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false

        fun finishPart() {
            if (current.isNotEmpty()) {
                parts += current.toString()
                current.clear()
            }
        }

        command.trim().forEach { character ->
            when {
                escaped -> {
                    current.append(character)
                    escaped = false
                }
                character == '\\' && quote != '\'' -> escaped = true
                quote != null && character == quote -> quote = null
                quote == null && (character == '\'' || character == '"') -> quote = character
                quote == null && character.isWhitespace() -> finishPart()
                else -> current.append(character)
            }
        }
        if (escaped) current.append('\\')
        finishPart()
        return parts
    }

    private companion object {
        /** Characters [commandParts] treats specially, so an argument holding one must be quoted. */
        const val SHELL_QUOTES = "\"'\\"
    }
}

/** The dialog's text for [environment], one `NAME=value` per line. */
private fun environmentText(environment: Map<String, String>): String =
    environment.entries.joinToString("\n") { (key, value) -> "$key=$value" }

/**
 * Reads one entry per line, split at the first [separator]: `Name: value` headers or
 * `NAME=value` environment variables. A line without a name, with a space in the name, or (for
 * headers) without a value fails with that line as the message. An environment value may be
 * empty.
 */
private fun parseEntries(
    text: String,
    separator: Char,
): Result<Map<String, String>> =
    runCatching {
        text.lines().map(String::trim).filter(String::isNotEmpty).associate { line ->
            val index = line.indexOf(separator)
            val key = if (index > 0) line.substring(0, index).trim() else ""
            val value = if (index > 0) line.substring(index + 1).trim() else ""
            val valueMissing = separator == ':' && value.isEmpty()
            if (key.isEmpty() || valueMissing || key.any { it.isWhitespace() }) throw IllegalArgumentException(line)
            key to value
        }
    }

/**
 * Reads the environment field of a server whose saved environment is [saved]. The text is one
 * `NAME=value` per line, but a saved value can hold a line break or edge spaces that such a line
 * cannot: each saved entry still written out exactly as it was filled in is kept as saved, and only
 * the rest of the text is read line by line.
 */
private fun parseEnvironment(
    text: String,
    saved: Map<String, String>,
): Result<Map<String, String>> {
    var rest = "\n$text\n"
    val kept = linkedMapOf<String, String>()
    saved.forEach { (key, value) ->
        val written = "\n$key=$value\n"
        if (rest.contains(written)) {
            rest = rest.replaceFirst(written, "\n")
            kept[key] = value
        }
    }
    return parseEntries(rest, '=').map { typed -> kept + typed }
}
