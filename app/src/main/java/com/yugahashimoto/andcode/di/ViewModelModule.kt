package com.yugahashimoto.andcode.di

import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.util.isActiveNetworkMetered
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.data.settings.SessionContinuityRepository
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.feature.activity.ActivityViewModel
import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import com.yugahashimoto.andcode.feature.chat.runtimeModelCatalogue
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.runtime.local.CustomProviderModelFetcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import java.io.File

val viewModelModule =
    module {

        viewModel {
            val app = androidContext().applicationContext as AndCodeApplication
            val preferences: AppPreferencesRepository = get()
            val settings: SecureSettingsRepository = get()
            ChatViewModel(
                draftRepo = get(),
                continuityStore = SessionContinuityRepository(androidContext()),
                effortStore = SessionEffortRepository(androidContext()),
                pullRequestStatuses = get(),
                // Same Codex fast-mode wiring as the factory in ui/AndCodeApp.kt; keep the two in step.
                onCodexFastModeChanged = preferences::setCodexFastMode,
                initialCodexFastMode = settings.codexFastMode,
                initialSendBehavior = preferences.state.value.sendBehavior,
                compactionPolicy = preferences::compactionPolicy,
                isSessionRunning = { id -> id in app.activityRepository.state.value.activeSessionIds },
                sessionRetry = app.activityRepository::retryOf,
                // Kept in step with ui/AndCodeApp.kt: finished answers go to the reader (#873).
                onTurnAnswered = { _, answer -> app.answerReader.read(answer) },
                onTurnProgress = { _, text -> app.answerReader.readProgress(text) },
                wantsTurnProgress = app.answerReader::wantsProgress,
                onTurnFailed = { _, error -> app.answerReader.read(androidContext().getString(R.string.voice_turn_failed, error)) },
                // Kept in step with ui/AndCodeApp.kt: a chat restored from history validates its model
                // against the selected runtime's catalogue.
                runtimeCatalogue = {
                    runtimeModelCatalogue(
                        catalog = app.catalogRepository.state.value,
                        selectedRuntimeId = app.runtimeRegistry.selected.value?.id,
                        preferences = preferences.state.value,
                    )
                },
                // Kept in step with the hand-rolled factory in ui/AndCodeApp.kt: both construction
                // paths have to park the connection probe and stall watchdog while the app is
                // backgrounded, or whichever one the screen happens to use decides whether those
                // 30-second loops keep polling out of sight.
                awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
                // Kept in step with ui/AndCodeApp.kt's factory.
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = app.floatingTodoOverlay::publish,
                onFloatingTodoClear = app.floatingTodoOverlay::clear,
                floatingTodoOverlayEnabledFlow =
                    preferences.state.map { it.floatingTodoOverlayEnabled }.distinctUntilChanged(),
                floatingTodoDismissals = app.floatingTodoOverlay.dismissals,
                isMeteredNetwork = { isActiveNetworkMetered(app) },
                videoNotSupportedMessage = androidContext().getString(com.yugahashimoto.andcode.R.string.error_video_not_supported),
                historyLoadTimeoutMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.chat_history_load_timeout),
                subagentDefaultTitle = androidContext().getString(com.yugahashimoto.andcode.R.string.subagent_default_type),
                workspaceAttachmentNoteTemplate =
                    androidContext().getString(
                        com.yugahashimoto.andcode.R.string.chat_workspace_attachment_note,
                    ),
            )
        }

        viewModel {
            WorkspaceViewModel(
                registry = get(),
                catalog = get(),
                localRuntimeManager = get(),
                localRuntimeController = get(),
                settings = get(),
                workspaceHostDir = File(androidContext().filesDir, "runtime/workspace"),
                incompleteConnectionMessage = androidContext().getString(com.yugahashimoto.andcode.R.string.connection_info_incomplete),
            )
        }

        viewModel {
            SettingsViewModel(
                catalog = get(),
                preferences = get(),
                credentials = get(),
                customProviders = get(),
                settings = get(),
                registry = get(),
                voskModels = get(),
                providerDisconnectRejectedMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_disconnect_rejected),
                customProviderInvalidMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_invalid),
                modelFetcher = CustomProviderModelFetcher(get()),
                customProviderFetchNeedsBaseUrlMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_needs_base_url),
                customProviderFetchEmptyMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_empty),
                customProviderFetchFailedMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_failed),
                providerApiKeyTimeoutMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_api_key_save_timeout),
                providerApiKeyRuntimeUnavailableMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_api_key_runtime_unavailable),
            )
        }

        viewModel {
            ActivityViewModel(
                catalog = get(),
                activity = get(),
            )
        }
    }
