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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            f.viewModel.updateCustomProviderId("freepi")
            f.viewModel.updateCustomProviderName("Freepi")
            f.viewModel.updateCustomProviderBaseUrl("https://inference.freepi.ai/v1")
            f.viewModel.updateCustomProviderModels("deepseek-v4.1-flash")
            f.viewModel.updateCustomProviderApiKey("sk-test")
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(0, target.updateConfigCalls)
            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(0, extraRestarts)
            assertEquals(
                listOf(CustomProviderDefinition("freepi", "Freepi", "https://inference.freepi.ai/v1", listOf("deepseek-v4.1-flash"))),
                f.customProviders.definitions(),
            )
            assertNull(f.viewModel.state.value.customProviderDialog)
            val authDialog = requireNotNull(f.viewModel.state.value.providerAuthDialog)
            assertEquals("freepi", authDialog.providerId)
            assertEquals("sk-test", authDialog.apiKey)
        }

    @Test
    fun `editing custom provider with stored key on local V2 skips extra restart callback`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            val original = CustomProviderDefinition("freepi", "Freepi", "https://inference.freepi.ai/v1", listOf("m1"))
            f.customProviders.upsert(original)
            f.credentials.setCredential("freepi", "sk-stored")
            var extraRestarts = 0
            f.viewModel.onLocalRuntimeRestartNeeded = { extraRestarts++ }
            advanceUntilIdle()

            f.viewModel.openEditCustomProvider("freepi")
            f.viewModel.updateCustomProviderModels("m1, m2")
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(0, extraRestarts)
            assertEquals(listOf("m1", "m2"), f.customProviders.definitions().single().models)
            assertNull(f.viewModel.state.value.providerAuthDialog)
        }

    @Test
    fun `failed local restart during custom provider submit rolls back store and shows error`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { failApplyLocalConfig = true }
            val f = fixture(target = target)
            val existing = CustomProviderDefinition("freepi", "Freepi", "https://old.example/v1", listOf("old-model"))
            f.customProviders.upsert(existing)
            advanceUntilIdle()

            f.viewModel.openEditCustomProvider("freepi")
            f.viewModel.updateCustomProviderBaseUrl("https://new.example/v1")
            f.viewModel.submitCustomProvider()
            advanceUntilIdle()

            assertEquals(listOf(existing), f.customProviders.definitions())
            val dialog = requireNotNull(f.viewModel.state.value.customProviderDialog)
            assertFalse(dialog.isSubmitting)
            assertEquals("restart failed", dialog.error)
        }

    @Test
    fun `removing custom provider on local V2 clears definition and credential and restarts locally`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2()
            val f = fixture(target = target)
            f.customProviders.upsert(CustomProviderDefinition("freepi", "Freepi", "https://inference.freepi.ai/v1", listOf("m1")))
            f.credentials.setCredential("freepi", "sk-stored")
            advanceUntilIdle()

            f.viewModel.removeCustomProvider("freepi")
            advanceUntilIdle()

            assertEquals(1, target.applyLocalConfigCalls)
            assertEquals(listOf("freepi"), target.removedAuthIds)
            assertTrue(f.customProviders.definitions().isEmpty())
            assertFalse(f.credentials.hasCredential("freepi"))
            assertEquals(ProviderAuthNotice.DISCONNECTED, f.viewModel.state.value.providerAuthNotice)
        }

    @Test
    fun `failed local restart during custom provider removal restores definition and credential`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.localV2().apply { failApplyLocalConfig = true }
            val f = fixture(target = target)
            val existing = CustomProviderDefinition("freepi", "Freepi", "https://inference.freepi.ai/v1", listOf("m1"))
            f.customProviders.upsert(existing)
            f.credentials.setCredential("freepi", "sk-stored")
            advanceUntilIdle()

            f.viewModel.removeCustomProvider("freepi")
            advanceUntilIdle()

            assertEquals(listOf(existing), f.customProviders.definitions())
            assertTrue(f.credentials.hasCredential("freepi"))
            assertEquals("restart failed", f.viewModel.state.value.oauthMessage)
        }

    @Test
    fun `remote V2 target hides custom provider UI and blocks open dialogs`() =
        runTest(dispatcher) {
            val target = FakeProviderTarget.remoteV2()
            val f = fixture(target = target)
            f.customProviders.upsert(CustomProviderDefinition("freepi", "Freepi", "https://inference.freepi.ai/v1", listOf("m1")))
            advanceUntilIdle()

            assertFalse(f.viewModel.state.value.customProvidersEditable)

            f.viewModel.openAddCustomProvider()
            f.viewModel.openEditCustomProvider("freepi")
            f.viewModel.removeCustomProvider("freepi")
            advanceUntilIdle()

            assertNull(f.viewModel.state.value.customProviderDialog)
            assertEquals(0, target.applyLocalConfigCalls)
            assertEquals(listOf("freepi"), f.customProviders.definitions().map { it.id })
        }

    private class Fixture(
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
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected("2.4.6"))
        var updateConfigCalls = 0
        var applyLocalConfigCalls = 0
        var failApplyLocalConfig = false
        val removedAuthIds = mutableListOf<String>()

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "2.4.6"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "2.4.6")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> =
            mapOf("freepi" to listOf(ProviderAuthMethod(type = "api", label = "API key")))

        override suspend fun removeProviderAuth(providerId: String): Boolean {
            removedAuthIds += providerId
            return true
        }

        override suspend fun updateConfig(patch: JsonObject): JsonElement {
            updateConfigCalls++
            throw UnsupportedOperationException("V2 does not support PATCH /config")
        }

        override suspend fun applyLocalConfigChange() {
            applyLocalConfigCalls++
            if (failApplyLocalConfig) error("restart failed")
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
        }
    }
}
