package com.yugahashimoto.andcode.feature.androidcontrol

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/**
 * Which Android-level capabilities the and-code-android MCP server can use.
 *
 * The MCP server itself is controlled by
 * [com.yugahashimoto.andcode.data.settings.AppPreferences.androidDeviceControlEnabled]; this only
 * reports the OS permissions on top of it, which the user grants outside the app. Unlike
 * [CapabilitiesStatus]'s accessibility and notification flags, which ask whether the service is
 * bound right now, these ask whether the user has allowed it - the two differ while the system is
 * reconnecting a service, and the settings UI is about the permission the user just granted.
 */
data class AndroidControlStatus(
    val accessibilityGranted: Boolean = false,
    val notificationAccessGranted: Boolean = false,
    val adbConnected: Boolean = false,
)

/**
 * Reads [AndroidControlStatus] for the current composition.
 *
 * The permission reads are plain queries that only change while the app is away in the system
 * settings screen, so the state is refreshed from a collector rather than from `remember` keys: the
 * host activity's recomposition is paused while it is stopped, which would let a `remember` cache
 * the pre-settings answer across the whole trip. Collecting keeps the value current and marks it
 * for redraw as soon as the app comes back.
 */
@Composable
fun rememberAndroidControlStatus(): AndroidControlStatus {
    val context = LocalContext.current
    val app = context.applicationContext as? AndCodeApplication
    var status by remember(context) {
        mutableStateOf(
            readAndroidControlStatus(
                context = context,
                adbConnected = app?.adbConnectionManager?.state?.value is AdbConnectionState.Connected,
            ),
        )
    }

    LaunchedEffect(context, app) {
        val application = app ?: return@LaunchedEffect
        combine(application.appForeground.foreground, application.adbConnectionManager.state) { _, adbState ->
            adbState is AdbConnectionState.Connected
        }.collect { adbConnected ->
            status = readAndroidControlStatus(context, adbConnected)
        }
    }

    // A terminal can connect to this phone without going through the pairing screen.
    LaunchedEffect(app) {
        val application = app ?: return@LaunchedEffect
        application.appForeground.foreground.collectLatest { visible ->
            if (visible) application.adbConnectionManager.refreshExistingConnection()
        }
    }

    return status
}

private fun readAndroidControlStatus(
    context: Context,
    adbConnected: Boolean,
): AndroidControlStatus =
    AndroidControlStatus(
        accessibilityGranted = isAccessibilityServiceEnabled(context),
        notificationAccessGranted =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
        adbConnected = adbConnected,
    )

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
    return manager
        .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { info ->
            val service = info.resolveInfo?.serviceInfo ?: return@any false
            service.packageName == context.packageName && service.name == AndCodeAccessibilityService::class.java.name
        }
}
