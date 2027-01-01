package com.yugahashimoto.andcode.data.connection

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yugahashimoto.andcode.core.api.PullRequestRef
import com.yugahashimoto.andcode.data.repository.PullRequestSessionStore
import com.yugahashimoto.andcode.data.repository.UnreadSessionStore
import com.yugahashimoto.andcode.data.repository.decodeSessionPullRequests
import com.yugahashimoto.andcode.data.repository.encodeSessionPullRequests
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.data.settings.SetupGuideProgress
import com.yugahashimoto.andcode.feature.actions.ProjectActionTrustStore
import com.yugahashimoto.andcode.feature.chat.RunningSessionStore
import com.yugahashimoto.andcode.feature.wakeword.WakeWordGrammar
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.local.AdbConnectionStore

class SecureSettingsRepository(context: Context) :
    RuntimeConnectionStore,
    UnreadSessionStore,
    RunningSessionStore,
    PullRequestSessionStore,
    AdbConnectionStore,
    ProjectActionTrustStore {
    // Never throws: this runs in AndCodeApplication.onCreate, where a Keystore failure would crash
    // the app on every launch. See EncryptedPreferences for how an unusable Keystore is handled.
    private val preferences: SharedPreferences = EncryptedPreferences.open(context, PREFS_NAME)

    @Synchronized
    override fun connections(): List<ConnectionProfile> =
        runCatching {
            ConnectionProfileCodec.decode(preferences.getString(KEY_CONNECTIONS, "[]").orEmpty())
        }.getOrDefault(emptyList())

    @Synchronized
    override fun upsertConnection(profile: ConnectionProfile) {
        val updated = connections().filterNot { it.id == profile.id } + profile
        preferences.edit().putString(KEY_CONNECTIONS, ConnectionProfileCodec.encode(updated)).apply()
        if (selectedConnectionId.isNullOrBlank()) selectedConnectionId = profile.id
    }

    @Synchronized
    override fun deleteConnection(id: String) {
        val updated = connections().filterNot { it.id == id }
        preferences.edit().putString(KEY_CONNECTIONS, ConnectionProfileCodec.encode(updated)).apply()
        if (selectedConnectionId == id) selectedConnectionId = updated.firstOrNull()?.id
    }

    var selectedConnectionId: String?
        get() = preferences.getString(KEY_SELECTED_CONNECTION, null)
        set(value) = preferences.edit().putString(KEY_SELECTED_CONNECTION, value).apply()

    override var selectedRuntimeId: String?
        get() = selectedConnectionId
        set(value) {
            selectedConnectionId = value
        }

    fun selectedConnection(): ConnectionProfile? = selectedConnectionId?.let { selected -> connections().firstOrNull { it.id == selected } }

    @Synchronized
    override fun saveConnectedPort(port: Int) {
        preferences.edit().remove(KEY_ADB_MANUAL_DISCONNECT).putInt(KEY_ADB_CONNECTION_PORT, port).apply()
    }

    @Synchronized
    override fun loadConnectedPort(): Int? =
        if (preferences.contains(KEY_ADB_CONNECTION_PORT)) {
            preferences.getInt(KEY_ADB_CONNECTION_PORT, 0)
        } else {
            null
        }

    @Synchronized
    override fun manuallyDisconnectedPort(): Int? = preferences.getInt(KEY_ADB_MANUAL_DISCONNECT, 0).takeIf { it > 0 }

    @Synchronized
    override fun resumeObservation() {
        preferences.edit().remove(KEY_ADB_MANUAL_DISCONNECT).apply()
    }

    @Synchronized
    override fun markDisconnected(port: Int) {
        preferences.edit().remove(KEY_ADB_CONNECTION_PORT).putInt(KEY_ADB_MANUAL_DISCONNECT, port).apply()
    }

    var ttsEnabled: Boolean
        get() = preferences.getBoolean(KEY_TTS_ENABLED, true)
        set(value) = preferences.edit().putBoolean(KEY_TTS_ENABLED, value).apply()

    var ttsProvider: String
        get() = preferences.getString(KEY_TTS_PROVIDER, "android") ?: "android"
        set(value) = preferences.edit().putString(KEY_TTS_PROVIDER, value).apply()

    var ttsAndroidEngine: String?
        get() = preferences.getString(KEY_TTS_ANDROID_ENGINE, null)
        set(value) = preferences.edit().putString(KEY_TTS_ANDROID_ENGINE, value).apply()

    var ttsSpeechRate: Float
        get() = preferences.getFloat(KEY_TTS_SPEECH_RATE, 1.0f)
        set(value) = preferences.edit().putFloat(KEY_TTS_SPEECH_RATE, value).apply()

    var ttsPitch: Float
        get() = preferences.getFloat(KEY_TTS_PITCH, 1.0f)
        set(value) = preferences.edit().putFloat(KEY_TTS_PITCH, value).apply()

    var ttsOpenAiApiKey: String
        get() = preferences.getString(KEY_TTS_OPENAI_API_KEY, "").orEmpty()
        set(value) = preferences.edit().putString(KEY_TTS_OPENAI_API_KEY, value).apply()

    var ttsOpenAiVoice: String
        get() = preferences.getString(KEY_TTS_OPENAI_VOICE, "alloy") ?: "alloy"
        set(value) = preferences.edit().putString(KEY_TTS_OPENAI_VOICE, value).apply()

    var ttsOpenAiModel: String
        get() = preferences.getString(KEY_TTS_OPENAI_MODEL, "gpt-4o-mini-tts") ?: "gpt-4o-mini-tts"
        set(value) = preferences.edit().putString(KEY_TTS_OPENAI_MODEL, value).apply()

    var ttsElevenLabsApiKey: String
        get() = preferences.getString(KEY_TTS_ELEVENLABS_API_KEY, "").orEmpty()
        set(value) = preferences.edit().putString(KEY_TTS_ELEVENLABS_API_KEY, value).apply()

    var ttsElevenLabsVoiceId: String
        get() = preferences.getString(KEY_TTS_ELEVENLABS_VOICE_ID, "").orEmpty()
        set(value) = preferences.edit().putString(KEY_TTS_ELEVENLABS_VOICE_ID, value).apply()

    var ttsElevenLabsModel: String
        get() = preferences.getString(KEY_TTS_ELEVENLABS_MODEL, "eleven_multilingual_v2") ?: "eleven_multilingual_v2"
        set(value) = preferences.edit().putString(KEY_TTS_ELEVENLABS_MODEL, value).apply()

    // On by default: being unable to stop a long answer without reaching for the screen is the
    // problem this exists to solve, and it costs nothing when the wake word is switched off.
    var ttsBargeInEnabled: Boolean
        get() = preferences.getBoolean(KEY_TTS_BARGE_IN_ENABLED, true)
        set(value) = preferences.edit().putBoolean(KEY_TTS_BARGE_IN_ENABLED, value).apply()

    var continuousConversation: Boolean
        get() = preferences.getBoolean(KEY_CONTINUOUS_CONVERSATION, false)
        set(value) = preferences.edit().putBoolean(KEY_CONTINUOUS_CONVERSATION, value).apply()

    var wakeWordEnabled: Boolean
        get() = preferences.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()

    /** Free text now: the recogniser is constrained to whatever this says rather than to a
     * phrase someone trained a network for in advance. */
    var wakeWordPhrase: String
        get() = preferences.getString(KEY_WAKE_WORD_PHRASE, null) ?: WakeWordGrammar.DEFAULT_PHRASE
        set(value) = preferences.edit().putString(KEY_WAKE_WORD_PHRASE, value).apply()

    /** How sure the recogniser has to be. Higher is harder to trigger. */
    var wakeWordSensitivity: Float
        get() = preferences.getFloat(KEY_WAKE_WORD_SENSITIVITY, 0.7f)
        set(value) = preferences.edit().putFloat(KEY_WAKE_WORD_SENSITIVITY, value).apply()

    /** Which downloaded speech model listens, as a [com.yugahashimoto.andcode.feature.wakeword.VoskModelLanguage] id. */
    var wakeWordModelLanguage: String?
        get() = preferences.getString(KEY_WAKE_WORD_MODEL_LANGUAGE, null)
        set(value) = preferences.edit().putString(KEY_WAKE_WORD_MODEL_LANGUAGE, value).apply()

    var autoAcceptPermissions: Boolean
        get() = preferences.getBoolean(KEY_AUTO_ACCEPT_PERMISSIONS, false)
        set(value) = preferences.edit().putBoolean(KEY_AUTO_ACCEPT_PERMISSIONS, value).apply()

    /** Gentle vibrations on send, approvals, saves and long-presses; on unless the user turns them off. */
    var hapticsEnabled: Boolean
        get() = preferences.getBoolean(KEY_HAPTICS_ENABLED, true)
        set(value) = preferences.edit().putBoolean(KEY_HAPTICS_ENABLED, value).apply()

    var selectedProviderId: String?
        get() = preferences.getString(KEY_PROVIDER_ID, null)
        set(value) = preferences.edit().putString(KEY_PROVIDER_ID, value).apply()

    var selectedModelId: String?
        get() = preferences.getString(KEY_MODEL_ID, null)
        set(value) = preferences.edit().putString(KEY_MODEL_ID, value).apply()

    var selectedAgentId: String?
        get() = preferences.getString(KEY_AGENT_ID, null)
        set(value) = preferences.edit().putString(KEY_AGENT_ID, value).apply()

    var favoriteModelKeys: Set<String>
        get() = preferences.getStringSet(KEY_FAVORITE_MODELS, emptySet()).orEmpty()
        set(value) = preferences.edit().putStringSet(KEY_FAVORITE_MODELS, value).apply()

    var pinnedSessionIds: Set<String>
        get() = preferences.getStringSet(KEY_PINNED_SESSIONS, emptySet()).orEmpty()
        set(value) = preferences.edit().putStringSet(KEY_PINNED_SESSIONS, value).apply()

    /** When each chat was last restored from the Archive, stored as `<epoch ms>:<session id>` entries. */
    var restoredSessionTimes: Map<String, Long>
        get() =
            preferences.getStringSet(KEY_RESTORED_SESSIONS, emptySet()).orEmpty().mapNotNull { entry ->
                val millis = entry.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
                entry.substringAfter(':').takeIf { it.isNotEmpty() }?.let { it to millis }
            }.toMap()
        set(value) =
            preferences.edit().putStringSet(KEY_RESTORED_SESSIONS, value.map { (id, millis) -> "$millis:$id" }.toSet()).apply()

    var recentModelKeys: List<String>
        get() =
            preferences.getString(KEY_RECENT_MODELS, null)
                ?.split('\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        set(value) {
            preferences.edit()
                .putString(KEY_RECENT_MODELS, value.take(MAX_RECENT_MODELS).joinToString("\n"))
                .apply()
        }

    /** Backup models in the order they are tried (#1081), as `runtimeId|providerId/modelId` lines. */
    var backupModelKeys: List<String>
        get() =
            preferences.getString(KEY_BACKUP_MODELS, null)
                ?.split('\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        set(value) = preferences.edit().putString(KEY_BACKUP_MODELS, value.joinToString("\n")).apply()

    var hiddenModelKeys: Set<String>
        get() = preferences.getStringSet(KEY_HIDDEN_MODELS, emptySet()).orEmpty()
        set(value) = preferences.edit().putStringSet(KEY_HIDDEN_MODELS, value).apply()

    var providerApiKeys: Map<String, String>
        get() = providerApiKeys()
        set(value) {
            preferences.edit()
                .putString(
                    KEY_PROVIDER_API_KEYS,
                    com.yugahashimoto.andcode.runtime.local.LocalProviderCredentialStore.encodeMap(value),
                )
                .apply()
        }

    fun providerApiKeys(): Map<String, String> =
        com.yugahashimoto.andcode.runtime.local.LocalProviderCredentialStore.decodeMap(
            preferences.getString(KEY_PROVIDER_API_KEYS, null),
        )

    val hasManagedProviderApiKeyIds: Boolean
        get() = preferences.contains(KEY_MANAGED_PROVIDER_API_KEY_IDS)

    var managedProviderApiKeyIds: Set<String>
        get() =
            preferences.getStringSet(KEY_MANAGED_PROVIDER_API_KEY_IDS, emptySet())
                .orEmpty()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
        set(value) {
            preferences.edit()
                .putStringSet(
                    KEY_MANAGED_PROVIDER_API_KEY_IDS,
                    value.map(String::trim).filter(String::isNotEmpty).toSet(),
                )
                .apply()
        }

    var customProviders: List<com.yugahashimoto.andcode.runtime.local.CustomProviderDefinition>
        get() =
            com.yugahashimoto.andcode.runtime.local.CustomProviderStore.decodeList(
                preferences.getString(KEY_CUSTOM_PROVIDERS, null),
            )
        set(value) {
            preferences.edit()
                .putString(
                    KEY_CUSTOM_PROVIDERS,
                    com.yugahashimoto.andcode.runtime.local.CustomProviderStore.encodeList(value),
                )
                .apply()
        }

    var syncedCustomProviderIds: Set<String>
        get() =
            preferences.getStringSet(KEY_SYNCED_CUSTOM_PROVIDER_IDS, emptySet())
                .orEmpty()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
        set(value) {
            preferences.edit()
                .putStringSet(
                    KEY_SYNCED_CUSTOM_PROVIDER_IDS,
                    value.map(String::trim).filter(String::isNotEmpty).toSet(),
                )
                .apply()
        }

    var syncedCustomProviderModelIds: Map<String, Set<String>>
        get() =
            com.yugahashimoto.andcode.runtime.local.CustomProviderStore.decodeSyncedModels(
                preferences.getString(KEY_SYNCED_CUSTOM_PROVIDER_MODEL_IDS, null),
            )
        set(value) {
            preferences.edit()
                .putString(
                    KEY_SYNCED_CUSTOM_PROVIDER_MODEL_IDS,
                    com.yugahashimoto.andcode.runtime.local.CustomProviderStore.encodeSyncedModels(value),
                )
                .apply()
        }

    var assistantRuntimeId: String?
        get() = preferences.getString(KEY_ASSISTANT_RUNTIME_ID, null)
        set(value) = preferences.edit().putString(KEY_ASSISTANT_RUNTIME_ID, value).apply()

    var assistantWorkspacePath: String?
        get() = preferences.getString(KEY_ASSISTANT_WORKSPACE_PATH, null)
        set(value) = preferences.edit().putString(KEY_ASSISTANT_WORKSPACE_PATH, value).apply()

    /**
     * Model the voice assistant talks to, independent of the chat's own pick.
     *
     * Null means "whatever the chat is using". The assistant can be pointed at another agent than
     * the one open in the chat, and reusing [selectedModelId] then sent that agent a model it does
     * not serve.
     */
    var assistantProviderId: String?
        get() = preferences.getString(KEY_ASSISTANT_PROVIDER_ID, null)
        set(value) = preferences.edit().putString(KEY_ASSISTANT_PROVIDER_ID, value).apply()

    var assistantModelId: String?
        get() = preferences.getString(KEY_ASSISTANT_MODEL_ID, null)
        set(value) = preferences.edit().putString(KEY_ASSISTANT_MODEL_ID, value).apply()

    var safWorkspaceUris: List<String>
        get() =
            preferences.getString(KEY_SAF_WORKSPACE_URIS, null)
                ?.split('\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        set(value) {
            preferences.edit()
                .putString(KEY_SAF_WORKSPACE_URIS, value.joinToString("\n"))
                .apply()
        }

    var projectPaths: List<String>
        get() =
            preferences.getString(KEY_PROJECT_PATHS, null)
                ?.split('\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        set(value) {
            preferences.edit()
                .putString(KEY_PROJECT_PATHS, value.joinToString("\n"))
                .apply()
        }

    /**
     * Workspace folders the user removed from the list.
     *
     * Remembered because most rows are not registrations: the runtimes report a folder from their
     * own chat history and from what is on disk, so a removal that only cleared [projectPaths] was
     * undone by the next refresh. Registering a path again — importing or cloning into it — clears
     * it from here.
     */
    var hiddenWorkspacePaths: List<String>
        get() =
            preferences.getString(KEY_HIDDEN_WORKSPACE_PATHS, null)
                ?.split('\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        set(value) {
            preferences.edit()
                .putString(KEY_HIDDEN_WORKSPACE_PATHS, value.joinToString("\n"))
                .apply()
        }

    /** True once the user has completed (or explicitly skipped) first-run onboarding. */
    var onboardingCompleted: Boolean
        get() = preferences.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = preferences.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    /** Where the setup guide was left (#957), or null when it was finished, left or never opened. */
    var setupGuideProgress: SetupGuideProgress?
        get() {
            val step = preferences.getInt(KEY_SETUP_GUIDE_STEP, 0).takeIf { it > 0 } ?: return null
            return SetupGuideProgress(
                step = step,
                agentIds = preferences.getStringSet(KEY_SETUP_GUIDE_AGENTS, null).orEmpty().toSet(),
                fullDevelopmentTools = preferences.getBoolean(KEY_SETUP_GUIDE_FULL_TOOLS, false),
            )
        }
        set(value) {
            val editor = preferences.edit()
            if (value == null) {
                editor.remove(KEY_SETUP_GUIDE_STEP).remove(KEY_SETUP_GUIDE_AGENTS).remove(KEY_SETUP_GUIDE_FULL_TOOLS)
            } else {
                editor
                    .putInt(KEY_SETUP_GUIDE_STEP, value.step)
                    .putStringSet(KEY_SETUP_GUIDE_AGENTS, value.agentIds)
                    .putBoolean(KEY_SETUP_GUIDE_FULL_TOOLS, value.fullDevelopmentTools)
            }
            editor.apply()
        }

    /** Chats that finished without being read, kept across restarts for the drawer markers. */
    override var unreadSessionIds: Set<String>
        get() =
            preferences
                .getStringSet(KEY_UNREAD_SESSIONS, emptySet())
                .orEmpty()
                .filter { it.isNotBlank() }
                .toSet()
        set(value) {
            preferences
                .edit()
                .putStringSet(KEY_UNREAD_SESSIONS, value.filter { it.isNotBlank() }.toSet())
                .apply()
        }

    /** Chats mid-run right now, so a process killed during a run can be explained on next start. */
    override var runningSessionIds: Set<String>
        get() =
            preferences
                .getStringSet(KEY_RUNNING_SESSIONS, emptySet())
                .orEmpty()
                .filter { it.isNotBlank() }
                .toSet()
        set(value) {
            preferences
                .edit()
                .putStringSet(KEY_RUNNING_SESSIONS, value.filter { it.isNotBlank() }.toSet())
                .apply()
        }

    var githubToken: String?
        get() = preferences.getString(KEY_GITHUB_TOKEN, null)
        set(value) = preferences.edit().putString(KEY_GITHUB_TOKEN, value).apply()

    var githubLogin: String?
        get() = preferences.getString(KEY_GITHUB_LOGIN, null)
        set(value) = preferences.edit().putString(KEY_GITHUB_LOGIN, value).apply()

    /**
     * Pull requests each chat linked, kept so the drawer keeps its badge across restarts. Stored as
     * one `chatId<TAB>owner/repo#number` line per link; see [encodeSessionPullRequests].
     */
    override var sessionPullRequests: Map<String, List<PullRequestRef>>
        get() = decodeSessionPullRequests(preferences.getString(KEY_SESSION_PULL_REQUESTS, null))
        set(value) = preferences.edit().putString(KEY_SESSION_PULL_REQUESTS, encodeSessionPullRequests(value)).apply()

    var githubStarPromptShown: Boolean
        get() = preferences.getBoolean(KEY_GITHUB_STAR_PROMPT_SHOWN, false)
        set(value) = preferences.edit().putBoolean(KEY_GITHUB_STAR_PROMPT_SHOWN, value).apply()

    var githubStarPromptDeferred: Boolean
        get() = preferences.getBoolean(KEY_GITHUB_STAR_PROMPT_DEFERRED, false)
        set(value) = preferences.edit().putBoolean(KEY_GITHUB_STAR_PROMPT_DEFERRED, value).apply()

    var githubStarSecondPromptShown: Boolean
        get() = preferences.getBoolean(KEY_GITHUB_STAR_SECOND_PROMPT_SHOWN, false)
        set(value) = preferences.edit().putBoolean(KEY_GITHUB_STAR_SECOND_PROMPT_SHOWN, value).apply()

    var githubStarThankYouShown: Boolean
        get() = preferences.getBoolean(KEY_GITHUB_STAR_THANK_YOU_SHOWN, false)
        set(value) = preferences.edit().putBoolean(KEY_GITHUB_STAR_THANK_YOU_SHOWN, value).apply()

    var githubStarredCache: Boolean?
        get() = if (preferences.contains(KEY_GITHUB_STARRED_CACHE)) preferences.getBoolean(KEY_GITHUB_STARRED_CACHE, false) else null
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_GITHUB_STARRED_CACHE) else editor.putBoolean(KEY_GITHUB_STARRED_CACHE, value)
            editor.apply()
        }

    var githubStarStatusCheckedAt: Long
        get() = preferences.getLong(KEY_GITHUB_STAR_STATUS_CHECKED_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_GITHUB_STAR_STATUS_CHECKED_AT, value).apply()

    var githubStarCountCache: Int?
        get() = if (preferences.contains(KEY_GITHUB_STAR_COUNT_CACHE)) preferences.getInt(KEY_GITHUB_STAR_COUNT_CACHE, 0) else null
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_GITHUB_STAR_COUNT_CACHE) else editor.putInt(KEY_GITHUB_STAR_COUNT_CACHE, value)
            editor.apply()
        }

    var githubStarCountCheckedAt: Long
        get() = preferences.getLong(KEY_GITHUB_STAR_COUNT_CHECKED_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_GITHUB_STAR_COUNT_CHECKED_AT, value).apply()

    var theme: String
        get() = preferences.getString(KEY_THEME, "dark") ?: "dark"
        set(value) = preferences.edit().putString(KEY_THEME, value).apply()

    var uiFontSize: Int
        get() = preferences.getInt(KEY_UI_FONT_SIZE, 16)
        set(value) = preferences.edit().putInt(KEY_UI_FONT_SIZE, value).apply()

    var codeFontSize: Int
        get() = preferences.getInt(KEY_CODE_FONT_SIZE, 12)
        set(value) = preferences.edit().putInt(KEY_CODE_FONT_SIZE, value).apply()

    var syntaxTheme: String
        get() = preferences.getString(KEY_SYNTAX_THEME, "one-dark") ?: "one-dark"
        set(value) = preferences.edit().putString(KEY_SYNTAX_THEME, value).apply()

    var toolCallDetailLevel: String
        get() = preferences.getString(KEY_TOOL_CALL_DETAIL_LEVEL, "detailed") ?: "detailed"
        set(value) = preferences.edit().putString(KEY_TOOL_CALL_DETAIL_LEVEL, value).apply()

    var autoExpandReasoning: Boolean
        get() = preferences.getBoolean(KEY_AUTO_EXPAND_REASONING, false)
        set(value) = preferences.edit().putBoolean(KEY_AUTO_EXPAND_REASONING, value).apply()

    /**
     * Codex fast mode: null follows each model's own default, true or false is an explicit choice.
     * Stored as a removable key so "never chosen" and "chosen" stay distinct across restarts.
     */
    var codexFastMode: Boolean?
        get() = if (preferences.contains(KEY_CODEX_FAST_MODE)) preferences.getBoolean(KEY_CODEX_FAST_MODE, false) else null
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_CODEX_FAST_MODE) else editor.putBoolean(KEY_CODEX_FAST_MODE, value)
            editor.apply()
        }

    var sendBehavior: String
        get() = preferences.getString(KEY_SEND_BEHAVIOR, "auto") ?: "auto"
        set(value) = preferences.edit().putString(KEY_SEND_BEHAVIOR, value).apply()

    var enterToSend: Boolean
        get() = preferences.getBoolean(KEY_ENTER_TO_SEND, false)
        set(value) = preferences.edit().putBoolean(KEY_ENTER_TO_SEND, value).apply()

    var sidebarGrouping: String
        get() = preferences.getString(KEY_SIDEBAR_GROUPING, "project") ?: "project"
        set(value) = preferences.edit().putString(KEY_SIDEBAR_GROUPING, value).apply()

    var workspaceTitleSource: String
        get() = preferences.getString(KEY_WORKSPACE_TITLE_SOURCE, "title") ?: "title"
        set(value) = preferences.edit().putString(KEY_WORKSPACE_TITLE_SOURCE, value).apply()

    var language: String
        get() = preferences.getString(KEY_LANGUAGE, "system") ?: "system"
        set(value) = preferences.edit().putString(KEY_LANGUAGE, value).apply()

    var liveTranscriptEnabled: Boolean
        get() = preferences.getBoolean(KEY_LIVE_TRANSCRIPT_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_LIVE_TRANSCRIPT_ENABLED, value).apply()

    /** Analytics is opt-in because this app handles source code and provider credentials. */
    var analyticsEnabled: Boolean
        get() = preferences.getBoolean(KEY_ANALYTICS_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_ANALYTICS_ENABLED, value).apply()

    /**
     * Extra instructions appended to every agent's shared AndCode context.
     *
     * The bundled context is the part AndCode owns; this is the user's own addition, applied to
     * OpenCode, Claude Code, Antigravity and Codex together so a rule only has to be written once.
     */
    var agentInstructions: String
        get() = preferences.getString(KEY_AGENT_INSTRUCTIONS, "") ?: ""
        set(value) = preferences.edit().putString(KEY_AGENT_INSTRUCTIONS, value).apply()

    /**
     * Project actions that apply to every project, in the `.and-code/actions.json` format (issue
     * #469). They are the user's own, so unlike a project's file they run without a trust prompt.
     */
    var globalProjectActions: String
        get() = preferences.getString(KEY_GLOBAL_PROJECT_ACTIONS, "") ?: ""
        set(value) = preferences.edit().putString(KEY_GLOBAL_PROJECT_ACTIONS, value).apply()

    /**
     * The trusted contents of each project's actions file, as `<sha-256>:<project path>` entries. The
     * hash is hex, so the first colon always separates it from a path that may contain colons.
     */
    @Synchronized
    override fun trustedHash(projectPath: String): String? =
        trustedProjectActionEntries().firstOrNull { it.substringAfter(':') == projectPath }?.substringBefore(':')

    @Synchronized
    override fun trust(
        projectPath: String,
        hash: String,
    ) {
        val updated = trustedProjectActionEntries().filterNot { it.substringAfter(':') == projectPath }.toSet() + "$hash:$projectPath"
        preferences.edit().putStringSet(KEY_TRUSTED_PROJECT_ACTIONS, updated).apply()
    }

    private fun trustedProjectActionEntries(): Set<String> = preferences.getStringSet(KEY_TRUSTED_PROJECT_ACTIONS, emptySet()).orEmpty()

    /**
     * Lets the in-guest agent drive the Guest Browser by exposing its WebView devtools socket.
     *
     * Opt-in: the socket is a powerful cross-process surface, and the whole point of the feature is
     * that the user signs in with their own credentials in that browser. It stays closed until the
     * user explicitly asks the agent to operate a page for them.
     */
    var guestBrowserAgentControlEnabled: Boolean
        get() = preferences.getBoolean(KEY_GUEST_BROWSER_AGENT_CONTROL, false)
        set(value) = preferences.edit().putBoolean(KEY_GUEST_BROWSER_AGENT_CONTROL, value).apply()

    /**
     * Lets the in-guest agent invoke Android device operations via the `and-code-android` MCP
     * server. Opt-in (default OFF) and user-only so agents cannot enable device control themselves.
     */
    var androidDeviceControlEnabled: Boolean
        get() = preferences.getBoolean(KEY_ANDROID_DEVICE_CONTROL, false)
        set(value) = preferences.edit().putBoolean(KEY_ANDROID_DEVICE_CONTROL, value).apply()

    /**
     * Lets `and-code-android` install APKs over Wireless Debugging, which shows no confirmation on
     * the device. A separate user-only opt-in (default OFF) on top of [androidDeviceControlEnabled].
     */
    var androidApkInstallEnabled: Boolean
        get() = preferences.getBoolean(KEY_ANDROID_APK_INSTALL, false)
        set(value) = preferences.edit().putBoolean(KEY_ANDROID_APK_INSTALL, value).apply()

    /**
     * Runs the apps the agent opens on an invisible display instead of the user's screen. A separate
     * user-only opt-in (default OFF) on top of [androidDeviceControlEnabled]; agents cannot change it.
     */
    var androidAgentDisplayEnabled: Boolean
        get() = preferences.getBoolean(KEY_ANDROID_AGENT_DISPLAY, false)
        set(value) = preferences.edit().putBoolean(KEY_ANDROID_AGENT_DISPLAY, value).apply()

    /**
     * Native root execution mode (`disabled` by default, or `ask`). User-only in Settings UI;
     * agents cannot change this setting, and every root command always requires per-call
     * confirmation in AndCode.
     */
    var rootExecMode: String
        get() = normalizeRootExecMode(preferences.getString(KEY_ROOT_EXEC_MODE, "disabled"))
        set(value) = preferences.edit().putString(KEY_ROOT_EXEC_MODE, normalizeRootExecMode(value)).apply()

    /**
     * Optional Termux RunCommand execution mode (`disabled` by default, or `ask`).
     * User-only in Settings UI; agents cannot change this setting.
     */
    var termuxExecMode: String
        get() = normalizePrivilegedExecMode(preferences.getString(KEY_TERMUX_EXEC_MODE, "disabled"))
        set(value) = preferences.edit().putString(KEY_TERMUX_EXEC_MODE, normalizePrivilegedExecMode(value)).apply()

    private fun normalizeRootExecMode(raw: String?): String = normalizePrivilegedExecMode(raw)

    private fun normalizePrivilegedExecMode(raw: String?): String = if (raw == "ask") "ask" else "disabled"

    /** IDs of opt-in built-in MCP servers the user has already been prompted about. */
    var promptedMcpOptInIds: Set<String>
        get() = preferences.getStringSet(KEY_PROMPTED_MCP_OPT_IN_IDS, emptySet()).orEmpty().toSet()
        set(value) = preferences.edit().putStringSet(KEY_PROMPTED_MCP_OPT_IN_IDS, value.toSet()).apply()

    /**
     * Stopping an idle runtime is opt-out, not opt-in: it is what stops the wake lock loop from
     * draining the battery of anyone who never touches this setting.
     */
    var localRuntimeIdleStopEnabled: Boolean
        get() = preferences.getBoolean(KEY_LOCAL_RUNTIME_IDLE_STOP_ENABLED, true)
        set(value) = preferences.edit().putBoolean(KEY_LOCAL_RUNTIME_IDLE_STOP_ENABLED, value).apply()

    var collapsedSidebarSections: Set<String>
        get() = preferences.getStringSet(KEY_COLLAPSED_SIDEBAR_SECTIONS, emptySet()).orEmpty()
        set(value) = preferences.edit().putStringSet(KEY_COLLAPSED_SIDEBAR_SECTIONS, value).apply()

    /** Off by default: archiving chats on the user's behalf is opt-in, never a surprise. */
    var autoArchiveStaleEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUTO_ARCHIVE_STALE_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_AUTO_ARCHIVE_STALE_ENABLED, value).apply()

    var autoArchiveStaleDays: Int
        get() = preferences.getInt(KEY_AUTO_ARCHIVE_STALE_DAYS, 30)
        set(value) = preferences.edit().putInt(KEY_AUTO_ARCHIVE_STALE_DAYS, value).apply()

    var autoArchiveMaxSessionsEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUTO_ARCHIVE_MAX_SESSIONS_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_AUTO_ARCHIVE_MAX_SESSIONS_ENABLED, value).apply()

    var autoArchiveMaxSessions: Int
        get() = preferences.getInt(KEY_AUTO_ARCHIVE_MAX_SESSIONS, 50)
        set(value) = preferences.edit().putInt(KEY_AUTO_ARCHIVE_MAX_SESSIONS, value).apply()

    /** What to do before sending into a nearly full chat; see CompactionMode (#819). */
    var compactionMode: String
        get() = preferences.getString(KEY_COMPACTION_MODE, "auto") ?: "auto"
        set(value) = preferences.edit().putString(KEY_COMPACTION_MODE, value).apply()

    var compactionThresholdPercent: Int
        get() = preferences.getInt(KEY_COMPACTION_THRESHOLD_PERCENT, 90)
        set(value) = preferences.edit().putInt(KEY_COMPACTION_THRESHOLD_PERCENT, value).apply()

    /**
     * Opt-in toggle for importing Claude Code terminal sessions into the chat drawer.
     * Off by default so terminal transcripts are never scanned unless the user asks for it.
     */
    var claudeImportTerminalSessionsEnabled: Boolean
        get() = preferences.getBoolean(KEY_CLAUDE_IMPORT_TERMINAL_SESSIONS, false)
        set(value) = preferences.edit().putBoolean(KEY_CLAUDE_IMPORT_TERMINAL_SESSIONS, value).apply()

    /**
     * Shows the line that Claude Code mods draw above the message box (#896). Off by default: the
     * messages it uses are internal to Claude Code.
     */
    var claudeModStatusLineEnabled: Boolean
        get() = preferences.getBoolean(KEY_CLAUDE_MOD_STATUS_LINE, false)
        set(value) = preferences.edit().putBoolean(KEY_CLAUDE_MOD_STATUS_LINE, value).apply()

    /**
     * Keeps the app-managed OpenCode on the version it has (#994): the settings page stops checking
     * for newer releases. The floor of the version the app ships with still applies.
     */
    var openCodeHoldVersion: Boolean
        get() = preferences.getBoolean(KEY_OPENCODE_HOLD_VERSION, false)
        set(value) = preferences.edit().putBoolean(KEY_OPENCODE_HOLD_VERSION, value).apply()

    /**
     * Shows the running chat's task list as a floating card over other apps. Opt-in (default OFF):
     * it needs the draw-over-other-apps system permission on top of this toggle, which is only
     * requested once the user turns this on.
     */
    var floatingTodoOverlayEnabled: Boolean
        get() = preferences.getBoolean(KEY_FLOATING_TODO_OVERLAY, false)
        set(value) = preferences.edit().putBoolean(KEY_FLOATING_TODO_OVERLAY, value).apply()

    /** Reads each finished chat answer aloud; the speaker switch by the message box. Off by default (#873). */
    var readAnswersAloud: Boolean
        get() = preferences.getBoolean(KEY_READ_ANSWERS_ALOUD, false)
        set(value) = preferences.edit().putBoolean(KEY_READ_ANSWERS_ALOUD, value).apply()

    /** With [readAnswersAloud] on, also reads what the agent writes between its steps. Off by default (#873). */
    var readProgressAloud: Boolean
        get() = preferences.getBoolean(KEY_READ_PROGRESS_ALOUD, false)
        set(value) = preferences.edit().putBoolean(KEY_READ_PROGRESS_ALOUD, value).apply()

    /**
     * Keeps the local runtime's foreground hold, and its notification, between turns rather than
     * releasing it when a turn ends, so Android does not freeze or end the app in the background
     * before the next message (#1012). Off by default: the hold costs battery and memory.
     */
    var keepRuntimeBetweenTurns: Boolean
        get() = preferences.getBoolean(KEY_KEEP_RUNTIME_BETWEEN_TURNS, false)
        set(value) = preferences.edit().putBoolean(KEY_KEEP_RUNTIME_BETWEEN_TURNS, value).apply()

    companion object {
        /**
         * Reads the saved app language before the Application exists, so it opens the file itself.
         * When the Keystore is unusable the repository keeps its settings in memory only (see
         * [EncryptedPreferences]), so nothing is on disk to read and this returns "system": the
         * language picker does not stick on such a device, like every other setting.
         */
        fun readLanguage(context: Context): String =
            runCatching {
                val masterKey =
                    MasterKey.Builder(context)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                val preferences =
                    EncryptedSharedPreferences.create(
                        context,
                        PREFS_NAME,
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                    )
                preferences.getString(KEY_LANGUAGE, "system") ?: "system"
            }.getOrDefault("system")

        private const val PREFS_NAME = "opencode_android_secure_settings"
        private const val KEY_CONNECTIONS = "connections"
        private const val KEY_SELECTED_CONNECTION = "selected_connection"
        private const val KEY_ADB_MANUAL_DISCONNECT = "adb_manually_disconnected_port"
        private const val KEY_ADB_CONNECTION_PORT = "adb_connection_port"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_TTS_PROVIDER = "tts_provider"
        private const val KEY_TTS_ANDROID_ENGINE = "tts_android_engine"
        private const val KEY_TTS_SPEECH_RATE = "tts_speech_rate"
        private const val KEY_TTS_PITCH = "tts_pitch"
        private const val KEY_TTS_OPENAI_API_KEY = "tts_openai_api_key"
        private const val KEY_TTS_OPENAI_VOICE = "tts_openai_voice"
        private const val KEY_TTS_OPENAI_MODEL = "tts_openai_model"
        private const val KEY_TTS_ELEVENLABS_API_KEY = "tts_elevenlabs_api_key"
        private const val KEY_TTS_ELEVENLABS_VOICE_ID = "tts_elevenlabs_voice_id"
        private const val KEY_TTS_ELEVENLABS_MODEL = "tts_elevenlabs_model"
        private const val KEY_CONTINUOUS_CONVERSATION = "continuous_conversation"
        private const val KEY_TTS_BARGE_IN_ENABLED = "tts_barge_in_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_WORD_PHRASE = "wake_word_phrase"
        private const val KEY_WAKE_WORD_SENSITIVITY = "wake_word_sensitivity"
        private const val KEY_WAKE_WORD_MODEL_LANGUAGE = "wake_word_model_language"
        private const val KEY_AUTO_ACCEPT_PERMISSIONS = "auto_accept_permissions"
        private const val KEY_HAPTICS_ENABLED = "haptics_enabled"
        private const val KEY_PROVIDER_ID = "provider_id"
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_AGENT_ID = "agent_id"
        private const val KEY_FAVORITE_MODELS = "favorite_models"
        private const val KEY_PINNED_SESSIONS = "pinned_sessions"
        private const val KEY_RESTORED_SESSIONS = "restored_sessions"
        private const val KEY_RECENT_MODELS = "recent_models"
        private const val KEY_BACKUP_MODELS = "backup_models"
        private const val MAX_RECENT_MODELS = 3
        private const val KEY_HIDDEN_MODELS = "hidden_models"
        private const val KEY_PROVIDER_API_KEYS = "provider_api_keys"
        private const val KEY_MANAGED_PROVIDER_API_KEY_IDS = "managed_provider_api_key_ids"
        private const val KEY_CUSTOM_PROVIDERS = "custom_providers"
        private const val KEY_SYNCED_CUSTOM_PROVIDER_IDS = "synced_custom_provider_ids"
        private const val KEY_SYNCED_CUSTOM_PROVIDER_MODEL_IDS = "synced_custom_provider_model_ids"
        private const val KEY_ASSISTANT_RUNTIME_ID = "assistant_runtime_id"
        private const val KEY_ASSISTANT_WORKSPACE_PATH = "assistant_workspace_path"
        private const val KEY_ASSISTANT_PROVIDER_ID = "assistant_provider_id"
        private const val KEY_ASSISTANT_MODEL_ID = "assistant_model_id"
        private const val KEY_SAF_WORKSPACE_URIS = "saf_workspace_uris"
        private const val KEY_PROJECT_PATHS = "project_paths"
        private const val KEY_HIDDEN_WORKSPACE_PATHS = "hidden_workspace_paths"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_SETUP_GUIDE_STEP = "setup_guide_step"
        private const val KEY_SETUP_GUIDE_AGENTS = "setup_guide_agents"
        private const val KEY_SETUP_GUIDE_FULL_TOOLS = "setup_guide_full_tools"
        private const val KEY_UNREAD_SESSIONS = "unread_sessions"
        private const val KEY_RUNNING_SESSIONS = "running_sessions"
        private const val KEY_SESSION_PULL_REQUESTS = "session_pull_requests"
        private const val KEY_GITHUB_TOKEN = "github_token"
        private const val KEY_GITHUB_LOGIN = "github_login"
        private const val KEY_GITHUB_STAR_PROMPT_SHOWN = "github_star_prompt_shown"
        private const val KEY_GITHUB_STAR_PROMPT_DEFERRED = "github_star_prompt_deferred"
        private const val KEY_GITHUB_STAR_SECOND_PROMPT_SHOWN = "github_star_second_prompt_shown"
        private const val KEY_GITHUB_STAR_THANK_YOU_SHOWN = "github_star_thank_you_shown"
        private const val KEY_GITHUB_STARRED_CACHE = "github_starred_cache"
        private const val KEY_GITHUB_STAR_STATUS_CHECKED_AT = "github_star_status_checked_at"
        private const val KEY_GITHUB_STAR_COUNT_CACHE = "github_star_count_cache"
        private const val KEY_GITHUB_STAR_COUNT_CHECKED_AT = "github_star_count_checked_at"
        private const val KEY_THEME = "theme"
        private const val KEY_UI_FONT_SIZE = "ui_font_size"
        private const val KEY_CODE_FONT_SIZE = "code_font_size"
        private const val KEY_SYNTAX_THEME = "syntax_theme"
        private const val KEY_TOOL_CALL_DETAIL_LEVEL = "tool_call_detail_level"
        private const val KEY_AUTO_EXPAND_REASONING = "auto_expand_reasoning"
        private const val KEY_CODEX_FAST_MODE = "codex_fast_mode"
        private const val KEY_SEND_BEHAVIOR = "send_behavior"
        private const val KEY_ENTER_TO_SEND = "enter_to_send"
        private const val KEY_SIDEBAR_GROUPING = "sidebar_grouping"
        private const val KEY_WORKSPACE_TITLE_SOURCE = "workspace_title_source"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_LIVE_TRANSCRIPT_ENABLED = "live_transcript_enabled"
        private const val KEY_ANALYTICS_ENABLED = "analytics_enabled"
        private const val KEY_AGENT_INSTRUCTIONS = "agent_instructions"
        private const val KEY_GLOBAL_PROJECT_ACTIONS = "global_project_actions"
        private const val KEY_TRUSTED_PROJECT_ACTIONS = "trusted_project_actions"
        private const val KEY_GUEST_BROWSER_AGENT_CONTROL = "guest_browser_agent_control"
        private const val KEY_ANDROID_DEVICE_CONTROL = "android_device_control"
        private const val KEY_ANDROID_APK_INSTALL = "android_apk_install"
        private const val KEY_ANDROID_AGENT_DISPLAY = "android_agent_display"
        private const val KEY_ROOT_EXEC_MODE = "root_exec_mode"
        private const val KEY_TERMUX_EXEC_MODE = "termux_exec_mode"
        private const val KEY_PROMPTED_MCP_OPT_IN_IDS = "prompted_mcp_opt_in_ids"
        private const val KEY_LOCAL_RUNTIME_IDLE_STOP_ENABLED = "local_runtime_idle_stop_enabled"
        private const val KEY_COLLAPSED_SIDEBAR_SECTIONS = "collapsed_sidebar_sections"
        private const val KEY_AUTO_ARCHIVE_STALE_ENABLED = "auto_archive_stale_enabled"
        private const val KEY_AUTO_ARCHIVE_STALE_DAYS = "auto_archive_stale_days"
        private const val KEY_AUTO_ARCHIVE_MAX_SESSIONS_ENABLED = "auto_archive_max_sessions_enabled"
        private const val KEY_AUTO_ARCHIVE_MAX_SESSIONS = "auto_archive_max_sessions"
        private const val KEY_COMPACTION_MODE = "compaction_mode"
        private const val KEY_COMPACTION_THRESHOLD_PERCENT = "compaction_threshold_percent"
        private const val KEY_CLAUDE_IMPORT_TERMINAL_SESSIONS = "claude_import_terminal_sessions"
        private const val KEY_CLAUDE_MOD_STATUS_LINE = "claude_mod_status_line"
        private const val KEY_OPENCODE_HOLD_VERSION = "opencode_hold_version"
        private const val KEY_FLOATING_TODO_OVERLAY = "floating_todo_overlay"
        private const val KEY_READ_ANSWERS_ALOUD = "read_answers_aloud"
        private const val KEY_READ_PROGRESS_ALOUD = "read_progress_aloud"
        private const val KEY_KEEP_RUNTIME_BETWEEN_TURNS = "keep_runtime_between_turns"
    }
}
