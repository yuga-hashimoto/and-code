package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeRelease
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeReleaseAsset
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeUpdateCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpenCodeAgentSettingsViewModelTest {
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
    fun `initial load reads version update state and rollback target`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.18.3")),
                    updateCheckProvider = { Result.success(upToDate()) },
                    rollbackVersionProvider = { "1.17.0" },
                )

            advanceUntilIdle()

            assertEquals("1.18.3", viewModel.state.value.version)
            assertEquals(upToDate(), viewModel.state.value.updateCheck)
            assertEquals("1.17.0", viewModel.state.value.rollbackVersion)
            assertFalse(viewModel.state.value.isCheckingUpdate)
            assertTrue(viewModel.state.value.installed)
        }

    @Test
    fun `available update can be confirmed and dispatched`() =
        runTest(dispatcher) {
            var updateCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.18.3")),
                    updateCheckProvider = { Result.success(available()) },
                    updateAction = { updateCalls++ },
                )
            advanceUntilIdle()

            viewModel.requestUpdate()
            assertTrue(viewModel.state.value.showUpdateConfirmation)

            viewModel.confirmUpdate()

            assertEquals(1, updateCalls)
            assertFalse(viewModel.state.value.showUpdateConfirmation)
        }

    @Test
    fun `rollback requires confirmation and dispatches selected target`() =
        runTest(dispatcher) {
            var rollbackCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.0")),
                    updateCheckProvider = { Result.success(upToDate("1.19.0")) },
                    rollbackVersionProvider = { "1.18.3" },
                    rollbackAction = { rollbackCalls++ },
                )
            advanceUntilIdle()

            viewModel.requestRollback()
            assertTrue(viewModel.state.value.showRollbackConfirmation)

            viewModel.confirmRollback()

            assertEquals(1, rollbackCalls)
            assertFalse(viewModel.state.value.showRollbackConfirmation)
        }

    @Test
    fun `rollback is refused without a stored previous version`() =
        runTest(dispatcher) {
            var rollbackCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.18.3")),
                    rollbackVersionProvider = { null },
                    rollbackAction = { rollbackCalls++ },
                )
            advanceUntilIdle()

            viewModel.requestRollback()

            assertFalse(viewModel.state.value.showRollbackConfirmation)
            assertEquals(0, rollbackCalls)
        }

    @Test
    fun `update check failure is exposed without clearing the status`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.18.3")),
                    updateCheckProvider = { Result.failure(IllegalStateException("network failed")) },
                )

            advanceUntilIdle()

            assertEquals("network failed", viewModel.state.value.updateError)
            assertEquals("1.18.3", viewModel.state.value.version)
            assertFalse(viewModel.state.value.isCheckingUpdate)
        }

    /** A finished update has to re-read the release state, or the card keeps naming the old one. */
    @Test
    fun `settling after an update re-reads version and rollback target`() =
        runTest(dispatcher) {
            val runtimeState =
                MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Updating("1.18.3", "1.19.0", 0.5f, "downloading"))
            var rollbackVersion = "1.17.0"
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    updateCheckProvider = { Result.success(upToDate("1.19.0")) },
                    rollbackVersionProvider = { rollbackVersion },
                )
            advanceUntilIdle()

            rollbackVersion = "1.18.3"
            runtimeState.value = LocalRuntimeStatus.Ready("1.19.0")
            advanceUntilIdle()

            assertEquals("1.19.0", viewModel.state.value.version)
            assertEquals("1.18.3", viewModel.state.value.rollbackVersion)
        }

    @Test
    fun `last operation result is mirrored from the runtime manager`() =
        runTest(dispatcher) {
            val lastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.0")),
                    lastOperationState = lastOperation,
                )
            advanceUntilIdle()

            lastOperation.value = LocalRuntimeOperationResult.Updated("1.18.3", "1.19.0")
            advanceUntilIdle()

            assertTrue(viewModel.state.value.lastOperation is LocalRuntimeOperationResult.Updated)
        }

    @Test
    fun `a held version looks for no update until it is let go`() =
        runTest(dispatcher) {
            var checks = 0
            var held = true
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.8")),
                    updateCheckProvider = {
                        checks++
                        Result.success(available())
                    },
                    bundledVersionProvider = { "1.19.6" },
                    versionHold = OpenCodeAgentSettingsViewModel.VersionHold(held = { held }, setHeld = { held = it }),
                )
            advanceUntilIdle()

            assertEquals(0, checks)
            assertTrue(viewModel.state.value.versionHeld)
            assertEquals("1.19.6", viewModel.state.value.bundledVersion)
            assertEquals(null, viewModel.state.value.updateCheck)

            viewModel.setVersionHeld(false)
            advanceUntilIdle()

            assertFalse(held)
            assertEquals(1, checks)
            assertEquals(available(), viewModel.state.value.updateCheck)

            viewModel.setVersionHeld(true)
            assertTrue(held)
            assertEquals(null, viewModel.state.value.updateCheck)

            // A check still running when the hold is turned on offers nothing when it ends.
            viewModel.setVersionHeld(false)
            viewModel.setVersionHeld(true)
            advanceUntilIdle()
            assertEquals(null, viewModel.state.value.updateCheck)
        }

    private fun viewModel(
        runtimeState: MutableStateFlow<LocalRuntimeStatus>,
        lastOperationState: MutableStateFlow<LocalRuntimeOperationResult?> = MutableStateFlow(null),
        updateCheckProvider: suspend () -> Result<LocalRuntimeUpdateCheck> = { Result.success(upToDate()) },
        rollbackVersionProvider: suspend () -> String? = { null },
        freeBytesProvider: () -> Long = { 1_000_000L },
        updateAction: () -> Unit = {},
        rollbackAction: () -> Unit = {},
        bundledVersionProvider: () -> String? = { null },
        versionHold: OpenCodeAgentSettingsViewModel.VersionHold = OpenCodeAgentSettingsViewModel.VersionHold(),
    ) = OpenCodeAgentSettingsViewModel(
        runtimeState = runtimeState,
        lastOperationState = lastOperationState,
        updateCheckProvider = updateCheckProvider,
        rollbackVersionProvider = rollbackVersionProvider,
        freeBytesProvider = freeBytesProvider,
        updateAction = updateAction,
        rollbackAction = rollbackAction,
        getString = { resId -> "string/$resId" },
        bundledVersionProvider = bundledVersionProvider,
        versionHold = versionHold,
    )

    private fun upToDate(version: String = "1.18.3") = LocalRuntimeUpdateCheck.UpToDate(version, version)

    private fun available() =
        LocalRuntimeUpdateCheck.Available(
            currentVersion = "1.18.3",
            release =
                LocalRuntimeRelease(
                    version = "1.19.0",
                    releaseNotes = "Improved Android support",
                    asset =
                        LocalRuntimeReleaseAsset(
                            name = "opencode-linux-arm64-musl.tar.gz",
                            url = "https://example.test/opencode.tar.gz",
                            sha256 = "a".repeat(64),
                            sizeBytes = 100,
                        ),
                ),
        )
}
