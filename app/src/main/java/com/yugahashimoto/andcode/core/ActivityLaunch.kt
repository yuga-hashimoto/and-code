package com.yugahashimoto.andcode.core

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher

/**
 * Launches [input], reporting whether an activity handled it.
 *
 * A device with no app for an intent throws [ActivityNotFoundException]; callers show a toast
 * and clear any pending state instead of crashing. Other failures still surface.
 */
fun <I> ActivityResultLauncher<I>.launchSafely(input: I): Boolean =
    try {
        launch(input)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
