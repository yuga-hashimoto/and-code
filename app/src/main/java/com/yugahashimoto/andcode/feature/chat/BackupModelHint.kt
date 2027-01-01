package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/** Says how a backup model is added (#1081), under a rate-limit error when the runtime has none. */
@Composable
internal fun BackupModelHint(show: Boolean) {
    if (!show) return
    Spacer(Modifier.height(8.dp))
    Text(
        stringResource(R.string.chat_backup_model_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
