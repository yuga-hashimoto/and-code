package com.yugahashimoto.andcode.feature.settings

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlStatus
import com.yugahashimoto.andcode.ui.components.SectionCard

/**
 * Shown right after the user turns on the and-code-android MCP server.
 *
 * Android does not let an app grant accessibility or notification access by itself, so the only
 * thing the app can do is take the user to the exact screen that does. Every row here is one of
 * those shortcuts, with the current state next to it so it is obvious which ones are still missing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AndroidControlSetupSheet(
    status: AndroidControlStatus,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenAdb: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.android_control_setup_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.android_control_setup_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!com.yugahashimoto.andcode.BuildConfig.IS_PLAY_DISTRIBUTION) {
                        PermissionSetupRow(
                            icon = Icons.Default.Build,
                            title = stringResource(R.string.android_accessibility_settings_row),
                            statusText =
                                stringResource(
                                    if (status.accessibilityGranted) {
                                        R.string.android_control_status_granted
                                    } else {
                                        R.string.android_control_status_not_granted
                                    },
                                ),
                            granted = status.accessibilityGranted,
                            onClick = onOpenAccessibility,
                        )
                        PermissionSetupRow(
                            icon = Icons.Default.Notifications,
                            title = stringResource(R.string.android_notification_access_settings_row),
                            statusText =
                                stringResource(
                                    if (status.notificationAccessGranted) {
                                        R.string.android_control_status_granted
                                    } else {
                                        R.string.android_control_status_not_granted
                                    },
                                ),
                            granted = status.notificationAccessGranted,
                            onClick = onOpenNotificationAccess,
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        PermissionSetupRow(
                            icon = Icons.Default.Terminal,
                            title = stringResource(R.string.android_adb_settings_row),
                            statusText =
                                stringResource(
                                    if (status.adbConnected) {
                                        R.string.android_control_status_connected
                                    } else {
                                        R.string.android_control_status_disconnected
                                    },
                                ),
                            granted = status.adbConnected,
                            onClick = onOpenAdb,
                        )
                    }
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.android_control_setup_close))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PermissionSetupRow(
    icon: ImageVector,
    title: String,
    statusText: String,
    granted: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
        )
        StatusPill(text = statusText, active = granted)
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
