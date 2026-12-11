package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.R

/**
 * How the official `agy` CLI handles tool permissions for a session.
 */
enum class AntigravityPermissionMode(
    val cliArgs: List<String>,
    val acpModeId: String,
    val labelRes: Int,
    val descriptionRes: Int,
) {
    PLAN(listOf("--mode", "plan"), "plan", R.string.claude_permission_plan, R.string.antigravity_permission_plan_desc),
    ACCEPT_EDITS(
        listOf("--mode", "accept-edits"),
        "accept-edits",
        R.string.claude_permission_accept_edits,
        R.string.antigravity_permission_accept_edits_desc,
    ),
    FULL_ACCESS(
        listOf("--dangerously-skip-permissions"),
        "auto",
        R.string.claude_permission_full_access,
        R.string.antigravity_permission_full_access_desc,
    ),
    ;

    /** The value persisted per session and round-tripped through [fromCliValue]. */
    val cliValue: String get() = name

    companion object {
        val DEFAULT = ACCEPT_EDITS

        fun fromCliValue(value: String?): AntigravityPermissionMode = entries.firstOrNull { it.cliValue == value } ?: DEFAULT
    }
}
