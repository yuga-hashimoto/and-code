package com.yugahashimoto.andcode.feature.settings

import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.diagnostics.CrashLog
import com.yugahashimoto.andcode.runtime.local.AdbConnectionManager
import com.yugahashimoto.andcode.runtime.local.GuestBuildCaches
import com.yugahashimoto.andcode.runtime.local.RuntimeCacheGuard
import com.yugahashimoto.andcode.runtime.local.RuntimeStorageUsage
import com.yugahashimoto.andcode.ui.components.LabelValueRow
import com.yugahashimoto.andcode.ui.components.SectionCard
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsSheet(
    onDismiss: () -> Unit,
    appVersion: String,
    connectionStatus: String,
    runtimeStatus: String,
) {
    val clipboard = LocalClipboardManager.current
    val buildType = BuildConfig.BUILD_TYPE

    val runtime = Runtime.getRuntime()
    val totalMemoryMb = runtime.totalMemory() / (1024L * 1024L)
    val freeMemoryMb = runtime.freeMemory() / (1024L * 1024L)
    val maxMemoryMb = runtime.maxMemory() / (1024L * 1024L)

    // Bumped after a cache is cleared, so the storage numbers are read again.
    var usageGeneration by remember { mutableIntStateOf(0) }
    val statFs = remember(usageGeneration) { StatFs(Environment.getDataDirectory().path) }
    val availableBytes = statFs.availableBytes
    val totalBytes = statFs.totalBytes

    val context = LocalContext.current
    // The dialog shown at launch is easy to close by accident, so the record stays reachable here
    // until it has been copied.
    val lastCrash = remember { CrashLog.read(context) }
    // What a bug report otherwise asks the reporter to type in by hand (#615).
    val deviceModel = remember { deviceModelName() }
    val androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    val shareSubject = stringResource(R.string.diagnostics_share_subject)
    // Where the runtime's space goes (#800). Walking a large install takes a moment, so the rows
    // fill in once it is done; a failed walk shows a dash rather than staying on "Calculating".
    val runtimeDirectory = remember { File(context.filesDir, "runtime") }
    val runtimeUsage by produceState<Result<RuntimeStorageUsage>?>(initialValue = null, usageGeneration) {
        value = null
        value =
            withContext(Dispatchers.IO) {
                // Closing the sheet cancels this; the check stops the walk instead of letting it finish.
                runCatching { RuntimeStorageUsage.measure(runtimeDirectory) { ensureActive() } }
            }
    }
    val usage = runtimeUsage?.getOrNull()

    val markdown =
        buildString {
            appendLine("# AndCode Diagnostics")
            appendLine()
            appendLine("## App")
            appendLine("- Version: $appVersion")
            appendLine("- Build type: $buildType")
            appendLine()
            appendLine("## Device")
            appendLine("- Model: $deviceModel")
            appendLine("- Android: $androidVersion")
            appendLine()
            appendLine("## Connection")
            appendLine("- Status: $connectionStatus")
            appendLine("- Runtime: $runtimeStatus")
            appendLine()
            appendLine("## Memory")
            appendLine("- Total: ${totalMemoryMb}MB")
            appendLine("- Free: ${freeMemoryMb}MB")
            appendLine("- Max: ${maxMemoryMb}MB")
            appendLine()
            appendLine("## Storage")
            appendLine("- Available: ${formatBytes(availableBytes)}")
            appendLine("- Total: ${formatBytes(totalBytes)}")
            if (usage != null) {
                appendLine("- Linux environments: ${formatBytes(usage.environment)}")
                appendLine("  - Alpine: ${formatBytes(usage.alpine)}")
                appendLine("  - Debian: ${formatBytes(usage.debian)}")
                appendLine("  - Build caches: ${formatBytes(usage.buildCaches)}")
                appendLine("  - Leftover setup files: ${formatBytes(usage.leftover)}")
                appendLine("- Workspace: ${formatBytes(usage.workspace)}")
                appendLine("- Download cache: ${formatBytes(usage.cache)}")
                appendLine("- Logs: ${formatBytes(usage.logs)}")
                appendLine("- Temporary files: ${formatBytes(usage.temp)}")
            }
            if (lastCrash != null) {
                appendLine()
                appendLine("## Last crash")
                appendLine("```")
                appendLine(lastCrash)
                appendLine("```")
            }
        }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            // The storage rows made the sheet taller than a short screen, or one with large text;
            // scrolling keeps every row and the copy and share buttons reachable.
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.diagnostics_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_app))
                    LabelValueRow(label = stringResource(R.string.diagnostics_version), value = appVersion)
                    LabelValueRow(label = stringResource(R.string.diagnostics_build_type), value = buildType)
                }
            }

            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_device))
                    LabelValueRow(label = stringResource(R.string.diagnostics_model), value = deviceModel)
                    LabelValueRow(label = stringResource(R.string.diagnostics_android), value = androidVersion)
                }
            }

            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_connection))
                    LabelValueRow(label = stringResource(R.string.diagnostics_status), value = connectionStatus)
                    LabelValueRow(label = stringResource(R.string.diagnostics_runtime), value = runtimeStatus)
                }
            }

            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_memory))
                    LabelValueRow(label = stringResource(R.string.diagnostics_total), value = "${totalMemoryMb}MB")
                    LabelValueRow(label = stringResource(R.string.diagnostics_free), value = "${freeMemoryMb}MB")
                    LabelValueRow(label = stringResource(R.string.diagnostics_max), value = "${maxMemoryMb}MB")
                }
            }

            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_storage))
                    LabelValueRow(label = stringResource(R.string.diagnostics_available), value = formatBytes(availableBytes))
                    LabelValueRow(label = stringResource(R.string.diagnostics_total), value = formatBytes(totalBytes))
                    RuntimeUsageRows(runtimeUsage)
                    if (usage != null) ClearCacheButtons(usage, runtimeDirectory, onCleared = { usageGeneration++ })
                }
            }

            if (lastCrash != null) {
                SectionCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        DiagnosticsSectionHeader(stringResource(R.string.diagnostics_section_last_crash))
                        Text(
                            text = lastCrash.lineSequence().take(CRASH_PREVIEW_LINES).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = CodeFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Button(
                onClick = {
                    clipboard.setText(AnnotatedString(markdown))
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.diagnostics_copy_button))
            }

            // The share sheet lets the user pick where the report goes (mail, a chat, a file), so
            // nothing is sent anywhere without them choosing it.
            OutlinedButton(
                onClick = {
                    val send =
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, shareSubject)
                            putExtra(Intent.EXTRA_TEXT, markdown)
                        }
                    runCatching { context.startActivity(Intent.createChooser(send, null)) }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.diagnostics_share_button))
            }

            ShareRuntimeLogButton()

            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * Shares the local runtime's run log (#1051), shown once there is one. Like the report, it goes
 * only where the user picks in the share sheet.
 */
