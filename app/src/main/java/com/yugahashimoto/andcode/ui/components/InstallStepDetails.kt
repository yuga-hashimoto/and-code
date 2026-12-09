package com.yugahashimoto.andcode.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.InstallDetailsTracker
import com.yugahashimoto.andcode.runtime.local.InstallLogTail
import com.yugahashimoto.andcode.runtime.local.PackageProgress
import com.yugahashimoto.andcode.runtime.local.PackageProgressParser
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val LOG_POLL_MILLIS = 1_000L

/** What one poll of the step's log produced. */
private data class LogSnapshot(val text: String, val packages: PackageProgress?)

/**
 * The shared install heading: step label, overall bar, the step's own progress and an expandable
 * live log.
 *
 * The overall bar comes from fixed per-phase weights in the installer (the Debian step is simply
 * "90% to 93%"), not from measurement, so it can sit still for ten minutes on a slow phone. It stays
 * as a coarse "which phase" hint, and the thinner bar under it is the honest one: determinate only
 * when bytes or package counts are really known, indeterminate otherwise. No percentage is printed
 * for the same reason.
 */
@Composable
fun InstallStepDetails(
    step: String,
    overallProgress: Float?,
    modifier: Modifier = Modifier,
    headingStyle: TextStyle = MaterialTheme.typography.bodySmall,
    headingWeight: FontWeight? = null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val details by InstallDetailsTracker.state.collectAsState()
    val logFile = details.logFile
    // Polled while composed, so it stops by itself when the install finishes and this leaves the
    // screen. Package counts are read even while collapsed: they are progress, not just log.
    val snapshot by produceState(LogSnapshot("", null), logFile) {
        value = LogSnapshot("", null)
        while (isActive) {
            value =
                withContext(Dispatchers.IO) {
                    LogSnapshot(InstallLogTail.read(logFile), PackageProgressParser.parse(InstallLogTail.readRaw(logFile)))
                }
            delay(LOG_POLL_MILLIS)
        }
    }

    val packages = snapshot.packages.takeIf { logFile != null }
    val download = details.download
    val stepFraction = packages?.fraction ?: download?.fraction
    val caption =
        packages?.let { packageCaption(it) } ?: download?.format(
            stringResource(R.string.install_details_download),
            stringResource(R.string.install_details_download_unknown_total),
        )

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (step.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(step, style = headingStyle, fontWeight = headingWeight, modifier = Modifier.weight(1f, fill = false))
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.install_details_hide else R.string.install_details_show),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (overallProgress != null) {
            LinearProgressIndicator(progress = { overallProgress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
        if (stepFraction != null) {
            LinearProgressIndicator(progress = { stepFraction }, modifier = Modifier.fillMaxWidth().padding(top = 2.dp))
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 2.dp))
        }
        if (caption != null) {
            Text(caption, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (expanded) LogBox(snapshot.text.takeIf { logFile != null }.orEmpty())
    }
}

@Composable
private fun packageCaption(progress: PackageProgress): String {
    val count =
        progress.total?.let { stringResource(R.string.install_details_package, progress.index, it) }
    return listOfNotNull(count, progress.name).joinToString(" · ")
}

@Composable
private fun LogBox(text: String) {
    val scroll = rememberScrollState()
    // Follow the newest line until the user scrolls away, and resume when they scroll back to the
    // bottom. Judged when a gesture or animation ends: while text is growing, value < maxValue is
    // normal and says nothing about intent.
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress }.filter { !it }.collect {
            following = scroll.value >= scroll.maxValue - 8
        }
    }
    LaunchedEffect(text) {
        if (following) scroll.scrollTo(scroll.maxValue)
    }
    SelectionContainer {
        Text(
            text = text.ifEmpty { stringResource(R.string.install_details_no_log) },
            style =
                MaterialTheme.typography.labelSmall.copy(
                    fontFamily = CodeFontFamily,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    // About twelve lines at 14sp.
                    .heightIn(max = 176.dp)
                    .verticalScroll(scroll)
                    .padding(8.dp),
        )
    }
}
