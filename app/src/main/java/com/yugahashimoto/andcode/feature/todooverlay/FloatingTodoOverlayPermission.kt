package com.yugahashimoto.andcode.feature.todooverlay

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.yugahashimoto.andcode.AndCodeApplication

/** Whether the user has granted "draw over other apps", the system permission the overlay needs. */
fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

/**
 * The draw-over-other-apps grant as composition state.
 *
 * The answer only changes while the app is away in the system permission screen, and the host
 * activity's recomposition is paused while it is stopped - the same trap
 * `rememberAndroidControlStatus` documents - so a cached read would keep showing the pre-settings
 * answer. Collecting foreground returns re-reads it as soon as the app comes back.
 */
@Composable
fun rememberCanDrawOverlays(): Boolean {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(canDrawOverlays(context)) }
    LaunchedEffect(context) {
        val app = context.applicationContext as? AndCodeApplication ?: return@LaunchedEffect
        app.appForeground.foreground.collect { granted = canDrawOverlays(context) }
    }
    return granted
}