@Composable
private fun ShareRuntimeLogButton() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subject = stringResource(R.string.diagnostics_runtime_log_subject)

    suspend fun readLog(): String? =
        withContext(Dispatchers.IO) {
            runCatching { (context.applicationContext as? AndCodeApplication)?.runtimeSessionLog?.read() }.getOrNull()
        }?.takeIf(String::isNotBlank)
    val hasLog by produceState(initialValue = false) { value = readLog() != null }
    if (!hasLog) return
    OutlinedButton(
        onClick = {
            // Read again on the tap, so entries written while the sheet was open are included.
            scope.launch {
                val text = readLog() ?: return@launch
                val send =
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                runCatching { context.startActivity(Intent.createChooser(send, null)) }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.diagnostics_share_runtime_log_button))
    }
}

@Composable
private fun RuntimeUsageRows(result: Result<RuntimeStorageUsage>?) {
    val calculating = stringResource(R.string.diagnostics_storage_calculating)
    val usage = result?.getOrNull()

    fun size(part: (RuntimeStorageUsage) -> Long): String =
        when {
            usage != null -> formatBytes(part(usage))
            result == null -> calculating
            else -> "-"
        }
    LabelValueRow(label = stringResource(R.string.diagnostics_storage_environment), value = size { it.environment })
    // What makes up that total (#845); a part that isn't there is not listed.
    if (usage != null) {
        if (usage.alpine > 0L) {
            LabelValueRow(label = stringResource(R.string.diagnostics_storage_alpine), value = formatBytes(usage.alpine))
        }
        if (usage.debian > 0L) {
            LabelValueRow(label = stringResource(R.string.diagnostics_storage_debian), value = formatBytes(usage.debian))
        }
        if (usage.buildCaches > 0L) {
            LabelValueRow(label = stringResource(R.string.diagnostics_storage_build_caches), value = formatBytes(usage.buildCaches))
        }
        if (usage.leftover > 0L) {
            LabelValueRow(label = stringResource(R.string.diagnostics_storage_leftover), value = formatBytes(usage.leftover))
        }
    }
    LabelValueRow(label = stringResource(R.string.diagnostics_storage_workspace), value = size { it.workspace })
    LabelValueRow(label = stringResource(R.string.diagnostics_storage_cache), value = size { it.cache })
    LabelValueRow(label = stringResource(R.string.diagnostics_storage_logs), value = size { it.logs })
    LabelValueRow(label = stringResource(R.string.diagnostics_storage_temp), value = size { it.temp })
}

private class ClearCacheTexts(
    val button: Int,
    val title: Int,
    val body: Int,
    val cleared: Int,
    val busy: Int,
    val failed: Int,
    val inUse: Int = busy,
)

