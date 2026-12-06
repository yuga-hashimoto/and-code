package com.yugahashimoto.andcode.data.settings

import androidx.annotation.StringRes
import com.yugahashimoto.andcode.R

/**
 * Descriptor for an opt-in built-in MCP server that should ask the user once — either after a
 * fresh install (once onboarding finishes) or after an app update introduces the MCP server —
 * whether they want to turn it on.
 *
 * Adding a new future built-in MCP server only requires appending one entry to [BuiltInMcpOptInCatalog.entries].
 */
data class BuiltInMcpOptInEntry(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    val isEnabled: (AppPreferences) -> Boolean,
    val setEnabled: (AppPreferencesRepository, Boolean) -> Unit,
)

object BuiltInMcpOptInCatalog {
    val entries: List<BuiltInMcpOptInEntry> =
        listOf(
            BuiltInMcpOptInEntry(
                id = "and-code-android",
                titleRes = R.string.mcp_opt_in_android_title,
                descriptionRes = R.string.mcp_opt_in_android_description,
                isEnabled = { it.androidDeviceControlEnabled },
                setEnabled = { repo, enabled -> repo.setAndroidDeviceControlEnabled(enabled) },
            ),
        )

    /**
     * Returns the next opt-in MCP server the user has not yet been prompted about (and has not
     * already enabled manually in Settings), or `null` when every entry has been handled.
     */
    fun nextPendingPrompt(
        preferences: AppPreferences,
        promptedIds: Set<String> = preferences.promptedMcpOptInIds,
        catalog: List<BuiltInMcpOptInEntry> = entries,
    ): BuiltInMcpOptInEntry? = catalog.firstOrNull { entry -> entry.id !in promptedIds && !entry.isEnabled(preferences) }
}
