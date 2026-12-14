package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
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

private const val TEST_PAIRING_CODE = "123456"

@OptIn(ExperimentalCoroutinesApi::class)
class AdbSettingsViewModelTest {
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
    fun `adb state is collected from adb state flow`() =
        runTest(dispatcher) {
            val adbState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
            val viewModel =
                viewModel(
                    adbState = adbState,
                )
            advanceUntilIdle()

            assertEquals(AdbConnectionState.Disconnected, viewModel.state.value.adbState)

            adbState.value = AdbConnectionState.Connected(5555)
            advanceUntilIdle()

            assertEquals(AdbConnectionState.Connected(5555), viewModel.state.value.adbState)
        }

    @Test
    fun `adb discovery starts with the screen and again when the pair dialog opens`() =
        runTest(dispatcher) {
            var discoveryCalls = 0
            var checks = 0
            val viewModel =
                viewModel(
                    adbStartDiscovery = { discoveryCalls++ },
                    adbRefreshConnection = { checks++ },
                )
            advanceUntilIdle()

            viewModel.refresh()
            advanceUntilIdle()
            // A paired device should be found without opening the pair dialog first (#606).
            assertEquals(1, discoveryCalls)
            assertEquals(1, checks)
            viewModel.refresh()
            advanceUntilIdle()
            assertEquals(2, checks)

            viewModel.showAdbPairDialog()

            assertTrue(viewModel.state.value.showAdbPairDialog)
            assertEquals(2, discoveryCalls)

            viewModel.dismissAdbPairDialog()
            assertFalse(viewModel.state.value.showAdbPairDialog)
        }

    @Test
    fun `adb pair success closes dialog`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    adbPairAction = { _, _ -> Result.success(Unit) },
                )
            advanceUntilIdle()

            viewModel.showAdbPairDialog()
            viewModel.adbPair(37123, TEST_PAIRING_CODE)
            advanceUntilIdle()

            assertFalse(viewModel.state.value.showAdbPairDialog)
            assertFalse(viewModel.state.value.isAdbPairing)
        }

    @Test
    fun `adb pair failure exposes error`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    adbPairAction = { _, _ -> Result.failure(RuntimeException("pair failed")) },
                )
            advanceUntilIdle()

            viewModel.showAdbPairDialog()
            viewModel.adbPair(37123, TEST_PAIRING_CODE)
            advanceUntilIdle()

            // Shown in the dialog the user is looking at, not behind it.
            assertEquals("pair failed", viewModel.state.value.adbPairError)
            assertTrue(viewModel.state.value.showAdbPairDialog)
            assertEquals(null, viewModel.state.value.error)
            assertFalse(viewModel.state.value.isAdbPairing)

            viewModel.dismissAdbPairDialog()
            assertEquals(null, viewModel.state.value.adbPairError)
        }

    @Test
    fun `adb pair protocol fault explains that the code expired`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    adbPairAction = { _, _ ->
                        Result.failure(
                            RuntimeException(
                                "Enter pairing code: * daemon not running; starting now at tcp:5037\n" +
                                    "* daemon started successfully\n" +
                                    "error: protocol fault (couldn't read status message): Success\n",
                            ),
                        )
                    },
                )
            advanceUntilIdle()

            viewModel.adbPair(37123, TEST_PAIRING_CODE)
            advanceUntilIdle()

            val message = viewModel.state.value.adbPairError.orEmpty()
            // adb's prompt echo and daemon lines are dropped.
            assertTrue(message, message.startsWith("error: protocol fault (couldn't read status message): Success\n\n"))
            assertTrue(message.endsWith("string/${R.string.adb_pair_code_expired_hint}"))
        }

    @Test
    fun `adb connect success clears connecting state`() =
        runTest(dispatcher) {
            val viewModel =
                viewModel(
                    adbConnectAction = { Result.success(Unit) },
                )
            advanceUntilIdle()

            viewModel.adbConnect(5555)
            advanceUntilIdle()

            assertFalse(viewModel.state.value.isAdbConnecting)
        }

    @Test
    fun `overlapping refreshes share one device query`() =
        runTest(dispatcher) {
            var calls = 0
            val viewModel = viewModel(adbRefreshConnection = { calls++ })
            viewModel.refresh()
            viewModel.refresh()
            advanceUntilIdle()
            assertEquals(1, calls)
        }

    private fun viewModel(
        adbState: MutableStateFlow<AdbConnectionState> = MutableStateFlow(AdbConnectionState.Disconnected),
        adbPairAction: suspend (Int, String) -> Result<Unit> = { _, _ -> Result.success(Unit) },
        adbConnectAction: suspend (Int) -> Result<Unit> = { Result.success(Unit) },
        adbRefreshConnection: suspend () -> Unit = {},
        adbStartDiscovery: () -> Unit = {},
    ) = AdbSettingsViewModel(
        getString = { resId -> "string/$resId" },
        adbState = adbState,
        adbPairAction = adbPairAction,
        adbConnectAction = adbConnectAction,
        adbDisconnectAction = { Result.success(Unit) },
        adbRefreshConnection = adbRefreshConnection,
        adbStartDiscovery = adbStartDiscovery,
        adbStopDiscovery = {},
    )
}
