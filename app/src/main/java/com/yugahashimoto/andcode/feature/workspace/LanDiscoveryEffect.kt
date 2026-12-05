package com.yugahashimoto.andcode.feature.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.withTimeoutOrNull

private const val DISCOVERY_TIMEOUT_MILLIS = 10_000L

@Composable
internal fun LanDiscoveryEffect(
    enabled: Boolean,
    onScanning: (Boolean) -> Unit,
    onServer: (DiscoveredServer) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reportScanning by rememberUpdatedState(onScanning)
    val reportServer by rememberUpdatedState(onServer)
    LaunchedEffect(enabled, context, lifecycle) {
        if (!enabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val discovery = LanDiscovery.create(context) ?: return@repeatOnLifecycle
            reportScanning(true)
            try {
                withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) {
                    // Discovery is optional; manual entry remains available on platform errors.
                    discovery.discover().catch { }.collect { reportServer(it) }
                }
            } finally {
                reportScanning(false)
            }
        }
    }
}
