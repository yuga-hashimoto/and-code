package com.yugahashimoto.andcode.feature.androidcontrol

/**
 * Whether the OS-permission setup sheet should open, based on the MCP toggle's value before and
 * after a preference update.
 *
 * Only the rising edge counts. The sheet is a nudge right after the user says yes; re-showing it
 * on every launch for people who already had the server on would turn it into an unexplained
 * popup. Kept as a pure function so that edge case can be covered by plain JUnit.
 */
internal fun shouldShowAndroidControlSetup(
    enabled: Boolean,
    wasEnabled: Boolean,
): Boolean = enabled && !wasEnabled
