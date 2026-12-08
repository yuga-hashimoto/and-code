package com.yugahashimoto.andcode.core.util

import android.content.Context
import android.net.ConnectivityManager

/**
 * Returns true when the active network is metered (such as cellular data or a metered hotspot),
 * allowing background health checks and status polling to back off and conserve mobile data.
 */
fun isActiveNetworkMetered(context: Context): Boolean {
    val connectivity =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
    return runCatching { connectivity.isActiveNetworkMetered }.getOrDefault(false)
}
