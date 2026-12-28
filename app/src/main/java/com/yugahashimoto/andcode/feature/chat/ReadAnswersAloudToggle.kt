package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/**
 * The speaker switch by the message box. While it is on, each finished answer is read aloud, also
 * when the user has moved to another app (#873). It is a toggle so TalkBack announces on or off.
 */
@Composable
internal fun ReadAnswersAloudToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier =
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(19.dp))
                .testTag("chat-read-aloud-toggle"),
        shape = RoundedCornerShape(19.dp),
        color = if (checked) colors.primaryContainer else colors.surfaceVariant,
    ) {
        IconToggleButton(checked = checked, onCheckedChange = onCheckedChange, modifier = Modifier.fillMaxSize()) {
            Icon(
                if (checked) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                contentDescription = stringResource(R.string.chat_read_answers_aloud),
                modifier = Modifier.size(20.dp),
                tint = if (checked) colors.primary else colors.onSurfaceVariant,
            )
        }
    }
}

/**
 * Stands in for [ReadAnswersAloudToggle] while an answer is being read: stops that reading and leaves
 * the setting on, so the next answer is still read (#873).
 */
@Composable
internal fun StopReadingAloudButton(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier =
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(19.dp))
                .testTag("chat-stop-reading-aloud"),
        shape = RoundedCornerShape(19.dp),
        color = colors.primaryContainer,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.fillMaxSize()) {
            Icon(
                Icons.Default.Stop,
                contentDescription = stringResource(R.string.action_stop_reading_aloud),
                modifier = Modifier.size(20.dp),
                tint = colors.primary,
            )
        }
    }
}
