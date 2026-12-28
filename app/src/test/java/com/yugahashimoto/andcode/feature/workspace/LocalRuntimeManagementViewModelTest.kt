package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeProcessMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalRuntimeManagementViewModelTest {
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
    fun `initial load collects diagnostics`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.18.3"))
            val expected = diagnostics(runtimeState.value)
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    diagnosticsProvider = { expected },
                )

            advanceUntilIdle()

            assertFalse(viewModel.state.value.isLoading)
            assertEquals(expected, viewModel.state.value.diagnostics)
            assertEquals(expected.status, viewModel.state.value.runtimeStatus)
            assertEquals(null, viewModel.state.value.error)
        }

    @Test
    fun `diagnostic failure is exposed`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.18.3"))
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    diagnosticsProvider = { error("diagnostic failed") },
                )

            advanceUntilIdle()

            assertEquals("diagnostic failed", viewModel.state.value.error)
            assertEquals(null, viewModel.state.value.diagnostics)
        }

    @Test
    fun `runtime progress and operation result are reflected`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.18.3"))
            val lastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    lastOperationState = lastOperation,
                )
            advanceUntilIdle()

            runtimeState.value = LocalRuntimeStatus.Updating("1.18.3", "1.19.0", 0.5f, "展開中")
            lastOperation.value =
                LocalRuntimeOperationResult.AutomaticRollback(
                    failedVersion = "1.19.0",
                    restoredVersion = "1.18.3",
                    reason = "起動失敗",
                )
            advanceUntilIdle()

            assertTrue(viewModel.state.value.runtimeStatus is LocalRuntimeStatus.Updating)
            assertTrue(viewModel.state.value.lastOperation is LocalRuntimeOperationResult.AutomaticRollback)
        }

    @Test
    fun `confirmed delete waits for not installed state and reports completion`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.18.3"))
            var deleteCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    deleteAction = { deleteCalls++ },
                )
            advanceUntilIdle()

            viewModel.requestDelete()
            assertTrue(viewModel.state.value.showDeleteConfirmation)

            viewModel.confirmDelete()
            assertEquals(1, deleteCalls)
            assertTrue(viewModel.state.value.isDeleting)
            assertFalse(viewModel.state.value.showDeleteConfirmation)

            runtimeState.value = LocalRuntimeStatus.NotInstalled
            advanceUntilIdle()

            assertFalse(viewModel.state.value.isDeleting)
            assertTrue(viewModel.state.value.deleteCompleted)
        }

    @Test
    fun `delete timeout clears deleting state and reports error`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.18.3"))
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    deleteTimeoutMillis = 1_000L,
                )
            advanceUntilIdle()

            viewModel.confirmDelete()
            assertTrue(viewModel.state.value.isDeleting)

            advanceTimeBy(1_000L)
            runCurrent()

            assertFalse(viewModel.state.value.isDeleting)
            assertEquals("string/${R.string.runtime_delete_timeout}", viewModel.state.value.error)
        }

    @Test
    fun `repair action is invoked`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Broken("broken"))
            var repairCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    repairAction = { repairCalls++ },
                )
            advanceUntilIdle()

            viewModel.repair()

            assertEquals(1, repairCalls)
            assertNotNull(viewModel.state.value.diagnostics)
        }

    @Test
    fun `development tool state is loaded and install action is invoked`() =
        runTest(dispatcher) {
            // Agent-only runtimes have a Linux environment without an OpenCode server.
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.NotInstalled)
            var installCalls = 0
            var installed = false
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    runtimeEnvironmentInstalledProvider = { true },
                    fullDevelopmentToolsInstalledProvider = { installed },
                    installFullDevelopmentToolsAction = { installCalls++ },
                )
            advanceUntilIdle()

            assertTrue(viewModel.state.value.runtimeEnvironmentInstalled)
            assertFalse(viewModel.state.value.fullDevelopmentToolsInstalled)
            viewModel.installFullDevelopmentTools()
            assertEquals(1, installCalls)
            installed = true
            viewModel.refresh()
            assertTrue(viewModel.state.value.isLoading)
            assertTrue(viewModel.state.value.fullDevelopmentToolsInstalled)
            advanceUntilIdle()
        }

    private fun viewModel(
        runtimeState: MutableStateFlow<LocalRuntimeStatus>,
        diagnosticsProvider: suspend () -> LocalRuntimeDiagnostics = { diagnostics(runtimeState.value) },
        lastOperationState: MutableStateFlow<LocalRuntimeOperationResult?> = MutableStateFlow(null),
        repairAction: () -> Unit = {},
        installFullDevelopmentToolsAction: () -> Unit = {},
        runtimeEnvironmentInstalledProvider: () -> Boolean = { false },
        fullDevelopmentToolsInstalledProvider: () -> Boolean = { false },
        deleteAction: () -> Unit = {},
        deleteTimeoutMillis: Long = 30_000L,
    ) = LocalRuntimeManagementViewModel(
        runtimeState = runtimeState,
        lastOperationState = lastOperationState,
        diagnosticsProvider = { _, _ -> diagnosticsProvider() },
        repairAction = repairAction,
        installFullDevelopmentToolsAction = installFullDevelopmentToolsAction,
        runtimeEnvironmentInstalledProvider = runtimeEnvironmentInstalledProvider,
        fullDevelopmentToolsInstalledProvider = fullDevelopmentToolsInstalledProvider,
        deleteAction = deleteAction,
        getString = { resId -> "string/$resId" },
        deleteTimeoutMillis = deleteTimeoutMillis,
    )

    @Test
    fun `formatRuntimeLastExit formats code and time combinations`() {
        assertEquals(
            "Exit 137 · 23:00",
            formatRuntimeLastExit(
                exitCode = 137,
                exitAtMillis = 1_000L,
                formatTime = { "23:00" },
                codeOnly = { "Exit $it" },
                codeAt = { code, time -> "Exit $code · $time" },
            ),
        )
        assertEquals(
            "Exit 1",
            formatRuntimeLastExit(
                exitCode = 1,
                exitAtMillis = null,
                formatTime = { "23:00" },
                codeOnly = { "Exit $it" },
                codeAt = { code, time -> "Exit $code · $time" },
            ),
        )
        assertEquals(
            "23:00",
            formatRuntimeLastExit(
                exitCode = null,
                exitAtMillis = 1_000L,
                formatTime = { "23:00" },
                codeOnly = { "Exit $it" },
                codeAt = { code, time -> "Exit $code · $time" },
            ),
        )
        assertNull(
            formatRuntimeLastExit(
                exitCode = null,
                exitAtMillis = null,
                formatTime = { "23:00" },
                codeOnly = { "Exit $it" },
                codeAt = { code, time -> "Exit $code · $time" },
            ),
        )
    }

    private fun diagnostics(status: LocalRuntimeStatus) =
        LocalRuntimeDiagnostics(
            status = status,
            version = "1.18.3",
            abi = "arm64-v8a",
            runtimeBytes = 100,
            freeBytes = 200,
            process = LocalRuntimeProcessMetrics(42, 50, 1_000),
            tools = emptyList(),
            logTail = "ok",
            collectedAtMillis = 123,
        )
}
