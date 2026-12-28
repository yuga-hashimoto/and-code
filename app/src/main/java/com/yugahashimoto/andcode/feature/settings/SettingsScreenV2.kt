package com.yugahashimoto.andcode.feature.settings

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FormatSize
import androidx.compose.material.icons.filled.HistoryToggleOff
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Numbers
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Percent
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.update.AppUpdate
import com.yugahashimoto.andcode.feature.androidcontrol.rememberAndroidControlStatus
import com.yugahashimoto.andcode.feature.chat.CompactionMode
import com.yugahashimoto.andcode.feature.chat.CompactionPolicy
import com.yugahashimoto.andcode.feature.chat.SendBehavior
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.AppTheme
import com.yugahashimoto.andcode.ui.theme.Spacing
import com.yugahashimoto.andcode.ui.theme.supportsDynamicColor
import kotlin.math.roundToInt

/** Compact settings landing screen backed only by real destinations and state. */
@Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
@Composable
fun SettingsScreenV2(
    assistantConfigured: Boolean,
    notificationsEnabled: Boolean,
    onToggleNotifications: (Boolean) -> Unit,
    analyticsEnabled: Boolean = false,
    onToggleAnalytics: (Boolean) -> Unit = {},
    onOpenDrawer: () -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onOpenVoiceSettings: () -> Unit,
    onOpenProviderSettings: () -> Unit,
    onOpenAgentSettings: () -> Unit = {},
    onOpenGitHubSettings: () -> Unit = {},
    onOpenAdb: () -> Unit,
    onOpenLocalRuntime: () -> Unit,
    onOpenGuestBrowser: () -> Unit = {},
    guestBrowserAgentControlEnabled: Boolean = false,
    onToggleGuestBrowserAgentControl: (Boolean) -> Unit = {},
    androidDeviceControlEnabled: Boolean = false,
    onToggleAndroidDeviceControl: (Boolean) -> Unit = {},
    androidApkInstallEnabled: Boolean = false,
    onToggleAndroidApkInstall: (Boolean) -> Unit = {},
    rootExecMode: String = "disabled",
    onRootExecModeChange: (String) -> Unit = {},
    termuxExecMode: String = "disabled",
    onTermuxExecModeChange: (String) -> Unit = {},
    onClearPrivilegedAuditLog: () -> Unit = {},
    onOpenAndroidAccessibilitySettings: () -> Unit = {},
    onOpenAndroidNotificationAccessSettings: () -> Unit = {},
    onOpenRemoteConnection: () -> Unit,
    onOpenWorkspaces: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenSupport: () -> Unit = {},
    onOpenMcp: () -> Unit = {},
    onOpenServerInfo: () -> Unit = {},
    onOpenLegal: () -> Unit = {},
    /** A newer release on GitHub (#928); only the GitHub build looks for one. */
    availableUpdate: AppUpdate? = null,
    onOpenUpdate: (AppUpdate) -> Unit = {},
    currentTheme: String = "dark",
    onThemeChange: (String) -> Unit = {},
    currentLanguage: String = "system",
    onLanguageChange: (String) -> Unit = {},
    uiFontSize: Int = 16,
    onUiFontSizeChange: (Int) -> Unit = {},
    codeFontSize: Int = 12,
    onCodeFontSizeChange: (Int) -> Unit = {},
    syntaxTheme: String = "one-dark",
    onSyntaxThemeChange: (String) -> Unit = {},
    hapticsEnabled: Boolean = true,
    onHapticsEnabledChange: (Boolean) -> Unit = {},
    isTablet: Boolean = false,
    toolCallDetailLevel: String = "detailed",
    onToolCallDetailLevelChange: (String) -> Unit = {},
    autoExpandReasoning: Boolean = false,
    onAutoExpandReasoningChange: (Boolean) -> Unit = {},
    sendBehavior: String = "auto",
    onSendBehaviorChange: (String) -> Unit = {},
    enterToSend: Boolean = false,
    onEnterToSendChange: (Boolean) -> Unit = {},
    floatingTodoOverlayEnabled: Boolean = false,
    onToggleFloatingTodoOverlay: (Boolean) -> Unit = {},
    floatingTodoOverlayPermissionGranted: Boolean = true,
    onOpenFloatingTodoOverlayPermission: () -> Unit = {},
    onOpenAgentInstructions: () -> Unit = {},
    onOpenProjectActions: () -> Unit = {},
    compactionMode: String = "auto",
    onCompactionModeChange: (String) -> Unit = {},
    compactionThresholdPercent: Int = CompactionPolicy.DEFAULT_THRESHOLD_PERCENT,
    onCompactionThresholdPercentChange: (Int) -> Unit = {},
    autoArchiveStaleEnabled: Boolean = false,
    onAutoArchiveStaleEnabledChange: (Boolean) -> Unit = {},
    autoArchiveStaleDays: Int = 30,
    onAutoArchiveStaleDaysChange: (Int) -> Unit = {},
    autoArchiveMaxSessionsEnabled: Boolean = false,
    onAutoArchiveMaxSessionsEnabledChange: (Boolean) -> Unit = {},
    autoArchiveMaxSessions: Int = 50,
    onAutoArchiveMaxSessionsChange: (Int) -> Unit = {},
    wakeWordEnabled: Boolean = false,
    keepRuntimeBetweenTurns: Boolean = false,
    onKeepRuntimeBetweenTurnsChange: (Boolean) -> Unit = {},
) {
    var showThemeDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showUiFontDialog by remember { mutableStateOf(false) }
    var showCodeFontDialog by remember { mutableStateOf(false) }
    var showSyntaxThemeDialog by remember { mutableStateOf(false) }
    var showCompactionThresholdDialog by remember { mutableStateOf(false) }
    var showAutoArchiveStaleDaysDialog by remember { mutableStateOf(false) }
    var showAutoArchiveMaxSessionsDialog by remember { mutableStateOf(false) }
    var showRootExecModeDialog by remember { mutableStateOf(false) }
    var showTermuxExecModeDialog by remember { mutableStateOf(false) }
    var showClearAuditLogDialog by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    stringResource(R.string.nav_settings),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            navigationIcon = {
                IconButton(onClick = onOpenDrawer) {
                    Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.menu_description))
                }
            },
            colors =
                TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                ),
        )

        val settingsListContent: @Composable () -> Unit = {
            SettingsSection(title = stringResource(R.string.section_assistant_settings)) {
                SettingsRow(
                    icon = Icons.Default.Home,
                    title = stringResource(R.string.settings_home_assistant_row),
                    trailing = {
                        StatusPill(
                            text =
                                if (assistantConfigured) {
                                    stringResource(R.string.assistant_enabled_pill)
                                } else {
                                    stringResource(R.string.assistant_disabled_pill)
                                },
                            active = assistantConfigured,
                        )
                    },
                    onClick = onOpenAssistantSettings,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Mic,
                    title = stringResource(R.string.settings_wake_word_row),
                    value =
                        if (wakeWordEnabled) {
                            stringResource(R.string.wake_word_active)
                        } else {
                            stringResource(R.string.wake_word_inactive)
                        },
                    onClick = onOpenVoiceSettings,
                )
            }

            SettingsSection(title = stringResource(R.string.section_appearance_settings)) {
                SettingsRow(
                    icon = Icons.Default.Palette,
                    title = stringResource(R.string.theme_row),
                    value = currentTheme.replaceFirstChar { it.uppercase() },
                    onClick = { showThemeDialog = true },
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Translate,
                    title = stringResource(R.string.language_row),
                    value = languageDisplayName(currentLanguage),
                    onClick = { showLanguageDialog = true },
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.FormatSize,
                    title = stringResource(R.string.ui_font_size_row),
                    value = "${uiFontSize}sp",
                    onClick = { showUiFontDialog = true },
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.DataObject,
                    title = stringResource(R.string.code_font_size_row),
                    value = "${codeFontSize}sp",
                    onClick = { showCodeFontDialog = true },
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Code,
                    title = stringResource(R.string.syntax_theme_row),
                    value = syntaxTheme,
                    onClick = { showSyntaxThemeDialog = true },
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Vibration,
                    title = stringResource(R.string.haptics_row),
                    subtitle = stringResource(R.string.haptics_row_description),
                    checked = hapticsEnabled,
                    onCheckedChange = onHapticsEnabledChange,
                )
            }

            SettingsSection(title = stringResource(R.string.section_chat_settings)) {
                SettingsRow(
                    icon = Icons.Default.Tune,
                    title = stringResource(R.string.tool_call_detail_row),
                    value =
                        if (toolCallDetailLevel == "detailed") {
                            stringResource(R.string.tool_call_detailed)
                        } else {
                            stringResource(R.string.tool_call_overview)
                        },
                    onClick = {
                        onToolCallDetailLevelChange(
                            if (toolCallDetailLevel == "detailed") "overview" else "detailed",
                        )
                    },
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Psychology,
                    title = stringResource(R.string.auto_expand_reasoning_row),
                    checked = autoExpandReasoning,
                    onCheckedChange = onAutoExpandReasoningChange,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.AutoMirrored.Filled.Send,
                    title = stringResource(R.string.send_behavior_row),
                    value = stringResource(SendBehavior.entries.find { it.key == sendBehavior }?.label ?: R.string.send_behavior_auto),
                    onClick = {
                        val modes = SendBehavior.entries
                        val next = modes.indexOfFirst { it.key == sendBehavior } + 1
                        onSendBehaviorChange(modes.getOrNull(next)?.key ?: "auto")
                    },
                )
                SettingsDivider()
                val compaction = CompactionMode.fromKey(compactionMode)
                SettingsRow(
                    icon = Icons.Default.Compress,
                    title = stringResource(R.string.compaction_mode_row),
                    value =
                        stringResource(
                            when (compaction) {
                                CompactionMode.AUTOMATIC -> R.string.compaction_mode_auto
                                CompactionMode.ASK -> R.string.compaction_mode_ask
                                CompactionMode.OFF -> R.string.compaction_mode_off
                            },
                        ),
                    onClick = {
                        val modes = CompactionMode.entries
                        onCompactionModeChange(modes[(compaction.ordinal + 1) % modes.size].key)
                    },
                )
                if (compaction != CompactionMode.OFF) {
                    SettingsDivider()
                    SettingsRow(
                        icon = Icons.Default.Percent,
                        title = stringResource(R.string.compaction_threshold_row),
                        value = stringResource(R.string.compaction_threshold_value, compactionThresholdPercent),
                        onClick = { showCompactionThresholdDialog = true },
                    )
                }
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.AutoMirrored.Filled.KeyboardReturn,
                    title = stringResource(R.string.enter_to_send_row),
                    checked = enterToSend,
                    onCheckedChange = onEnterToSendChange,
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.PictureInPictureAlt,
                    title = stringResource(R.string.floating_todo_overlay_row),
                    subtitle = stringResource(R.string.floating_todo_overlay_row_description),
                    checked = floatingTodoOverlayEnabled,
                    onCheckedChange = onToggleFloatingTodoOverlay,
                )
                if (floatingTodoOverlayEnabled && !floatingTodoOverlayPermissionGranted) {
                    SettingsDivider()
                    SettingsRow(
                        icon = Icons.Default.PictureInPictureAlt,
                        title = stringResource(R.string.floating_todo_overlay_permission_row),
                        trailing = {
                            StatusPill(
                                text = stringResource(R.string.floating_todo_overlay_permission_not_granted),
                                active = false,
                            )
                        },
                        onClick = onOpenFloatingTodoOverlayPermission,
                    )
                }
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.DataObject,
                    title = stringResource(R.string.agent_instructions_row),
                    onClick = onOpenAgentInstructions,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.PlayArrow,
                    title = stringResource(R.string.project_actions_settings_row),
                    onClick = onOpenProjectActions,
                )
            }

            SettingsSection(title = stringResource(R.string.section_sessions_settings)) {
                SettingsToggleRow(
                    icon = Icons.Default.HistoryToggleOff,
                    title = stringResource(R.string.auto_archive_stale_row),
                    subtitle = stringResource(R.string.auto_archive_stale_row_description),
                    checked = autoArchiveStaleEnabled,
                    onCheckedChange = onAutoArchiveStaleEnabledChange,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Event,
                    title = stringResource(R.string.auto_archive_stale_days_row),
                    value = pluralStringResource(R.plurals.auto_archive_stale_days_value, autoArchiveStaleDays, autoArchiveStaleDays),
                    onClick = { showAutoArchiveStaleDaysDialog = true },
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.FilterList,
                    title = stringResource(R.string.auto_archive_max_sessions_row),
                    subtitle = stringResource(R.string.auto_archive_max_sessions_row_description),
                    checked = autoArchiveMaxSessionsEnabled,
                    onCheckedChange = onAutoArchiveMaxSessionsEnabledChange,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Numbers,
                    title = stringResource(R.string.auto_archive_max_sessions_value_row),
                    value = autoArchiveMaxSessions.toString(),
                    onClick = { showAutoArchiveMaxSessionsDialog = true },
                )
            }

            SettingsSection(title = stringResource(R.string.section_system_settings)) {
                SettingsRow(
                    icon = Icons.Default.SmartToy,
                    title = stringResource(R.string.settings_agents_row),
                    onClick = onOpenAgentSettings,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Code,
                    title = "GitHub / Git Operations",
                    onClick = onOpenGitHubSettings,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Build,
                    title = stringResource(R.string.server_info_settings_row),
                    onClick = onOpenServerInfo,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Terminal,
                    title = stringResource(R.string.settings_local_runtime_row),
                    onClick = onOpenLocalRuntime,
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Terminal,
                    title = stringResource(R.string.keep_runtime_between_turns_row),
                    subtitle = stringResource(R.string.keep_runtime_between_turns_row_description),
                    checked = keepRuntimeBetweenTurns,
                    onCheckedChange = onKeepRuntimeBetweenTurnsChange,
                )
                SettingsDivider()
                val androidControlStatus = rememberAndroidControlStatus()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    SettingsRow(
                        icon = Icons.Default.Terminal,
                        title = stringResource(R.string.android_adb_settings_row),
                        trailing = {
                            StatusPill(
                                text =
                                    stringResource(
                                        if (androidControlStatus.adbConnected) {
                                            R.string.android_control_status_connected
                                        } else {
                                            R.string.android_control_status_disconnected
                                        },
                                    ),
                                active = androidControlStatus.adbConnected,
                            )
                        },
                        onClick = onOpenAdb,
                    )
                    SettingsDivider()
                }
                SettingsRow(
                    icon = Icons.Default.OpenInBrowser,
                    title = stringResource(R.string.guest_browser_row),
                    onClick = onOpenGuestBrowser,
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.BugReport,
                    title = stringResource(R.string.guest_browser_agent_control_title),
                    subtitle = stringResource(R.string.guest_browser_agent_control_subtitle),
                    checked = guestBrowserAgentControlEnabled,
                    onCheckedChange = onToggleGuestBrowserAgentControl,
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Terminal,
                    title = stringResource(R.string.android_device_control_title),
                    subtitle = stringResource(R.string.android_device_control_subtitle),
                    checked = androidDeviceControlEnabled,
                    onCheckedChange = onToggleAndroidDeviceControl,
                )
                if (androidDeviceControlEnabled) {
                    if (!com.yugahashimoto.andcode.BuildConfig.IS_PLAY_DISTRIBUTION) {
                        SettingsDivider()
                        SettingsRow(
                            icon = Icons.Default.Build,
                            title = stringResource(R.string.android_accessibility_settings_row),
                            trailing = {
                                StatusPill(
                                    text =
                                        stringResource(
                                            if (androidControlStatus.accessibilityGranted) {
                                                R.string.android_control_status_granted
                                            } else {
                                                R.string.android_control_status_not_granted
                                            },
                                        ),
                                    active = androidControlStatus.accessibilityGranted,
                                )
                            },
                            onClick = onOpenAndroidAccessibilitySettings,
                        )
                        SettingsDivider()
                        SettingsRow(
                            icon = Icons.Default.Notifications,
                            title = stringResource(R.string.android_notification_access_settings_row),
                            trailing = {
                                StatusPill(
                                    text =
                                        stringResource(
                                            if (androidControlStatus.notificationAccessGranted) {
                                                R.string.android_control_status_granted
                                            } else {
                                                R.string.android_control_status_not_granted
                                            },
                                        ),
                                    active = androidControlStatus.notificationAccessGranted,
                                )
                            },
                            onClick = onOpenAndroidNotificationAccessSettings,
                        )
                    }
                    SettingsDivider()
                    SettingsToggleRow(
                        icon = Icons.Default.Build,
                        title = stringResource(R.string.android_apk_install_title),
                        subtitle = stringResource(R.string.android_apk_install_subtitle),
                        checked = androidApkInstallEnabled,
                        onCheckedChange = onToggleAndroidApkInstall,
                    )
                    SettingsDivider()
                    AgentDisplaySettingsRow(
                        androidControlEnabled = androidDeviceControlEnabled,
                        adbConnected = androidControlStatus.adbConnected,
                    )
                    SettingsDivider()
                    SettingsRow(
                        icon = Icons.Default.Security,
                        title = stringResource(R.string.root_exec_mode_title),
                        trailing = {
                            StatusPill(
                                text = privilegedModeLabel(rootExecMode),
                                active = rootExecMode != "disabled",
                            )
                        },
                        onClick = { showRootExecModeDialog = true },
                    )
                    SettingsDivider()
                    SettingsRow(
                        icon = Icons.Default.Terminal,
                        title = stringResource(R.string.termux_exec_mode_title),
                        trailing = {
                            StatusPill(
                                text = privilegedModeLabel(termuxExecMode),
                                active = termuxExecMode != "disabled",
                            )
                        },
                        onClick = { showTermuxExecModeDialog = true },
                    )
                    SettingsDivider()
                    SettingsRow(
                        icon = Icons.Default.DeleteOutline,
                        title = stringResource(R.string.privileged_clear_audit_log_title),
                        onClick = { showClearAuditLogDialog = true },
                    )
                }
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Router,
                    title = stringResource(R.string.remote_connection_row),
                    onClick = onOpenRemoteConnection,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Folder,
                    title = stringResource(R.string.settings_workspace_row),
                    onClick = onOpenWorkspaces,
                )
            }

            SettingsSection(title = stringResource(R.string.section_app_settings)) {
                availableUpdate?.let { update ->
                    SettingsRow(
                        icon = Icons.Default.SystemUpdate,
                        title = stringResource(R.string.app_update_available, update.version),
                        onClick = { onOpenUpdate(update) },
                    )
                    SettingsDivider()
                }
                SettingsToggleRow(
                    icon = Icons.Default.Notifications,
                    title = stringResource(R.string.notifications_row),
                    checked = notificationsEnabled,
                    onCheckedChange = onToggleNotifications,
                )
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Insights,
                    title = stringResource(R.string.analytics_row),
                    checked = analyticsEnabled,
                    onCheckedChange = onToggleAnalytics,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.BugReport,
                    title = stringResource(R.string.diagnostics_row),
                    onClick = onOpenDiagnostics,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Star,
                    title = stringResource(R.string.github_support_button),
                    onClick = onOpenSupport,
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Policy,
                    title = stringResource(R.string.legal_privacy_settings_row),
                    onClick = onOpenLegal,
                )
            }
        }

        if (isTablet) {
            Row(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.width(320.dp).navigationBarsPadding().imePadding(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    item {
                        // One lazy item holds every section, so the list's spacedBy doesn't separate them.
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xl)) { settingsListContent() }
                    }
                }
                Surface(
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                ) {
                    Text(
                        text = stringResource(R.string.nav_settings),
                        modifier = Modifier.padding(24.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                item {
                    // One lazy item holds every section, so the list's spacedBy doesn't separate them.
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xl)) { settingsListContent() }
                }
            }
        }
    }

    if (showThemeDialog) {
        // "dynamic" (Material You) is only offered where the system provides a wallpaper scheme.
        val themes =
            listOf("dark", "light", "zinc", "midnight", "claude", "ghostty", "auto") +
                if (supportsDynamicColor()) listOf(AppTheme.DYNAMIC.key) else emptyList()
        AlertDialog(
            onDismissRequest = { showThemeDialog = false },
            title = { Text(stringResource(R.string.theme_dialog_title)) },
            text = {
                Column {
                    themes.forEach { theme ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onThemeChange(theme)
                                        showThemeDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = currentTheme == theme,
                                onClick = {
                                    onThemeChange(theme)
                                    showThemeDialog = false
                                },
                            )
                            Text(
                                text = theme.replaceFirstChar { it.uppercase() },
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeDialog = false }) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }

    if (showLanguageDialog) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.language_dialog_title)) },
            text = {
                Column {
                    com.yugahashimoto.andcode.core.locale.AppLanguage.supported.forEach { language ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onLanguageChange(language)
                                        showLanguageDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = currentLanguage == language,
                                onClick = {
                                    onLanguageChange(language)
                                    showLanguageDialog = false
                                },
                            )
                            Text(
                                text = languageDisplayName(language),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }

    if (showRootExecModeDialog) {
        AlertDialog(
            onDismissRequest = { showRootExecModeDialog = false },
            title = { Text(stringResource(R.string.root_exec_mode_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.root_exec_mode_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    listOf(
                        "disabled" to R.string.privileged_mode_disabled,
                        "ask" to R.string.privileged_mode_ask,
                    ).forEach { (mode, labelRes) ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onRootExecModeChange(mode)
                                        showRootExecModeDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = rootExecMode == mode,
                                onClick = {
                                    onRootExecModeChange(mode)
                                    showRootExecModeDialog = false
                                },
                            )
                            Text(
                                text = stringResource(labelRes),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRootExecModeDialog = false }) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }

    if (showTermuxExecModeDialog) {
        AlertDialog(
            onDismissRequest = { showTermuxExecModeDialog = false },
            title = { Text(stringResource(R.string.termux_exec_mode_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.termux_exec_mode_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    listOf(
                        "disabled" to R.string.privileged_mode_disabled,
                        "ask" to R.string.privileged_mode_ask,
                    ).forEach { (mode, labelRes) ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onTermuxExecModeChange(mode)
                                        showTermuxExecModeDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = termuxExecMode == mode,
                                onClick = {
                                    onTermuxExecModeChange(mode)
                                    showTermuxExecModeDialog = false
                                },
                            )
                            Text(
                                text = stringResource(labelRes),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTermuxExecModeDialog = false }) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }

    if (showClearAuditLogDialog) {
        AlertDialog(
            onDismissRequest = { showClearAuditLogDialog = false },
            title = { Text(stringResource(R.string.privileged_clear_audit_log_title)) },
            text = { Text(stringResource(R.string.privileged_clear_audit_log_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onClearPrivilegedAuditLog()
                        showClearAuditLogDialog = false
                    },
                ) {
                    Text(stringResource(R.string.privileged_clear_audit_log_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAuditLogDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showUiFontDialog) {
        var sliderValue by remember { mutableFloatStateOf(uiFontSize.toFloat()) }
        AlertDialog(
            onDismissRequest = { showUiFontDialog = false },
            title = { Text(stringResource(R.string.ui_font_size_row)) },
            text = {
                Column {
                    Text("${sliderValue.toInt()}sp")
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange = 12f..22f,
                        steps = 9,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUiFontSizeChange(sliderValue.toInt())
                    showUiFontDialog = false
                }) {
                    Text(stringResource(R.string.close_description))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUiFontDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showCodeFontDialog) {
        var sliderValue by remember { mutableFloatStateOf(codeFontSize.toFloat()) }
        AlertDialog(
            onDismissRequest = { showCodeFontDialog = false },
            title = { Text(stringResource(R.string.code_font_size_row)) },
            text = {
                Column {
                    Text("${sliderValue.toInt()}sp")
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange = 10f..20f,
                        steps = 9,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onCodeFontSizeChange(sliderValue.toInt())
                    showCodeFontDialog = false
                }) {
                    Text(stringResource(R.string.close_description))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCodeFontDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showSyntaxThemeDialog) {
        val syntaxThemes = listOf("one-dark", "monokai", "github-dark", "solarized-dark")
        AlertDialog(
            onDismissRequest = { showSyntaxThemeDialog = false },
            title = { Text(stringResource(R.string.syntax_theme_dialog_title)) },
            text = {
                Column {
                    syntaxThemes.forEach { theme ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSyntaxThemeChange(theme)
                                        showSyntaxThemeDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = syntaxTheme == theme,
                                onClick = {
                                    onSyntaxThemeChange(theme)
                                    showSyntaxThemeDialog = false
                                },
                            )
                            Text(
                                text = theme,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSyntaxThemeDialog = false }) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }

    if (showCompactionThresholdDialog) {
        var sliderValue by remember { mutableFloatStateOf(compactionThresholdPercent.toFloat()) }
        AlertDialog(
            onDismissRequest = { showCompactionThresholdDialog = false },
            title = { Text(stringResource(R.string.compaction_threshold_row)) },
            text = {
                Column {
                    Text(stringResource(R.string.compaction_threshold_value, sliderValue.roundToInt()))
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange =
                            CompactionPolicy.MIN_THRESHOLD_PERCENT.toFloat()..CompactionPolicy.MAX_THRESHOLD_PERCENT.toFloat(),
                        // One stop every 5%.
                        steps = 8,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onCompactionThresholdPercentChange(sliderValue.roundToInt())
                    showCompactionThresholdDialog = false
                }) {
                    Text(stringResource(R.string.close_description))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCompactionThresholdDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showAutoArchiveStaleDaysDialog) {
        var sliderValue by remember { mutableFloatStateOf(autoArchiveStaleDays.toFloat()) }
        AlertDialog(
            onDismissRequest = { showAutoArchiveStaleDaysDialog = false },
            title = { Text(stringResource(R.string.auto_archive_stale_days_dialog_title)) },
            text = {
                Column {
                    Text(pluralStringResource(R.plurals.auto_archive_stale_days_value, sliderValue.toInt(), sliderValue.toInt()))
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange = 1f..180f,
                        steps = 178,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onAutoArchiveStaleDaysChange(sliderValue.toInt())
                    showAutoArchiveStaleDaysDialog = false
                }) {
                    Text(stringResource(R.string.close_description))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAutoArchiveStaleDaysDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showAutoArchiveMaxSessionsDialog) {
        var sliderValue by remember { mutableFloatStateOf(autoArchiveMaxSessions.toFloat()) }
        AlertDialog(
            onDismissRequest = { showAutoArchiveMaxSessionsDialog = false },
            title = { Text(stringResource(R.string.auto_archive_max_sessions_dialog_title)) },
            text = {
                Column {
                    Text(sliderValue.toInt().toString())
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange = 5f..500f,
                        steps = 98,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onAutoArchiveMaxSessionsChange(sliderValue.toInt())
                    showAutoArchiveMaxSessionsDialog = false
                }) {
                    Text(stringResource(R.string.close_description))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAutoArchiveMaxSessionsDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
internal fun languageDisplayName(language: String): String =
    when (language) {
        "en" -> stringResource(R.string.language_english)
        "ja" -> stringResource(R.string.language_japanese)
        "zh-CN" -> stringResource(R.string.language_chinese)
        "ru" -> stringResource(R.string.language_russian)
        "es" -> stringResource(R.string.language_spanish)
        "fr" -> stringResource(R.string.language_french)
        "pt-BR" -> stringResource(R.string.language_portuguese)
        "ar" -> stringResource(R.string.language_arabic)
        "bn" -> stringResource(R.string.language_bengali)
        "fa" -> stringResource(R.string.language_persian)
        "tr" -> stringResource(R.string.language_turkish)
        else -> stringResource(R.string.language_system)
    }

/**
 * A titled group of settings drawn as one rounded card, its rows separated by hairlines. Flat rows
 * straight on the background made the long settings list read as one undifferentiated column.
 */
@Composable
internal fun SettingsSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.xs, bottom = Spacing.sm),
        )
        Surface(
            shape = AppShapes.lg,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = SettingsRowDefaults.OUTLINE_ALPHA)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(vertical = Spacing.xs)) { content() }
        }
    }
}

/** The tinted square every settings row leads with, so each row has a recognisable glyph. */
@Composable
internal fun SettingsIconTile(content: @Composable () -> Unit) {
    Box(
        modifier =
            Modifier
                .size(SettingsRowDefaults.TileSize)
                .background(MaterialTheme.colorScheme.primaryContainer, AppShapes.sm),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) { content() }
    }
}

@Composable
internal fun SettingsRow(
    painter: androidx.compose.ui.graphics.painter.Painter,
    title: String,
    onClick: () -> Unit,
) {
    SettingsRowLayout(
        leading = {
            SettingsIconTile {
                Icon(
                    painter = painter,
                    contentDescription = stringResource(R.string.cd_setting),
                    modifier = Modifier.size(SettingsRowDefaults.GlyphSize),
                )
            }
        },
        title = title,
        onClick = onClick,
    )
}

@Composable
private fun SettingsRowLayout(
    leading: @Composable () -> Unit,
    title: String,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        leading()
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = stringResource(R.string.cd_navigate),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
internal fun SettingsRow(
    icon: ImageVector,
    title: String,
    value: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    // A long value, such as a provider and model name, is shortened instead of squeezing the title
    // into a column one letter wide (#1033). On a narrow row it goes under the title instead.
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stacked = value != null && maxWidth < SettingsRowDefaults.StackValueBelowWidth
        val valueMaxWidth = maxWidth * SettingsRowDefaults.VALUE_WIDTH_FRACTION
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onClick)
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            SettingsIconTile {
                Icon(
                    icon,
                    contentDescription = stringResource(R.string.cd_setting),
                    modifier = Modifier.size(SettingsRowDefaults.GlyphSize),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (stacked) value?.let { SettingsRowValue(it) }
            }
            if (!stacked) value?.let { SettingsRowValue(it, Modifier.widthIn(max = valueMaxWidth)) }
            trailing?.invoke()
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.cd_navigate),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SettingsRowValue(
    value: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = value,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun SettingsToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        SettingsIconTile {
            Icon(
                icon,
                contentDescription = stringResource(R.string.cd_setting),
                modifier = Modifier.size(SettingsRowDefaults.GlyphSize),
            )
        }
        Column(modifier = Modifier.weight(1f).alpha(if (enabled) 1f else SettingsRowDefaults.DISABLED_ALPHA)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            // Material's unchecked track nearly disappears on a dark card; an outlined thumb and
            // border keep an "off" switch recognisable as a switch.
            colors =
                SwitchDefaults.colors(
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SettingsRowDefaults.OUTLINE_ALPHA),
                ),
        )
    }
}

@Composable
internal fun SettingsDivider() {
    // Starts after the icon tile, so the hairline separates the text, not the glyphs.
    HorizontalDivider(
        modifier = Modifier.padding(start = Spacing.md + SettingsRowDefaults.TileSize + Spacing.md),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = SettingsRowDefaults.OUTLINE_ALPHA),
    )
}

/** Sizes shared by the grouped settings rows. */
internal object SettingsRowDefaults {
    /** With the row's vertical padding, a 32 dp tile keeps each row at the 48 dp touch target. */
    val TileSize = 32.dp
    val GlyphSize = 18.dp

    /** Below this row width a value goes under its title, so the title keeps room on a narrow phone (#1033). */
    val StackValueBelowWidth = 360.dp

    /** The share of a wider row's width that its value may take beside the title. */
    const val VALUE_WIDTH_FRACTION = 0.35f
    const val OUTLINE_ALPHA = 0.6f
    const val DISABLED_ALPHA = 0.5f
}

@Composable
private fun privilegedModeLabel(mode: String): String =
    stringResource(
        when (mode) {
            "ask" -> R.string.privileged_mode_ask
            else -> R.string.privileged_mode_disabled
        },
    )

@Composable
internal fun StatusPill(
    text: String,
    active: Boolean,
) {
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        color = color.copy(alpha = 0.14f),
        contentColor = color,
        shape = AppShapes.pill,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenV2Preview() {
    AndCodeTheme {
        SettingsScreenV2(
            assistantConfigured = true,
            notificationsEnabled = true,
            onToggleNotifications = {},
            onOpenDrawer = {},
            onOpenAssistantSettings = {},
            onOpenVoiceSettings = {},
            onOpenProviderSettings = {},
            onOpenAgentSettings = {},
            onOpenAdb = {},
            onOpenLocalRuntime = {},
            onOpenRemoteConnection = {},
            onOpenWorkspaces = {},
            onOpenDiagnostics = {},
        )
    }
}
