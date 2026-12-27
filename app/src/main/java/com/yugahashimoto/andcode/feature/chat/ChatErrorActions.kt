package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeProvider

/** What a failed turn's card can offer; each is left out where it is null. */
@Immutable
data class ErrorCardActions(
    val onOpenProviderSettings: (() -> Unit)? = null,
    /** Opens the model picker, for a failed turn whose way out is another model (#989). */
    val onPickModel: (() -> Unit)? = null,
    /** Sends a prompt, for an interrupted turn the user goes on with (#992). */
    val onSendMessage: ((String) -> Unit)? = null,
)

/** Goes on with a turn the app was closed in: one new prompt in the same chat, never a tool re-run by itself. */
@Composable
internal fun InterruptedTurnActions(onSendMessage: (String) -> Unit) {
    val prompt = stringResource(R.string.chat_interrupted_continue_prompt)
    Spacer(Modifier.height(12.dp))
    Button(onClick = { onSendMessage(prompt) }) {
        Text(stringResource(R.string.chat_error_interrupted_continue))
    }
}

/** The ways out of an error that another model fixes (#989): the model picker first, then the providers. */
@Composable
internal fun GuidedErrorActions(
    onPickModel: () -> Unit,
    onOpenProviderSettings: (() -> Unit)?,
) {
    Spacer(Modifier.height(12.dp))
    Button(onClick = onPickModel) {
        Text(stringResource(R.string.chat_error_pick_model))
    }
    if (onOpenProviderSettings != null) {
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onOpenProviderSettings) {
            Text(stringResource(R.string.chat_error_zen_free_tier_action))
        }
    }
}

/** "Provider · Model" for the chat's model, as the picker names them, or null when none is picked. */
internal fun modelInUse(
    providers: List<OpenCodeProvider>,
    providerId: String?,
    modelId: String?,
): String? {
    if (providerId == null || modelId == null) return null
    val provider = providers.firstOrNull { it.id == providerId }
    val providerName = provider?.name?.takeIf(String::isNotBlank) ?: providerId
    val modelName = provider?.models?.get(modelId)?.name?.takeIf(String::isNotBlank) ?: modelId
    return "$providerName · $modelName"
}
