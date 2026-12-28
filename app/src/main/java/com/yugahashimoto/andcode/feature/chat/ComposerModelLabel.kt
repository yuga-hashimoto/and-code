package com.yugahashimoto.andcode.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeProvider

/**
 * The model chip's label. A sub-agent chat names the model its own replies ran on, and says the model
 * isn't known yet until one has, rather than the model it inherited from the chat that started it (#1038).
 */
@Composable
internal fun composerModelLabel(
    state: ChatUiState,
    providers: List<OpenCodeProvider>,
    selected: String?,
): String {
    if (state.parentSession == null) return selected ?: stringResource(R.string.chat_model_short_default)
    val ran = state.ranModel ?: return stringResource(R.string.chat_subagent_model_unknown)
    return providers.firstOrNull { it.id == ran.providerId }?.models?.get(ran.modelId)?.name ?: ran.modelId
}
