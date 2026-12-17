package com.yugahashimoto.andcode.feature.settings

import android.content.Context
import android.content.ContextWrapper
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.feature.wakeword.VoskModelStore
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.CustomProviderDefinition
import com.yugahashimoto.andcode.runtime.local.CustomProviderStore
import com.yugahashimoto.andcode.runtime.local.LocalProviderCredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelCustomProviderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `local V2 target enables custom provider UI and opens add dialog`() =
        runTest(dispatcher) {
            val f = fixture(target = FakeProviderTarget.localV2())
            advanceUntilIdle()

            assertTrue(f.viewModel.state.value.customProvidersEditable)

            f.viewModel.openAddCustomProvider()
            advanceUntilIdle()

            assertNotNull(f.viewModel.state.value.customProviderDialog)
        }

    @Test
    fun `submitting custom provider on local V2 saves store, restarts locally without updateConfig, and opens auth`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            var extraRestarts = 0
            f.viewModel.onLocalRuntimeRestartNeeded = { extraRestarts++ }
            advanceUntilIdle()

            f.viewModel.openAddCustomProvider()
            f.viewModel.updateCustomProviderId(PROVIDER_ID)
            f.viewModel.updateCustomProviderName(PROVIDER_NAME)
            f.viewModel.updateCustomProviderBaseUrl(PROVIDER_BASE_URL)
            f.viewModel.updateCustomProviderModels(MODEL_FLASH)
            f.viewModel.updateCustomProviderApiKey(API_KEY_TEST)
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(0, target.updateConfigCalls)
            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(0, extraRestarts)
            assertEquals(
                listOf(CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, PROVIDER_BASE_URL, listOf(MODEL_FLASH))),
                f.customProviders.definitions(),
            )
            assertNull(f.viewModel.state.value.customProviderDialog)
            val authDialog = requireNotNull(f.viewModel.state.value.providerAuthDialog)
            assertEquals(PROVIDER_ID, authDialog.providerId)
            assertEquals(API_KEY_TEST, authDialog.apiKey)
        }

    @Test
    fun `editing custom provider with stored key on local V2 skips extra restart callback`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            val original = CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, PROVIDER_BASE_URL, listOf(MODEL_ONE))
            f.customProviders.upsert(original)
            f.credentials.setCredential(PROVIDER_ID, API_KEY_STORED)
            var extraRestarts = 0
            f.viewModel.onLocalRuntimeRestartNeeded = { extraRestarts++ }
            advanceUntilIdle()

            f.viewModel.openEditCustomProvider(PROVIDER_ID)
            f.viewModel.updateCustomProviderModels("$MODEL_ONE, $MODEL_TWO")
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(0, extraRestarts)
            assertEquals(listOf(MODEL_ONE, MODEL_TWO), f.customProviders.definitions().single().models)
            assertNull(f.viewModel.state.value.providerAuthDialog)
        }

    @Test
    fun `failed local restart during custom provider submit rolls back store and shows error`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { failApplyLocalConfig = true }
            val f = fixture(target = target)
            val existing = CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, "https://old.example/v1", listOf("old-model"))
            f.customProviders.upsert(existing)
            advanceUntilIdle()

            f.viewModel.openEditCustomProvider(PROVIDER_ID)
            f.viewModel.updateCustomProviderBaseUrl("https://new.example/v1")
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(listOf(existing), f.customProviders.definitions())
            val dialog = requireNotNull(f.viewModel.state.value.customProviderDialog)
            assertFalse(dialog.isSubmitting)
            assertEquals(RESTART_FAILED_MESSAGE, dialog.error)
        }

    @Test
    fun `removing custom provider on local V2 clears definition and credential and restarts locally`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            f.customProviders.upsert(CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, PROVIDER_BASE_URL, listOf(MODEL_ONE)))
            f.credentials.setCredential(PROVIDER_ID, API_KEY_STORED)
            advanceUntilIdle()

            f.viewModel.removeCustomProvider(PROVIDER_ID)
            advanceUntilIdle()

            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(listOf(PROVIDER_ID), target.removedAuthIds)
            assertTrue(f.customProviders.definitions().isEmpty())
            assertFalse(f.credentials.hasCredential(PROVIDER_ID))
            assertEquals(ProviderAuthNotice.DISCONNECTED, f.viewModel.state.value.providerAuthNotice)
        }

    @Test
    fun `failed local restart during custom provider removal restores definition and credential`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { failApplyLocalConfig = true }
            val f = fixture(target = target)
            val existing = CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, PROVIDER_BASE_URL, listOf(MODEL_ONE))
            f.customProviders.upsert(existing)
            f.credentials.setCredential(PROVIDER_ID, API_KEY_STORED)
            advanceUntilIdle()

            f.viewModel.removeCustomProvider(PROVIDER_ID)
            advanceUntilIdle()

            assertEquals(listOf(existing), f.customProviders.definitions())
            assertTrue(f.credentials.hasCredential(PROVIDER_ID))
            assertEquals(RESTART_FAILED_MESSAGE, f.viewModel.state.value.oauthMessage)
        }

    @Test
    fun `disconnecting the OpenCode provider on a local target keeps its free models and restarts the runtime`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { providers = ProviderCatalog(connected = listOf(OPENCODE_ID)) }
            val f = fixture(target = target)
            f.credentials.setCredential(OPENCODE_ID, API_KEY_STORED)
            var restarts = 0
            f.viewModel.onLocalRuntimeRestartNeeded = { restarts++ }
            advanceUntilIdle()

            f.viewModel.disconnectProvider(OPENCODE_ID)
            advanceUntilIdle()

            assertEquals(listOf(OPENCODE_ID), target.removedAuthIds)
            assertFalse(f.credentials.hasCredential(OPENCODE_ID))
            assertEquals(1, restarts)
            assertTrue(OPENCODE_ID in f.viewModel.state.value.connectedProviderIds)
            assertEquals(ProviderAuthNotice.DISCONNECTED, f.viewModel.state.value.providerAuthNotice)
        }

    @Test
    fun `disconnecting another provider on a local target hides it without restarting the runtime`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { providers = ProviderCatalog(connected = listOf(PROVIDER_ID)) }
            val f = fixture(target = target)
            f.credentials.setCredential(PROVIDER_ID, API_KEY_STORED)
            var restarts = 0
            f.viewModel.onLocalRuntimeRestartNeeded = { restarts++ }
            advanceUntilIdle()

            f.viewModel.disconnectProvider(PROVIDER_ID)
            advanceUntilIdle()

            assertEquals(0, restarts)
            assertFalse(PROVIDER_ID in f.viewModel.state.value.connectedProviderIds)
            assertEquals(setOf(PROVIDER_ID), f.viewModel.disconnectedProviderIds(target.id))
            assertTrue(f.viewModel.disconnectedProviderIds(FakeProviderTarget.remoteV2().id).isEmpty())
        }

    @Test
    fun `remote V2 target hides custom provider UI and blocks open dialogs`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.remoteV2()
            val f = fixture(target = target)
            f.customProviders.upsert(CustomProviderDefinition(PROVIDER_ID, PROVIDER_NAME, PROVIDER_BASE_URL, listOf(MODEL_ONE)))
            advanceUntilIdle()

            assertFalse(f.viewModel.state.value.customProvidersEditable)

            f.viewModel.openAddCustomProvider()
            f.viewModel.openEditCustomProvider(PROVIDER_ID)
            f.viewModel.removeCustomProvider(PROVIDER_ID)
            advanceUntilIdle()

            assertNull(f.viewModel.state.value.customProviderDialog)
            assertEquals(0, target.applyLocalConfigCalls)
            assertEquals(listOf(PROVIDER_ID), f.customProviders.definitions().map { it.id })
        }

    @Test
    fun `saving an api key that never answers fails the dialog with the timeout message instead of spinning forever`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { hangOnSetApiKey = true }
            val f = fixture(target = target)
            advanceUntilIdle()

            f.viewModel.openProviderAuth(PROVIDER_ID)
            f.viewModel.selectProviderAuthMethod(0)
            f.viewModel.updateProviderApiKey(API_KEY_TEST)
            f.viewModel.submitProviderAuth()
            advanceUntilIdle()

            val dialog = requireNotNull(f.viewModel.state.value.providerAuthDialog)
            assertFalse(dialog.isSubmitting)
            assertTrue(dialog.failed)
            assertEquals(API_KEY_TIMEOUT_MESSAGE, dialog.error)
            assertFalse(f.credentials.hasCredential(PROVIDER_ID))
        }

    @Test
    fun `an api key save that answers after the timeout still stores the credential the runtime accepted`() {
        val target = FakeProviderTarget.localV2().apply { setApiKeyGate = CompletableDeferred() }
        var timedOutError: String? = null
        var storedBeforeAnswer = true
        var storedAfterAnswer = false
        var dialogAfterAnswer: ProviderAuthDialogState? = null
        var noticeAfterAnswer: ProviderAuthNotice? = null
        runTest(dispatcher) {
            val f = fixture(target = target)
            // Without a Keystore the settings live in one in-memory store shared by every test in
            // the process, so another test's saved key for this provider would read as ours.
            f.credentials.clearCredential(PROVIDER_ID)
            advanceUntilIdle()

            f.viewModel.openProviderAuth(PROVIDER_ID)
            f.viewModel.selectProviderAuthMethod(0)
            f.viewModel.updateProviderApiKey(API_KEY_TEST)
            f.viewModel.submitProviderAuth()
            advanceUntilIdle()

            timedOutError = f.viewModel.state.value.providerAuthDialog?.error
            storedBeforeAnswer = f.credentials.credentials()[PROVIDER_ID] == API_KEY_TEST

            requireNotNull(target.setApiKeyGate).complete(Unit)
            advanceUntilIdle()

            storedAfterAnswer = f.credentials.credentials()[PROVIDER_ID] == API_KEY_TEST
            dialogAfterAnswer = f.viewModel.state.value.providerAuthDialog
            noticeAfterAnswer = f.viewModel.state.value.providerAuthNotice
        }

        assertEquals(API_KEY_TIMEOUT_MESSAGE, timedOutError)
        assertFalse(storedBeforeAnswer)
        assertEquals(PROVIDER_ID, target.setApiKeyProviderId)
        assertTrue(storedAfterAnswer)
        assertNull(dialogAfterAnswer)
        assertEquals(ProviderAuthNotice.CONNECTED, noticeAfterAnswer)
    }

    @Test
    fun `saving an api key within the timeout connects and stores the credential`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            advanceUntilIdle()

            f.viewModel.openProviderAuth(PROVIDER_ID)
            f.viewModel.selectProviderAuthMethod(0)
            f.viewModel.updateProviderApiKey(API_KEY_TEST)
            f.viewModel.submitProviderAuth()
            advanceUntilIdle()

            assertEquals(PROVIDER_ID, target.setApiKeyProviderId)
            assertNull(f.viewModel.state.value.providerAuthDialog)
            assertEquals(ProviderAuthNotice.CONNECTED, f.viewModel.state.value.providerAuthNotice)
            assertTrue(f.credentials.hasCredential(PROVIDER_ID))

            // The server can still list only the previous connection when the picker first shows the new one.
            val stale = ProviderCatalog(connected = listOf(OPENCODE_ID))
            assertEquals(listOf(OPENCODE_ID, PROVIDER_ID), f.viewModel.chatProviders(target.id, stale).connected)
            assertEquals(stale, f.viewModel.chatProviders(FakeProviderTarget.remoteV2().id, stale))
        }

    @Test
    fun `saving an api key with no OpenCode runtime says so instead of failing generically`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.codexLocal()
            val f = fixture(target = target)
            advanceUntilIdle()

            f.viewModel.openProviderAuth(PROVIDER_ID)
            f.viewModel.selectProviderAuthMethod(0)
            f.viewModel.updateProviderApiKey(API_KEY_TEST)
            f.viewModel.submitProviderAuth()
            advanceUntilIdle()

            val dialog = requireNotNull(f.viewModel.state.value.providerAuthDialog)
            assertFalse(dialog.isSubmitting)
            assertTrue(dialog.failed)
            assertEquals(API_KEY_RUNTIME_UNAVAILABLE_MESSAGE, dialog.error)
        }

    private data class Fixture(
        val credentials: LocalProviderCredentialStore,
        val customProviders: CustomProviderStore,
        val viewModel: SettingsViewModel,
    )

    private fun fixture(target: FakeProviderTarget): Fixture {
        val context = TestContext(temporaryFolder.newFolder("app-files"))
        val settings = SecureSettingsRepository(context)
        val preferences = AppPreferencesRepository(settings)
        val credentials = LocalProviderCredentialStore(settings)
        val customProviders = CustomProviderStore(settings)
        val registry =
            RuntimeRegistry(
                store = FakeConnectionStore(target.id),
                localTarget = target,
                remoteFactory = { error("unused") },
            )
        val scope = TestScope(dispatcher)
        val catalog = RuntimeCatalogRepository(registry, scope)
        val voskModels = VoskModelStore(context, scope, OkHttpClient())
        val viewModel =
            SettingsViewModel(
                catalog = catalog,
                preferences = preferences,
                credentials = credentials,
                customProviders = customProviders,
                settings = settings,
                registry = registry,
                voskModels = voskModels,
                providerApiKeyTimeoutMessage = API_KEY_TIMEOUT_MESSAGE,
                providerApiKeyRuntimeUnavailableMessage = API_KEY_RUNTIME_UNAVAILABLE_MESSAGE,
                providerApiKeyTimeoutMillis = 1_000L,
            )
        return Fixture(credentials, customProviders, viewModel)
    }

    private class TestContext(
        private val filesDirectory: File,
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = filesDirectory

        override fun deleteSharedPreferences(name: String?): Boolean = true
    }

    private class FakeConnectionStore(
        override var selectedRuntimeId: String?,
    ) : RuntimeConnectionStore {
        override fun connections(): List<ConnectionProfile> = emptyList()

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private class FakeProviderTarget(
        override val id: String,
        override val type: RuntimeType,
        override val kind: BackendKind,
        override val agent: LocalAgent?,
        override val capabilities: RuntimeCapabilities,
    ) : RuntimeTarget {
        override val displayName: String = id
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected(V2_VERSION))
        var updateConfigCalls = 0
        var applyLocalConfigCalls = 0
        var failApplyLocalConfig = false
        var hangOnSetApiKey = false
        var setApiKeyGate: CompletableDeferred<Unit>? = null
        var setApiKeyProviderId: String? = null
        val removedAuthIds = mutableListOf<String>()

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, V2_VERSION))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, V2_VERSION)

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        var providers = ProviderCatalog()

        override suspend fun listProviders(): ProviderCatalog = providers

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> =
            mapOf(PROVIDER_ID to listOf(ProviderAuthMethod(type = "api", label = "API key")))

        override suspend fun removeProviderAuth(providerId: String): Boolean {
            removedAuthIds += providerId
            return true
        }

        override suspend fun setProviderApiKey(
            providerId: String,
            apiKey: String,
            metadata: Map<String, String>,
        ): Boolean {
            if (hangOnSetApiKey) delay(Long.MAX_VALUE)
            setApiKeyGate?.await()
            setApiKeyProviderId = providerId
            return true
        }

        override suspend fun updateConfig(patch: JsonObject): JsonElement {
            updateConfigCalls++
            throw UnsupportedOperationException("V2 does not support PATCH /config")
        }

        override suspend fun applyLocalConfigChange() {
            applyLocalConfigCalls++
            if (failApplyLocalConfig) error(RESTART_FAILED_MESSAGE)
        }

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()

        companion object {
            fun localV2() =
                FakeProviderTarget(
                    id = "local",
                    type = RuntimeType.LOCAL,
                    kind = BackendKind.LOCAL,
                    agent = LocalAgent.OPEN_CODE,
                    capabilities =
                        RuntimeCapabilities(
                            configEditing = false,
                            customProviders = true,
                        ),
                )

            fun remoteV2() =
                FakeProviderTarget(
                    id = "remote-v2",
                    type = RuntimeType.REMOTE,
                    kind = BackendKind.REMOTE,
                    agent = null,
                    capabilities =
                        RuntimeCapabilities(
                            configEditing = false,
                            customProviders = false,
                        ),
                )

            /** A local target for another agent, so no OpenCode runtime answers provider calls. */
            fun codexLocal() =
                FakeProviderTarget(
                    id = "codex-local",
                    type = RuntimeType.LOCAL,
                    kind = BackendKind.LOCAL,
                    agent = LocalAgent.CODEX,
                    capabilities =
                        RuntimeCapabilities(
                            configEditing = false,
                            customProviders = false,
                        ),
                )
        }
    }

    private companion object {
        const val PROVIDER_ID = "freepi"
        const val OPENCODE_ID = "opencode"
        const val PROVIDER_NAME = "Freepi"
        const val PROVIDER_BASE_URL = "https://inference.freepi.ai/v1"
        const val MODEL_FLASH = "deepseek-v4.1-flash"
        const val MODEL_ONE = "m1"
        const val MODEL_TWO = "m2"
        const val API_KEY_TEST = "sk-test"
        const val API_KEY_STORED = "sk-stored"
        const val RESTART_FAILED_MESSAGE = "restart failed"
        const val API_KEY_TIMEOUT_MESSAGE = "save timed out"
        const val API_KEY_RUNTIME_UNAVAILABLE_MESSAGE = "no runtime connected"
        const val V2_VERSION = "2.4.6"
    }
}
