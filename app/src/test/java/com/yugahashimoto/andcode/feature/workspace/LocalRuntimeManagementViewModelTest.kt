package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.DevelopmentToolGroup
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeEnvironmentState
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeProcessMetrics
import kotlinx.coroutines.CompletableDeferred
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
    fun `when no group is installed all groups start ticked and apply installs selected ones`() =
        runTest(dispatcher) {
            // Agent-only runtimes have a Linux environment without an OpenCode server.
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.NotInstalled)
            var env = LocalRuntimeEnvironmentState(environmentInstalled = true)
            var appliedInstall: Set<DevelopmentToolGroup>? = null
            var appliedExcluded: Set<DevelopmentToolGroup>? = null
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { toInstall, excluded ->
                        appliedInstall = toInstall
                        appliedExcluded = excluded
                        true
                    },
                )
            advanceUntilIdle()

            assertTrue(viewModel.state.value.runtimeEnvironmentInstalled)
            assertEquals(DevelopmentToolGroup.ALL, viewModel.state.value.selectedToolGroups)
            assertTrue(viewModel.state.value.hasToolGroupChanges)

            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)
            viewModel.toggleToolGroup(DevelopmentToolGroup.C_CPP)
            viewModel.applyToolGroups()
            advanceUntilIdle()

            val expectedSelection = DevelopmentToolGroup.ALL - setOf(DevelopmentToolGroup.GO, DevelopmentToolGroup.C_CPP)
            assertEquals(expectedSelection, appliedInstall)
            assertEquals(emptySet<DevelopmentToolGroup>(), appliedExcluded)

            // Once installation finishes, refreshing picks up the new installed groups.
            env = env.copy(installedAlpineToolGroups = expectedSelection)
            viewModel.refresh()
            advanceUntilIdle()

            assertEquals(expectedSelection, viewModel.state.value.selectedToolGroups)
            assertFalse(viewModel.state.value.hasToolGroupChanges)
        }

    @Test
    fun `installed groups without excluded ones start ticked and button saves unticked and installs newly ticked`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.19.6"))
            var env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
                    excludedToolGroupsOnRebuild = setOf(DevelopmentToolGroup.GO),
                )
            val calls = mutableListOf<Pair<Set<DevelopmentToolGroup>, Set<DevelopmentToolGroup>>>()
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { toInstall, excluded ->
                        calls += toInstall to excluded
                        env = env.copy(excludedToolGroupsOnRebuild = excluded)
                        true
                    },
                )
            advanceUntilIdle()

            // GO is excluded on rebuild so only BASICS and NODE_JS start ticked, with nothing changed.
            assertEquals(setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS), viewModel.state.value.selectedToolGroups)
            assertFalse(viewModel.state.value.hasToolGroupChanges)

            // Re-tick GO (cancels leaving it out) and untick NODE_JS (saves for next rebuild) without installing anything.
            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)
            viewModel.toggleToolGroup(DevelopmentToolGroup.NODE_JS)
            assertTrue(viewModel.state.value.hasToolGroupChanges)
            viewModel.applyToolGroups()
            advanceUntilIdle()

            assertEquals(
                listOf(emptySet<DevelopmentToolGroup>() to setOf(DevelopmentToolGroup.NODE_JS)),
                calls,
            )
            assertEquals(setOf(DevelopmentToolGroup.NODE_JS), viewModel.state.value.environmentState.excludedToolGroupsOnRebuild)
            assertFalse(viewModel.state.value.hasToolGroupChanges)

            // Tick PYTHON (new install) and untick BASICS (new exclusion) in one button press.
            viewModel.toggleToolGroup(DevelopmentToolGroup.PYTHON)
            viewModel.toggleToolGroup(DevelopmentToolGroup.BASICS)
            viewModel.applyToolGroups()
            advanceUntilIdle()

            assertEquals(
                setOf(DevelopmentToolGroup.PYTHON) to setOf(DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.BASICS),
                calls.last(),
            )
            // Newly ticked PYTHON stays ticked while its installation runs.
            assertTrue(DevelopmentToolGroup.PYTHON in viewModel.state.value.selectedToolGroups)
        }

    @Test
    fun `adding Antigravity ticks only the groups chosen before`() =
        runTest(dispatcher) {
            val chosen = setOf(DevelopmentToolGroup.PYTHON, DevelopmentToolGroup.GO)
            // Its Debian environment starts without any group, while Alpine keeps the prior choice.
            val env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = chosen,
                    installedDebianToolGroups = emptySet(),
                    includesDebian = true,
                )
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.6")),
                    environmentStateProvider = { env },
                )
            advanceUntilIdle()

            assertEquals(chosen, viewModel.state.value.selectedToolGroups)
            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.groupsToInstall)
            assertEquals(chosen, viewModel.state.value.missingDebianToolGroups)
            assertFalse(viewModel.state.value.installForAntigravity)
            assertFalse(viewModel.state.value.hasToolGroupChanges)
            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.pendingExcludedToolGroupsOnRebuild)
        }

    @Test
    fun `an empty choice stays empty but an environment without a choice ticks everything`() {
        val untouched = LocalRuntimeEnvironmentState(environmentInstalled = true)

        assertEquals(DevelopmentToolGroup.ALL, defaultSelectedToolGroups(untouched))
        assertEquals(emptySet<DevelopmentToolGroup>(), defaultSelectedToolGroups(untouched.copy(toolGroupsChosen = true)))
    }

    @Test
    fun `unticking one group when Debian lacks others installs nothing`() =
        runTest(dispatcher) {
            val chosen = setOf(DevelopmentToolGroup.PYTHON, DevelopmentToolGroup.GO)
            var env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = chosen,
                    installedDebianToolGroups = emptySet(),
                    includesDebian = true,
                )
            var appliedInstall: Set<DevelopmentToolGroup>? = null
            var appliedExcluded: Set<DevelopmentToolGroup>? = null
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.6")),
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { toInstall, excluded ->
                        appliedInstall = toInstall
                        appliedExcluded = excluded
                        env = env.copy(excludedToolGroupsOnRebuild = excluded)
                        true
                    },
                )
            advanceUntilIdle()

            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)

            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.groupsToInstall)
            assertEquals(setOf(DevelopmentToolGroup.PYTHON), viewModel.state.value.missingDebianToolGroups)
            assertEquals(setOf(DevelopmentToolGroup.GO), viewModel.state.value.pendingExcludedToolGroupsOnRebuild)
            assertTrue(viewModel.state.value.hasToolGroupChanges)

            viewModel.applyToolGroups()
            advanceUntilIdle()

            assertEquals(emptySet<DevelopmentToolGroup>(), appliedInstall)
            assertEquals(setOf(DevelopmentToolGroup.GO), appliedExcluded)
            assertFalse(viewModel.state.value.hasToolGroupChanges)
        }

    @Test
    fun `also install for Antigravity row off installs only newly ticked groups and on installs missing Debian groups too`() =
        runTest(dispatcher) {
            val chosen = setOf(DevelopmentToolGroup.PYTHON, DevelopmentToolGroup.GO)
            val env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = chosen,
                    installedDebianToolGroups = emptySet(),
                    includesDebian = true,
                )
            val calls = mutableListOf<Pair<Set<DevelopmentToolGroup>, Set<DevelopmentToolGroup>>>()
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.6")),
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { toInstall, excluded ->
                        calls += toInstall to excluded
                        true
                    },
                )
            advanceUntilIdle()

            // With the extra row off, ticking Node.js installs only Node.js (never PYTHON/GO).
            viewModel.toggleToolGroup(DevelopmentToolGroup.NODE_JS)
            assertFalse(viewModel.state.value.installForAntigravity)
            assertEquals(setOf(DevelopmentToolGroup.NODE_JS), viewModel.state.value.groupsToInstall)
            viewModel.applyToolGroups()
            advanceUntilIdle()
            assertEquals(
                setOf(DevelopmentToolGroup.NODE_JS) to emptySet<DevelopmentToolGroup>(),
                calls.last(),
            )

            // Untick Node.js and turn the extra row on: only Debian's missing groups are queued.
            viewModel.toggleToolGroup(DevelopmentToolGroup.NODE_JS)
            viewModel.toggleInstallForAntigravity()
            assertTrue(viewModel.state.value.installForAntigravity)
            assertEquals(chosen, viewModel.state.value.groupsToInstall)
            assertTrue(viewModel.state.value.hasToolGroupChanges)
            viewModel.applyToolGroups()
            advanceUntilIdle()
            assertEquals(chosen to emptySet<DevelopmentToolGroup>(), calls.last())

            // Unticking every installed Alpine group hides the extra row and turns it back off.
            viewModel.toggleToolGroup(DevelopmentToolGroup.PYTHON)
            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)
            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.missingDebianToolGroups)
            assertFalse(viewModel.state.value.installForAntigravity)
        }

    @Test
    fun `groups present only in Debian do no harm`() =
        runTest(dispatcher) {
            val env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = setOf(DevelopmentToolGroup.BASICS),
                    installedDebianToolGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                    includesDebian = true,
                )
            val viewModel =
                viewModel(
                    runtimeState = MutableStateFlow(LocalRuntimeStatus.Ready("1.19.6")),
                    environmentStateProvider = { env },
                )
            advanceUntilIdle()

            assertEquals(setOf(DevelopmentToolGroup.BASICS), viewModel.state.value.selectedToolGroups)
            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.missingDebianToolGroups)
            assertEquals(emptySet<DevelopmentToolGroup>(), viewModel.state.value.groupsToInstall)
            assertFalse(viewModel.state.value.hasToolGroupChanges)

            viewModel.toggleInstallForAntigravity()
            assertFalse(viewModel.state.value.installForAntigravity)

            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)
            assertEquals(setOf(DevelopmentToolGroup.GO), viewModel.state.value.groupsToInstall)
            assertTrue(viewModel.state.value.hasToolGroupChanges)
        }

    @Test
    fun `applying tool groups marks card busy, blocks second tap, and keeps ticks across diagnostics refresh`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.19.6"))
            var env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                )
            val releaseApply = CompletableDeferred<Unit>()
            var applyCalls = 0
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { _, excluded ->
                        applyCalls++
                        // Exclusion is written to disk before the install finishes starting.
                        env = env.copy(excludedToolGroupsOnRebuild = excluded)
                        releaseApply.await()
                        true
                    },
                )
            advanceUntilIdle()

            viewModel.toggleToolGroup(DevelopmentToolGroup.GO)
            viewModel.toggleToolGroup(DevelopmentToolGroup.PYTHON)
            val expectedSelection = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.PYTHON)

            viewModel.applyToolGroups()
            assertTrue(viewModel.state.value.isApplyingToolGroups)
            runCurrent()

            // Second taps and checkbox toggles are ignored while applying.
            viewModel.applyToolGroups()
            viewModel.toggleToolGroup(DevelopmentToolGroup.NODE_JS)
            assertEquals(1, applyCalls)
            assertEquals(expectedSelection, viewModel.state.value.selectedToolGroups)

            // A diagnostics refresh seeing the newly saved exclusion does not wipe the newly ticked group.
            viewModel.refresh()
            runCurrent()
            assertEquals(expectedSelection, viewModel.state.value.selectedToolGroups)

            releaseApply.complete(Unit)
            advanceUntilIdle()

            assertFalse(viewModel.state.value.isApplyingToolGroups)
            assertEquals(1, applyCalls)
            assertEquals(expectedSelection, viewModel.state.value.selectedToolGroups)
            assertEquals(setOf(DevelopmentToolGroup.GO), viewModel.state.value.environmentState.excludedToolGroupsOnRebuild)
        }

    @Test
    fun `refused foreground service start shows start failed error and keeps ticks`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.19.6"))
            val env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = setOf(DevelopmentToolGroup.BASICS),
                )
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    environmentStateProvider = { env },
                    applyToolGroupsAction = { _, _ -> false },
                )
            advanceUntilIdle()

            viewModel.toggleToolGroup(DevelopmentToolGroup.PYTHON)
            viewModel.applyToolGroups()
            advanceUntilIdle()

            assertFalse(viewModel.state.value.isApplyingToolGroups)
            assertEquals(
                "string/${R.string.runtime_full_development_tools_start_failed}",
                viewModel.state.value.error,
            )
            assertTrue(DevelopmentToolGroup.PYTHON in viewModel.state.value.selectedToolGroups)
        }

    @Test
    fun `refreshing diagnostics does not reset user ticks while choosing`() =
        runTest(dispatcher) {
            val runtimeState = MutableStateFlow<LocalRuntimeStatus>(LocalRuntimeStatus.Ready("1.19.6"))
            val env =
                LocalRuntimeEnvironmentState(
                    environmentInstalled = true,
                    installedAlpineToolGroups = setOf(DevelopmentToolGroup.BASICS),
                )
            val viewModel =
                viewModel(
                    runtimeState = runtimeState,
                    environmentStateProvider = { env },
                )
            advanceUntilIdle()

            viewModel.toggleToolGroup(DevelopmentToolGroup.NODE_JS)
            viewModel.toggleToolGroup(DevelopmentToolGroup.BASICS)
            assertEquals(setOf(DevelopmentToolGroup.NODE_JS), viewModel.state.value.selectedToolGroups)

            viewModel.refresh()
            advanceUntilIdle()

            assertEquals(setOf(DevelopmentToolGroup.NODE_JS), viewModel.state.value.selectedToolGroups)
            assertTrue(viewModel.state.value.hasToolGroupChanges)
        }

    private fun viewModel(
        runtimeState: MutableStateFlow<LocalRuntimeStatus>,
        diagnosticsProvider: suspend () -> LocalRuntimeDiagnostics = { diagnostics(runtimeState.value) },
        lastOperationState: MutableStateFlow<LocalRuntimeOperationResult?> = MutableStateFlow(null),
        repairAction: () -> Unit = {},
        applyToolGroupsAction: suspend (Set<DevelopmentToolGroup>, Set<DevelopmentToolGroup>) -> Boolean = { _, _ -> true },
        environmentStateProvider: () -> LocalRuntimeEnvironmentState = { LocalRuntimeEnvironmentState() },
        deleteAction: () -> Unit = {},
        deleteTimeoutMillis: Long = 30_000L,
    ) = LocalRuntimeManagementViewModel(
        runtimeState = runtimeState,
        lastOperationState = lastOperationState,
        diagnosticsProvider = { _, _ -> diagnosticsProvider() },
        repairAction = repairAction,
        applyToolGroupsAction = applyToolGroupsAction,
        environmentStateProvider = environmentStateProvider,
        deleteAction = deleteAction,
        getString = { resId -> "string/$resId" },
        deleteTimeoutMillis = deleteTimeoutMillis,
    )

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
