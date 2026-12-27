package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import androidx.annotation.StringRes
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/**
 * Per-call confirmation dialog for privileged commands (`android_su_exec` and `android_termux_exec`).
 *
 * Always shows the complete command verbatim in a scrollable monospace block, never honors
 * `autoAcceptPermissions`, and gates "Allow" behind the system [BiometricPrompt] (strong biometric
 * or device lock-screen credential) so injected Accessibility or `adb input` taps cannot self-approve
 * the prompt. Dismissing the dialog denies execution.
 */
@Composable
fun PrivilegedExecConfirmDialog(
    prompt: PrivilegedExecPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    val context = LocalContext.current
    val (titleRes, warningRes) = prompt.dialogCopyRes()
    val biometricTitle = stringResource(titleRes)
    val biometricSubtitle = stringResource(R.string.privileged_biometric_subtitle)
    val notSecureMessage = stringResource(R.string.privileged_biometric_not_secure)

    var isAuthenticating by remember(prompt.id) { mutableStateOf(false) }
    var authError by remember(prompt.id) { mutableStateOf<String?>(null) }
    var activeBiometricPrompt by remember(prompt.id) { mutableStateOf<BiometricPrompt?>(null) }

    DisposableEffect(prompt.id) {
        onDispose {
            activeBiometricPrompt?.cancelAuthentication()
            activeBiometricPrompt = null
        }
    }

    val startBiometricCheck = {
        val activity = context.findFragmentActivity()
        if (activity == null) {
            authError = notSecureMessage
        } else {
            authError = null
            isAuthenticating = true
            activeBiometricPrompt =
                PrivilegedBiometricAuth.authenticate(
                    activity = activity,
                    title = biometricTitle,
                    subtitle = biometricSubtitle,
                    onAuthenticated = {
                        isAuthenticating = false
                        activeBiometricPrompt = null
                        onAllow()
                    },
                    onNotSecure = {
                        isAuthenticating = false
                        activeBiometricPrompt = null
                        authError = notSecureMessage
                    },
                    onCanceledOrFailed = { message ->
                        isAuthenticating = false
                        activeBiometricPrompt = null
                        authError = message
                    },
                )
        }
    }

    AlertDialog(
        onDismissRequest = {
            activeBiometricPrompt?.cancelAuthentication()
            onDeny()
        },
        title = { Text(biometricTitle) },
        text = { PrivilegedExecDialogBody(prompt = prompt, warningRes = warningRes, authError = authError) },
        confirmButton = {
            Button(enabled = !isAuthenticating, onClick = startBiometricCheck) {
                Text(stringResource(R.string.privileged_confirm_allow_once))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    activeBiometricPrompt?.cancelAuthentication()
                    onDeny()
                },
            ) {
                Text(stringResource(R.string.privileged_confirm_deny))
            }
        },
    )
}

private fun PrivilegedExecPrompt.dialogCopyRes(): Pair<Int, Int> =
    when {
        source == PrivilegedExecSource.SU ->
            R.string.privileged_confirm_root_title to R.string.privileged_confirm_root_warning
        invokesRootInTermux ->
            R.string.privileged_confirm_termux_root_title to R.string.privileged_confirm_termux_root_warning
        else ->
            R.string.privileged_confirm_termux_title to R.string.privileged_confirm_termux_warning
    }

@Composable
private fun PrivilegedExecDialogBody(
    prompt: PrivilegedExecPrompt,
    @StringRes warningRes: Int,
    authError: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(warningRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = prompt.command,
                fontFamily = CodeFontFamily,
                style = MaterialTheme.typography.bodySmall,
                modifier =
                    Modifier
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
            )
        }
        prompt.workingDirectory?.let { cwd ->
            Text(
                text = stringResource(R.string.privileged_confirm_cwd, cwd),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.privileged_confirm_timeout, prompt.timeoutSeconds),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!authError.isNullOrBlank()) {
            Text(
                text = authError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
