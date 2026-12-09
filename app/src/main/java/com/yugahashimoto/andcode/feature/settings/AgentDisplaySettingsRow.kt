package com.yugahashimoto.andcode.feature.settings

import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayState
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplayUnavailable
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.agentDisplayUnavailableReason

/**
 * "Run agent apps in the background": the user-only switch for the agent display.
 *
 * Kept as its own composable that reads the setting itself, rather than taking more parameters on
 * [SettingsScreenV2], which is already well past the size limits (its baseline entries are tied to
 * its exact signature).
 *
 * The switch can only be turned *on* while it could work, and the reason is written under it
 * otherwise. It can always be turned *off*: a user whose Wireless Debugging dropped must still be
 * able to withdraw the setting.
 */
@Composable
internal fun AgentDisplaySettingsRow(
    androidControlEnabled: Boolean,
    adbConnected: Boolean,
) {
    val app = LocalContext.current.applicationContext as? AndCodeApplication ?: return
    val preferences by app.preferences.state.collectAsState()
    val checked = preferences.androidAgentDisplayEnabled
    val unavailable = agentDisplayUnavailableReason(androidControlEnabled, Build.VERSION.SDK_INT, adbConnected)
    val displayState by app.agentDisplaySession.state.collectAsState()
    val description = stringResource(R.string.android_agent_display_subtitle)
    val reason =
        when (unavailable) {
            null -> null
            AgentDisplayUnavailable.ANDROID_CONTROL_OFF -> stringResource(R.string.android_agent_display_needs_control)
            AgentDisplayUnavailable.ANDROID_TOO_OLD -> stringResource(R.string.android_agent_display_needs_android_11)
            AgentDisplayUnavailable.ADB_NOT_CONNECTED -> stringResource(R.string.android_agent_display_needs_adb)
        }
    val status = if (checked) agentDisplayStatusText(displayState) else null
    val subtitle = listOfNotNull(description, reason, status).joinToString("\n")
    SettingsToggleRow(
        icon = Icons.Default.Smartphone,
        title = stringResource(R.string.android_agent_display_title),
        subtitle = subtitle,
        checked = checked,
        onCheckedChange = app.preferences::setAndroidAgentDisplayEnabled,
        enabled = unavailable == null || checked,
    )
}

/** The line under the switch while the setting is on, or null when there is nothing to say. */
@Composable
private fun agentDisplayStatusText(state: AgentDisplayState): String? =
    when (state) {
        AgentDisplayState.Off -> null
        AgentDisplayState.Starting -> stringResource(R.string.android_agent_display_status_starting)
        is AgentDisplayState.Ready -> stringResource(R.string.android_agent_display_status_running, state.displayId)
        is AgentDisplayState.Lost -> stringResource(R.string.android_agent_display_status_lost, state.reason)
    }