private val DOWNLOAD_CACHE_TEXTS =
    ClearCacheTexts(
        button = R.string.diagnostics_storage_clear_cache,
        title = R.string.diagnostics_storage_clear_cache_title,
        body = R.string.diagnostics_storage_clear_cache_body,
        cleared = R.string.diagnostics_storage_cache_cleared,
        busy = R.string.diagnostics_storage_cache_busy,
        failed = R.string.diagnostics_storage_cache_failed,
    )

private val BUILD_CACHES_TEXTS =
    ClearCacheTexts(
        button = R.string.diagnostics_storage_clear_builds,
        title = R.string.diagnostics_storage_clear_builds_title,
        body = R.string.diagnostics_storage_clear_builds_body,
        cleared = R.string.diagnostics_storage_builds_cleared,
        busy = R.string.diagnostics_storage_builds_busy,
        failed = R.string.diagnostics_storage_builds_failed,
        inUse = R.string.diagnostics_storage_builds_in_use,
    )

/** One button for each cache that is not empty. Only one is cleared at a time, as all sizes are read again after it. */
@Composable
private fun ClearCacheButtons(
    usage: RuntimeStorageUsage,
    runtimeDirectory: File,
    onCleared: () -> Unit,
) {
    val context = LocalContext.current
    val runtimeWork = remember { (context.applicationContext as AndCodeApplication).runtimeWork }
    val clearing = remember { mutableStateOf(false) }
    if (usage.cache > 0L) {
        ClearCacheButton(
            texts = DOWNLOAD_CACHE_TEXTS,
            cacheBytes = usage.cache,
            clearing = clearing,
            clear = { RuntimeCacheGuard.clear(runtimeDirectory) },
            onCleared = onCleared,
        )
    }
    if (usage.buildCaches > 0L) {
        ClearCacheButton(
            texts = BUILD_CACHES_TEXTS,
            cacheBytes = usage.buildCaches,
            clearing = clearing,
            clear = {
                GuestBuildCaches.clear(runtimeDirectory) {
                    // Reconnecting adb counts as work every so often, but builds nothing.
                    (runtimeWork.activeTags.value - AdbConnectionManager.ADB_LEASE_TAG).isNotEmpty()
                }
            },
            onCleared = onCleared,
        )
    }
}

/**
 * Empties a cache of [cacheBytes] after asking (#800). The download cache only holds install archives
 * and package downloads, which the next install or rebuild fetches again, and the build caches only
 * what the next build does, so nothing the user made is lost. [clear] refuses while the cache is in
 * use rather than pull a file out from under an install or a build.
 */
@Composable
private fun ClearCacheButton(
    texts: ClearCacheTexts,
    cacheBytes: Long,
    clearing: MutableState<Boolean>,
    clear: () -> RuntimeCacheGuard.ClearResult,
    onCleared: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirming by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<Int?>(null) }
    val cleared = stringResource(texts.cleared)
    val failed = stringResource(texts.failed)

    TextButton(onClick = { confirming = true }, enabled = !clearing.value) {
        Text(stringResource(texts.button))
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(texts.title)) },
            text = { Text(stringResource(texts.body, formatBytes(cacheBytes))) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        clearing.value = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { runCatching(clear).getOrNull() }
                            clearing.value = false
                            when (result) {
                                RuntimeCacheGuard.ClearResult.BUSY -> refusal = texts.busy
                                RuntimeCacheGuard.ClearResult.IN_USE -> refusal = texts.inUse
                                RuntimeCacheGuard.ClearResult.CLEARED, RuntimeCacheGuard.ClearResult.INCOMPLETE, null -> {
                                    val message = if (result == RuntimeCacheGuard.ClearResult.CLEARED) cleared else failed
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                    onCleared()
                                }
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.diagnostics_storage_clear_cache_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    refusal?.let { reason ->
        // Not a toast: Android cuts those off after two lines, before the part that says what to do.
        AlertDialog(
            onDismissRequest = { refusal = null },
            text = { Text(stringResource(reason)) },
            confirmButton = {
                TextButton(onClick = { refusal = null }) { Text(stringResource(R.string.close_description)) }
            },
        )
    }
}

@Composable
private fun DiagnosticsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// The report's header is eight lines (including the blank one before the stack), so this leaves
// roughly the same amount of the stack visible as before the version and heap rows were added.
private const val CRASH_PREVIEW_LINES = 14

/** "Google Pixel 8" rather than "Google Google Pixel 8" when the model already names the maker. */
internal fun deviceModelName(
    manufacturer: String = Build.MANUFACTURER.orEmpty(),
    model: String = Build.MODEL.orEmpty(),
): String =
    when {
        model.isBlank() -> manufacturer.ifBlank { "Unknown" }
        manufacturer.isBlank() || model.startsWith(manufacturer, ignoreCase = true) -> model
        else -> "${manufacturer.replaceFirstChar(Char::uppercaseChar)} $model"
    }

private fun formatBytes(bytes: Long): String {
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        "%.1f GB".format(gb)
    } else {
        "%.0f MB".format(bytes / (1024.0 * 1024.0))
    }
}
