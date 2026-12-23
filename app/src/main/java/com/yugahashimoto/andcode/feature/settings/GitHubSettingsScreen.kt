package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

@Composable
fun GitHubSettingsScreen(
    state: SettingsUiState,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenVerification: (String) -> Unit,
    onBack: () -> Unit,
    onConnectWithToken: (String) -> Unit = {},
) {
    LaunchedEffect(state.githubVerificationUrl) {
        state.githubVerificationUrl?.let(onOpenVerification)
    }
    SettingsScaffold(
        title = stringResource(R.string.github_screen_title),
        onBack = onBack,
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Default.Code, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.github_intro))
            Text(state.githubLogin ?: stringResource(R.string.github_not_connected))
            state.githubMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            // Without a client ID the connect button below is disabled forever, and a dead button
            // with no explanation is indistinguishable from a broken screen. The ID is not baked
            // into the repo any more, so a build that was not given one cannot do device flow.
            if (!state.githubConfigured) {
                Text(stringResource(R.string.github_client_id_missing), color = MaterialTheme.colorScheme.error)
            }
            state.githubUserCode?.let { code ->
                GithubDeviceCodeCard(code, state.githubVerificationUrl, onOpenVerification)
            } ?: if (state.githubLogin == null) {
                Button(onClick = onConnect, enabled = state.githubConfigured && !state.githubPolling, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (state.githubPolling) {
                            stringResource(
                                R.string.github_waiting_for_authorization,
                            )
                        } else {
                            stringResource(R.string.github_connect)
                        },
                    )
                }
                HorizontalDivider()
                GitHubTokenField(enabled = !state.githubPolling, onConnect = onConnectWithToken)
            } else {
                OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.github_disconnect))
                }
            }
        }
    }
}

/** The other way in: a personal access token, which also works in a build without a client ID (#859). */
@Composable
private fun GitHubTokenField(
    enabled: Boolean,
    onConnect: (String) -> Unit,
) {
    // Not rememberSaveable: saved screen state would keep a copy of the token outside the encrypted settings.
    var token by remember { mutableStateOf("") }
    Text(stringResource(R.string.github_token_intro))
    OutlinedTextField(
        value = token,
        onValueChange = { token = it },
        label = { Text(stringResource(R.string.github_token_label)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(
        onClick = { onConnect(token) },
        enabled = enabled && token.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.github_token_connect))
    }
}
